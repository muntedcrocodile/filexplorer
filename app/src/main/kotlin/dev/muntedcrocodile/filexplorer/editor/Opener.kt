// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.coroutineContext

/**
 * Hands files to other apps. Local files and document-provider files are shared in place through
 * temporary read grants; anything else (remote, archive members) is first copied into
 * `cacheDir/staged`, asking before copies larger than the configured threshold.
 */
object Opener {
    private const val KEY_STAGE_THRESHOLD = "stage_consent_bytes"
    const val DEFAULT_STAGE_THRESHOLD: Long = 20L * 1000 * 1000

    sealed interface Outcome {
        data object Started : Outcome
        data object Declined : Outcome
        data object NoApp : Outcome
        data class Failed(val message: String) : Outcome
    }

    /** Asked before copying [bytes] (null when unknown) of [name] to the device. Return true to continue. */
    fun interface StageConsent { suspend fun allow(name: String, bytes: Long?): Boolean }

    fun isProbablyText(firstBytes: ByteArray): Boolean = TextCodec.isProbablyText(firstBytes)

    fun mimeTypeFor(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    fun stageThreshold(context: Context): Long =
        context.getSharedPreferences(EditorSettings.PREFS, Context.MODE_PRIVATE).getLong(KEY_STAGE_THRESHOLD, DEFAULT_STAGE_THRESHOLD)

    fun setStageThreshold(context: Context, bytes: Long) =
        context.getSharedPreferences(EditorSettings.PREFS, Context.MODE_PRIVATE).edit().putLong(KEY_STAGE_THRESHOLD, bytes.coerceAtLeast(0)).apply()

    fun stagingDir(context: Context) = File(context.cacheDir, "staged")

    /** Bytes currently used by staged copies. */
    fun stagingCacheSize(context: Context): Long = stagingDir(context).walkBottomUp().filter { it.isFile }.sumOf { it.length() }

    /** Deletes every staged copy; returns the bytes freed. */
    fun clearStagingCache(context: Context): Long {
        val size = stagingCacheSize(context)
        stagingDir(context).listFiles()?.forEach { it.deleteRecursively() }
        return size
    }

    /** Opens [location] in another app with a temporary read grant. */
    suspend fun openExternally(
        context: Context,
        location: Location,
        mimeType: String? = null,
        consent: StageConsent = StageConsent { _, _ -> true },
    ): Outcome {
        val uri = try { uriFor(context, location, consent) ?: return Outcome.Declined } catch (e: FsException) {
            return Outcome.Failed(e.userMessage)
        } catch (e: Exception) { return Outcome.Failed(e.message ?: "Could not prepare the file") }
        val type = mimeType ?: mimeTypeFor(location.name)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, type)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newRawUri(location.name, uri)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return start(context, Intent.createChooser(intent, "Open ${location.name} with").apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }

    /** Shares [locations] through the system share sheet with temporary read grants. */
    suspend fun share(
        context: Context,
        locations: List<Location>,
        consent: StageConsent = StageConsent { _, _ -> true },
    ): Outcome {
        if (locations.isEmpty()) return Outcome.Failed("Nothing to share")
        val uris = ArrayList<Uri>()
        for (loc in locations) {
            val uri = try { uriFor(context, loc, consent) } catch (e: FsException) {
                return Outcome.Failed("${loc.name}: ${e.userMessage}")
            } catch (e: Exception) { return Outcome.Failed("${loc.name}: ${e.message ?: "could not prepare the file"}") }
            if (uri == null) return Outcome.Declined
            uris.add(uri)
        }
        val types = locations.map { mimeTypeFor(it.name) }.distinct()
        val type = when {
            types.size == 1 -> types[0]
            types.map { it.substringBefore('/') }.distinct().size == 1 -> types[0].substringBefore('/') + "/*"
            else -> "*/*"
        }
        val clip = ClipData.newRawUri(locations[0].name, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        val intent = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        intent.type = type
        intent.clipData = clip
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val chooser = Intent.createChooser(intent, if (uris.size == 1) "Share ${locations[0].name}" else "Share ${uris.size} files").apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return start(context, chooser)
    }

    private fun start(context: Context, intent: Intent): Outcome = try {
        context.startActivity(intent); Outcome.Started
    } catch (e: ActivityNotFoundException) { Outcome.NoApp }

    /** A content URI another app can read, staging a copy first when needed; null when the user declined. */
    suspend fun uriFor(context: Context, location: Location, consent: StageConsent): Uri? = when (location) {
        is Location.Local -> FileProvider.getUriForFile(context, "${context.packageName}.files", File(location.path))
        is Location.Document -> location.documentUri()
        else -> stage(context, location, consent)?.let { FileProvider.getUriForFile(context, "${context.packageName}.files", it) }
    }

    /**
     * Copies [location] into the staging cache. A previous copy of the same file version (same
     * address, size and modification time) is reused. Returns null when the user declined.
     */
    suspend fun stage(context: Context, location: Location, consent: StageConsent): File? {
        val fs = FileSystems.of(location)
        val entry = withContext(Dispatchers.IO) { fs.stat(location) }
        if (entry.isDirectory) throw FsException(FsError.IS_DIRECTORY, "Folders can't be opened in another app")
        val key = TextCodec.sha256("${location.toJson()}|${entry.size}|${entry.modified}".toByteArray()).take(24)
        val dir = File(stagingDir(context), key)
        val target = File(dir, safeName(location.name))
        if (entry.size != null && target.isFile && target.length() == entry.size) return target
        val threshold = stageThreshold(context)
        if ((entry.size == null || entry.size > threshold) && !consent.allow(location.name, entry.size)) return null
        return withContext(Dispatchers.IO) {
            dir.mkdirs()
            val part = File(dir, target.name + ".part")
            try {
                fs.openInput(location).use { input ->
                    FileOutputStream(part).use { out ->
                        val buf = ByteArray(128 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val r = input.read(buf)
                            if (r < 0) break
                            out.write(buf, 0, r)
                        }
                    }
                }
                if (!part.renameTo(target)) throw FsException(FsError.IO, "Could not finish the local copy")
                target
            } finally { part.delete() }
        }
    }

    private fun safeName(name: String): String =
        name.map { if (it == '/' || it == '\u0000' || it.isISOControl()) '_' else it }.joinToString("").take(200)
            .let { if (it.isEmpty() || it == "." || it == "..") "file" else it }
}
