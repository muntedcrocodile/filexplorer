// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.concurrent.TimeUnit
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Local copies of archive containers that cannot be read in place (document providers,
 * remote servers, archives inside archives). A copy is only ever made through [stage],
 * which the UI calls after the user agreed to the disclosed size; nothing here copies silently.
 *
 * Copies live in cacheDir/archive-staging and are reused while the source still reports the
 * same size, modification time and strong ETag if available. Without a validator a
 * remote same-size rewrite preserving the timestamp cannot be detected.
 */
object ArchiveStaging {
    /** A copy the user has to agree to. [sizeBytes] is null when the source does not report a size. */
    data class Request(val container: Location, val sizeBytes: Long?) {
        val name: String get() = container.name
        /** Where the archive currently is, for the consent text. */
        val source: String get() = container.display
    }

    /** Identity of a container as last observed. */
    internal data class Identity(
        val size: Long?, val modified: Long?, val etag: String? = null, val containing: String? = null,
    )

    // TD-5 generation binding: init, identityOf, stage, resolve and Resolved.
    // The source validator and the actual file read by the parser are both significant.
    internal data class Generation(
        val source: Identity, val device: Long, val inode: Long, val size: Long,
        val modifiedNanos: Long, val changedNanos: Long,
    ) {
        fun fingerprint(): String {
            val fields = JSONArray().put(source.size).put(source.modified).put(source.etag).put(source.containing)
                .put(device).put(inode).put(size).put(modifiedNanos).put(changedNanos)
            return MessageDigest.getInstance("SHA-256").digest(fields.toString().toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
    }

    private fun generation(file: File, source: Identity): Generation {
        if (android.os.Build.VERSION.SDK_INT != 0) {
            val st = android.system.Os.stat(file.path)
            return Generation(source, st.st_dev, st.st_ino, st.st_size,
                st.st_mtime * 1_000_000_000 + requireNotNull(st.st_mtim).tv_nsec,
                st.st_ctime * 1_000_000_000 + requireNotNull(st.st_ctim).tv_nsec)
        }
        val attrs = Files.readAttributes(file.toPath(), "unix:dev,ino,size,lastModifiedTime,ctime")
        fun nanos(key: String) = (attrs.getValue(key) as FileTime).to(TimeUnit.NANOSECONDS)
        return Generation(source, attrs.getValue("dev") as Long, attrs.getValue("ino") as Long,
            attrs.getValue("size") as Long, nanos("lastModifiedTime"), nanos("ctime"))
    }

    internal fun requireGeneration(container: Location, expected: Generation) {
        if (resolve(container).generation != expected) throw FsException(FsError.IO, "Archive changed while reading")
    }

    /** A readable local file for a container, with the identity the index cache is keyed by. */
    internal data class Resolved(val file: File, val identity: Identity) {
        val generation = ArchiveStaging.generation(file, identity)
    }

    private data class Staged(val file: File, val identity: Identity)

    @Volatile private var dir: File? = null
    private val staged = ConcurrentHashMap<Location, Staged>()

    /** Total size of kept copies before older ones are removed. */
    var budgetBytes: Long = 4L shl 30

    fun init(directory: File) {
        dir = directory.apply { mkdirs() }
        // Pick up copies made before a restart.
        directory.listFiles { f -> f.name.endsWith(".json") }.orEmpty().forEach { meta ->
            runCatching {
                val o = JSONObject(meta.readText())
                val data = File(directory, meta.name.removeSuffix(".json") + ".bin")
                if (!data.isFile) { meta.delete(); return@forEach }
                val loc = Location.fromJson(o.getJSONObject("container"))
                staged[loc] = Staged(data, Identity(o.optLong("size", -1).takeIf { it >= 0 }, o.optLong("modified", -1).takeIf { it >= 0 },
                    o.optString("etag").takeIf { it.isNotEmpty() }, o.optString("containing").takeIf { it.isNotEmpty() }))
            }.onFailure { meta.delete() }
        }
        // Remove interrupted copies.
        directory.listFiles { f -> f.name.endsWith(".part") || f.name.startsWith("scratch-") }.orEmpty().forEach { it.delete() }
    }

    private fun requireDir(): File = dir ?: throw FsException(FsError.UNSUPPORTED, "Archive support is not initialised")

    /** True when the container can be read in place without a copy. */
    private fun localFile(container: Location): File? {
        if (container !is Location.Local) return null
        val path = runCatching { FileSystems.of(container).localPath(container) }.getOrNull() ?: return null
        return File(path)
    }

    // TD-5 nested identity: init, identityOf, stage and resolve. A staged
    // parent's own fingerprint carries the chain through arbitrary nesting.
    private fun containingGeneration(container: Location): String? {
        if (container !is Location.Archive) return null
        // stat already resolved the parent chain. Read the backing file directly
        // to avoid recursively re-indexing every ancestor a second time.
        val parent = container.container
        val gen = localFile(parent)?.let { generation(it, identityOf(parent)) }
            ?: current(parent, null)?.let { generation(it.file, it.identity) }
            ?: throw FsException(FsError.IO, "Containing archive is no longer available")
        return gen.fingerprint()
    }

    private fun identityOf(container: Location): Identity {
        val e = FileSystems.of(container).stat(container)
        if (e.isDirectory) throw FsException(FsError.IS_DIRECTORY, "${container.name} is a directory, not an archive")
        val validator = e.etag?.takeIf { it.length >= 2 && it.first() == '"' && it.last() == '"' }
        return Identity(e.size, e.modified, validator, containingGeneration(container))
    }

    private fun current(container: Location, identity: Identity?): Staged? {
        val s = staged[container] ?: return null
        if (!s.file.isFile) { staged.remove(container); return null }
        if (identity != null && identity != s.identity) return null
        return s
    }

    /**
     * Checks whether opening [location] (an archive location or the container file itself) needs a
     * local copy first. Returns null when it can be opened now, otherwise the copy to ask about.
     * For an archive inside a not-yet-copied archive, the outer copy is requested first; call again
     * after staging until this returns null. Blocking; call from an IO dispatcher.
     */
    fun needed(location: Location): Request? {
        val container = if (location is Location.Archive) location.container else location
        if (localFile(container) != null) return null
        if (container is Location.Archive) needed(container)?.let { return it }
        val identity = identityOf(container)
        if (current(container, identity) != null) return null
        return Request(container, identity.size)
    }

    /**
     * Copies the container into app storage. Call only after the user agreed to [request].
     * Cancellable; [onProgress] receives bytes copied and the expected total.
     */
    suspend fun stage(request: Request, onProgress: (copied: Long, total: Long?) -> Unit = { _, _ -> }): File {
        val container = request.container
        localFile(container)?.let { return it }
        val directory = requireDir()
        val identity = identityOf(container)
        current(container, identity)?.let { return it.file }
        val free = directory.usableSpace
        if (identity.size != null && free in 1 until identity.size + (64L shl 20)) {
            throw FsException(FsError.IO, "Not enough free space to copy ${container.name} (${formatBytes(identity.size)} needed)")
        }
        val key = keyOf(container)
        val part = File(directory, "$key.part")
        val data = File(directory, "$key.bin")
        try {
            FileSystems.of(container).openInput(container).use { input ->
                part.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024)
                    var total = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        total += n
                        onProgress(total, identity.size)
                    }
                }
            }
            if (identityOf(container) != identity || identity.size?.let { it != part.length() } == true) {
                throw FsException(FsError.IO, "Archive changed while copying")
            }
            if (!part.renameTo(data)) throw FsException(FsError.IO, "Could not keep the local copy of ${container.name}")
        } catch (e: Throwable) {
            part.delete()
            throw e
        }
        File(directory, "$key.json").writeText(
            JSONObject().put("container", container.toJson()).put("size", identity.size ?: -1).put("modified", identity.modified ?: -1)
                .put("etag", identity.etag).put("containing", identity.containing).toString()
        )
        staged[container] = Staged(data, identity)
        ArchiveFileSystem.invalidate(container)
        evict(keep = data)
        return data
    }

    /**
     * The local file to read for [container]. Throws AUTH/IO errors from the source, or UNSUPPORTED
     * with a [StagingNeeded] cause when the user must first agree to a copy.
     */
    internal fun resolve(container: Location): Resolved {
        localFile(container)?.let { return Resolved(it, identityOf(container)) }
        val identity = try {
            identityOf(container)
        } catch (e: FsException) {
            // Source unreachable (disconnected, revoked): an existing copy is still browsable.
            if (container !is Location.Archive && (e.error == FsError.DISCONNECTED || e.error == FsError.IO)) {
                staged[container]?.takeIf { it.file.isFile && it.identity.etag == null }?.let { return Resolved(it.file, it.identity) }
            }
            throw e
        }
        current(container, identity)?.let { return Resolved(it.file, it.identity) }
        val request = needed(container) ?: Request(container, identity.size)
        throw FsException(
            FsError.UNSUPPORTED,
            "${container.name} must be copied to app storage before it can be opened" +
                (request.sizeBytes?.let { " (${formatBytes(it)})" } ?: ""),
            StagingNeeded(request),
        )
    }

    /** A fresh temporary file in the staging directory (caller deletes it). */
    internal fun scratchFile(): File = File.createTempFile("scratch-", ".tmp", requireDir())

    /** Deletes all local copies. */
    fun clear() {
        staged.clear()
        dir?.listFiles()?.forEach { it.delete() }
    }

    /** Bytes currently used by local copies. */
    fun usedBytes(): Long = dir?.listFiles { f -> f.name.endsWith(".bin") }.orEmpty().sumOf { it.length() }

    private fun evict(keep: File) {
        val files = dir?.listFiles { f -> f.name.endsWith(".bin") && f != keep }.orEmpty().sortedBy { it.lastModified() }
        var total = keep.length() + files.sumOf { it.length() }
        for (f in files) {
            if (total <= budgetBytes) break
            total -= f.length()
            staged.entries.removeIf { it.value.file == f }
            f.delete()
            File(f.parentFile, f.name.removeSuffix(".bin") + ".json").delete()
        }
    }

    private fun keyOf(container: Location): String {
        val md = MessageDigest.getInstance("SHA-256").digest(container.toJson().toString().toByteArray())
        return md.take(16).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}

/** Compact human size: 999 B, 1.2 KiB, 3.4 MiB, ... */
fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = listOf("KiB", "MiB", "GiB", "TiB")
    var v = bytes / 1024.0
    var i = 0
    while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
    return if (v >= 100) "%.0f %s".format(v, units[i]) else "%.1f %s".format(v, units[i])
}
