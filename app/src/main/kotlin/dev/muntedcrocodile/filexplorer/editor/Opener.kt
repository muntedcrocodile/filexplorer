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
import android.system.StructStat
import dev.muntedcrocodile.filexplorer.archive.ArchiveFileSystem
import dev.muntedcrocodile.filexplorer.archive.ArchiveStaging
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.visibleName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.FileInputStream
import java.io.IOException

/**
 * Hands files to other apps. Document-provider files use temporary read grants.
 * Local, remote and archive entries are copied into
 * `cacheDir/staged`, asking before copies larger than the configured threshold.
 */
object Opener {
    internal const val STAGING_NOTICE = "Staged links expire one hour after the chooser opens."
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

    /** Staged URIs can expire one hour after chooser launch, even with the chooser still open. */
    fun clearStagingCache(context: Context): Long = cache(context).sweep()

    private suspend fun handoff(
        context: Context,
        locations: List<Location>,
        consent: StageConsent,
        launch: (ArrayList<Uri>, List<String>) -> Outcome,
    ): Outcome {
        if (locations.isEmpty()) return Outcome.Failed("Nothing to share")
        val batch = cache(context).Batch()
        var started = false
        try {
            val uris = ArrayList<Uri>()
            val names = mutableListOf<String>()
            for (location in locations) {
                val (uri, name) = uriFor(context, location, consent, batch) ?: return Outcome.Declined
                uris.add(uri)
                names.add(name)
            }
            if (locations.any { it !is Location.Document }) {
                withContext(Dispatchers.Main.immediate) {
                    android.widget.Toast.makeText(context, STAGING_NOTICE, android.widget.Toast.LENGTH_LONG).show()
                }
            }
            return launch(uris, names).also { started = it == Outcome.Started }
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
    ): Outcome = handoff(context, listOf(location), consent) { uris, names ->
        val uri = uris.single()
        val name = names.single()
        val type = if (location is Location.Archive) mimeTypeFor(name) else mimeType ?: mimeTypeFor(name)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, type)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newRawUri(name, uri)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        start(context, Intent.createChooser(intent, openChooserTitle(name)).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }

    /** Shares [locations] through the system share sheet with temporary read grants. */
    suspend fun share(
        context: Context,
        locations: List<Location>,
        consent: StageConsent = StageConsent { _, _ -> true },
    ): Outcome = handoff(context, locations, consent) { uris, names ->
        val types = names.map { mimeTypeFor(it) }.distinct()
        val type = when {
            types.size == 1 -> types[0]
            types.map { it.substringBefore('/') }.distinct().size == 1 -> types[0].substringBefore('/') + "/*"
            else -> "*/*"
        }
        val clip = ClipData.newRawUri(names[0], uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        val intent = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        intent.type = type
        intent.clipData = clip
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val chooser = Intent.createChooser(intent, shareChooserTitle(names)).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        start(context, chooser)
    }

    private fun start(context: Context, intent: Intent): Outcome = try {
        context.startActivity(intent); Outcome.Started
    } catch (e: ActivityNotFoundException) { Outcome.NoApp }

    private fun containerVersion(container: Location) = ArchiveStaging.resolve(container).use { it.generation }

    /** Coalesce pinned local and archive generations and strong WebDAV representations. */
    internal data class Version(
        val location: Location, val size: Long?, val modified: Long?, val changed: Long?,
        val device: Long?, val inode: Long?, val mtimeNanos: Long? = null, val ctimeNanos: Long? = null,
        val etag: String? = null, val container: ArchiveStaging.Generation? = null,
    ) {
        val key: String? get() {
            val bound = when (location) {
                is Location.Local -> size != null && modified != null && changed != null && device != null &&
                    inode != null && mtimeNanos != null && ctimeNanos != null
                is Location.Archive -> container != null
                // Match the validators WebDavSession.openInput enforces with If-Match.
                is Location.Remote -> etag != null && etag.matches(Regex(""""[!#-~]*"""")) && ']' !in etag
                else -> false
            }
            if (!bound) return null
            return org.json.JSONArray().put(location.toJson()).put(size).put(modified).put(changed)
                .put(device).put(inode).put(mtimeNanos).put(ctimeNanos).put(etag).put(container?.fingerprint()).toString()
        }

        fun verify(actual: Version) {
            if (this != actual) throw IOException("The source changed. Try again.")
        }
    }

    private fun descriptorVersion(location: Location.Local, stat: StructStat): Version {
        if (!OsConstants.S_ISREG(stat.st_mode)) denyLocal()
        return Version(location, stat.st_size, stat.st_mtime, stat.st_ctime, stat.st_dev, stat.st_ino,
            stat.st_mtim?.tv_nsec, stat.st_ctim?.tv_nsec)
    }

    internal fun sourceVersion(location: Location): Version {
        if (location is Location.Local) return descriptorVersion(location, Os.lstat(location.path))
        val container = (location as? Location.Archive)?.let { containerVersion(it.container) }
        val entry = if (location is Location.Archive) ArchiveFileSystem.resolvedEntry(location).also {
            if (container != containerVersion(location.container)) throw IOException("Archive changed while resolving member")
        }
            else FileSystems.of(location).stat(location)
        if (entry.isDirectory) throw FsException(FsError.IS_DIRECTORY, "Folders can't be opened in another app")
        return Version(entry.location, entry.size, entry.modified, entry.changed, entry.device, entry.inode, etag = entry.etag, container = container)
    }

    internal suspend fun stage(
        location: Location, threshold: Long, consent: StageConsent, batch: StagingCache.Batch,
        resolvedName: (String) -> Unit = {},
    ): File? {
        val version = withContext(Dispatchers.IO) { sourceVersion(location) }
        val source = version.location
        resolvedName(source.name)
        if ((version.size == null || version.size > threshold) && !consent.allow(source.name, version.size)) return null
        return withContext(Dispatchers.IO) {
            // Check again before joining an existing copy, even if another request already validated it.
            version.verify(sourceVersion(location))
            batch.stage(version.key, source.name, version.size, verify = { input ->
                if (source is Location.Local) {
                    version.verify(descriptorVersion(source, Os.fstat((input as FileInputStream).fd)))
                }
                version.verify(sourceVersion(location))
            }) {
                if (source is Location.Local) openLocal(source) else FileSystems.of(source).openInput(source)
            }
        }
    }

    private suspend fun uriFor(
        context: Context, location: Location, consent: StageConsent, batch: StagingCache.Batch,
    ): Pair<Uri, String>? {
        if (location is Location.Document) return location.documentUri() to location.name
        var name = location.name
        val copy = stage(location, stageThreshold(context), consent, batch) { name = it } ?: return null
        return withContext(Dispatchers.IO) { FileProvider.getUriForFile(context, "${context.packageName}.files", copy) } to name
    }

    /** Reject links and special files. Verify the descriptor actually opened, including
     * the resolved parent path and identity from before the consent prompt. */
    private fun openLocal(location: Location.Local): InputStream {
        val file = File(location.path)
        val path = file.canonicalPath
        if (!allowedLocal(path)) denyLocal()
        val fd = Os.open(location.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or
            OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)
        try {
            if (file.canonicalPath != path) denyLocal()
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

internal fun openChooserTitle(name: String) = "Open ${visibleName(name)} with"

internal fun shareChooserTitle(names: List<String>) = if (names.size == 1) "Share ${visibleName(names[0])}" else "Share ${names.size} files"
