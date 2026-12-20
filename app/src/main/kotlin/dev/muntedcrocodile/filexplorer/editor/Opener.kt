// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream

/**
 * Hands files to other apps. Document-provider files use temporary read grants.
 * Local, remote and archive entries are copied into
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

    private val caches = mutableMapOf<File, StagingCache>()

    private fun cache(context: Context) = synchronized(caches) {
        val root = stagingDir(context)
        caches.getOrPut(root) { StagingCache(root) }
    }

    fun stagingCacheSize(context: Context): Long = cache(context).size()

    /** Active choosers and recent read grants keep their generations. */
    fun clearStagingCache(context: Context): Long = cache(context).sweep()

    private suspend fun handoff(
        context: Context,
        locations: List<Location>,
        consent: StageConsent,
        launch: (ArrayList<Uri>) -> Outcome,
    ): Outcome {
        if (locations.isEmpty()) return Outcome.Failed("Nothing to share")
        val batch = cache(context).Batch()
        var started = false
        try {
            val uris = ArrayList<Uri>()
            for (location in locations) {
                uris.add(uriFor(context, location, consent, batch) ?: return Outcome.Declined)
            }
            return launch(uris).also { started = it == Outcome.Started }
        } catch (e: CancellationException) {
            throw e
        } catch (e: FsException) {
            return Outcome.Failed(e.userMessage)
        } catch (e: Exception) {
            return Outcome.Failed(e.message ?: "Could not prepare the file")
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { batch.finish(started) }
        }
    }

    /** Opens [location] in another app with a temporary read grant. */
    suspend fun openExternally(
        context: Context,
        location: Location,
        mimeType: String? = null,
        consent: StageConsent = StageConsent { _, _ -> true },
    ): Outcome = handoff(context, listOf(location), consent) { uris ->
        val uri = uris.single()
        val type = mimeType ?: mimeTypeFor(location.name)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, type)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newRawUri(location.name, uri)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        start(context, Intent.createChooser(intent, "Open ${location.name} with").apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }

    /** Shares [locations] through the system share sheet with temporary read grants. */
    suspend fun share(
        context: Context,
        locations: List<Location>,
        consent: StageConsent = StageConsent { _, _ -> true },
    ): Outcome = handoff(context, locations, consent) { uris ->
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
        start(context, chooser)
    }

    private fun start(context: Context, intent: Intent): Outcome = try {
        context.startActivity(intent); Outcome.Started
    } catch (e: ActivityNotFoundException) { Outcome.NoApp }

    private suspend fun uriFor(
        context: Context, location: Location, consent: StageConsent, batch: StagingCache.Batch,
    ): Uri? {
        if (location is Location.Document) return location.documentUri()
        val fs = FileSystems.of(location)
        val entry = withContext(Dispatchers.IO) { fs.stat(location) }
        if (entry.isDirectory) throw FsException(FsError.IS_DIRECTORY, "Folders can't be opened in another app")
        if (location is Location.Local && entry.type != EntryType.FILE) denyLocal()
        if ((entry.size == null || entry.size > stageThreshold(context)) && !consent.allow(location.name, entry.size)) return null
        val key = "${location.toJson()}|${entry.size}|${entry.modified}|${entry.device}|${entry.inode}|${entry.changed}"
        return withContext(Dispatchers.IO) {
            val copy = batch.stage(key, location.name, entry.size) {
                if (location is Location.Local) openLocal(location, entry) else fs.openInput(location)
            }
            FileProvider.getUriForFile(context, "${context.packageName}.files", copy)
        }
    }

    /** Reject links and special files. Verify the descriptor actually opened, including
     * the resolved parent path and identity from before the consent prompt. */
    private fun openLocal(location: Location.Local, entry: Entry): InputStream {
        val file = File(location.path)
        val path = file.canonicalPath
        if (!allowedLocal(path)) denyLocal()
        val fd = Os.open(location.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or
            OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)
        try {
            val st = Os.fstat(fd)
            if (!OsConstants.S_ISREG(st.st_mode) || st.st_dev != entry.device || st.st_ino != entry.inode ||
                st.st_size != entry.size || file.canonicalPath != path) denyLocal()
            val pinned = ParcelFileDescriptor.dup(fd)
            try {
                val resolved = Os.readlink("/proc/self/fd/${pinned.fd}")
                if (resolved != path) denyLocal()
                return ParcelFileDescriptor.AutoCloseInputStream(pinned)
            } catch (e: Throwable) {
                pinned.close()
                throw e
            }
        } finally {
            Os.close(fd)
        }
    }

    internal fun allowedLocal(canonical: String): Boolean =
        listOf("/storage/", "/system/", "/vendor/", "/product/", "/apex/").any { canonical.startsWith(it) } &&
            !canonical.contains("/Android/data/") && !canonical.contains("/Android/obb/")

    private fun denyLocal(): Nothing = throw FsException(FsError.ACCESS_DENIED,
        "Choose a regular file in shared storage. Links, private files and changed entries can't be shared.")
}
