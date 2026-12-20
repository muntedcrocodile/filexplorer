// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Explicitly consented, immutable local generations of non-local archive containers. */
object ArchiveStaging {
    @ConsistentCopyVisibility
    data class Request internal constructor(val container: Location, val sizeBytes: Long?, val version: String) {
        val name get() = container.name
        val source get() = container.display
        internal fun consent() = JSONArray().put(container.toJson()).put(version).toString()
    }

    internal data class Identity(val size: Long?, val modified: Long?, val version: String)
    internal data class Resolved(val file: File, val identity: Identity)
    private data class Generation(val file: File, val version: String, val length: Long)

    @Volatile private var dir: File? = null
    private val staged = HashMap<Location, Generation>()
    private val locks = Array(64) { Mutex() }
    private val active = HashMap<File, Long>()
    private var epoch = 0L
    @Volatile var budgetBytes: Long = 4L shl 30

    /** Only complete generation directories survive a restart. Old split records are untrusted. */
    @Synchronized fun init(directory: File) {
        dir = directory.apply { mkdirs() }
        staged.clear()
        epoch++
        for (generation in directory.listFiles().orEmpty().sortedBy { it.lastModified() }) {
            try {
                require(generation.name.startsWith("generation-"))
                val meta = JSONObject(File(generation, "meta").readText())
                val file = File(generation, "data")
                val length = meta.getLong("length")
                require(file.isFile && file.length() == length)
                val loc = Location.fromJson(meta.getJSONObject("container"))
                staged.put(loc, Generation(file, meta.getString("version"), length))?.file?.parentFile?.deleteRecursively()
            } catch (_: Exception) {
                generation.deleteRecursively()
            }
        }
        evict(0)
    }

    private fun directory() = dir ?: throw FsException(FsError.UNSUPPORTED, "Archive support is not initialised")

    private fun localFile(container: Location): File? =
        if (container is Location.Local) FileSystems.of(container).localPath(container)?.let(::File) else null

    internal fun identityOf(container: Location): Identity {
        val fs = FileSystems.of(container)
        val observed = fs.stat(container)
        val e = if (observed.type == EntryType.SYMLINK && container is Location.Local) {
            fs.stat(Location.Local(File(container.path).canonicalPath))
        } else observed
        if (e.type != EntryType.FILE) throw FsException(FsError.INVALID, "Choose a regular archive file")
        val parent = if (container is Location.Archive) resolve(container.container).identity.version else null
        val version = JSONArray().put(e.size).put(e.modified).put(e.device).put(e.inode)
            .put(e.changed).put(e.etag).put(parent).toString()
        return Identity(e.size, e.modified, version)
    }

    @Synchronized private fun current(container: Location, identity: Identity): File? {
        val generation = staged[container] ?: return null
        return generation.file.takeIf { it.isFile && it.length() == generation.length && identity.version == generation.version }
    }

    fun needed(location: Location): Request? {
        val container = if (location is Location.Archive) location.container else location
        if (localFile(container) != null) return null
        if (container is Location.Archive) needed(container)?.let { return it }
        val identity = identityOf(container)
        if (current(container, identity) != null) return null
        return Request(container, identity.size, identity.version)
    }

    internal fun resolve(container: Location): Resolved {
        val identity = identityOf(container)
        val file = localFile(container) ?: current(container, identity)
            ?: throw FsException(FsError.UNSUPPORTED, "Copy " + container.name + " to app storage before opening it",
                StagingNeeded(Request(container, identity.size, identity.version)))
        // A different generation is a different input even for providers with weak metadata.
        return Resolved(file, if (container is Location.Local) identity else
            identity.copy(version = identity.version + ":" + file.parentFile!!.name))
    }

    suspend fun stage(request: Request, onProgress: (Long, Long?) -> Unit = { _, _ -> }): File {
        val container = request.container
        return locks[container.hashCode() and (locks.size - 1)].withLock {
            val start = synchronized(this) { epoch }
            val identity = identityOf(container)
            if (request != Request(container, identity.size, identity.version)) changed()
            current(container, identity)?.let { return@withLock it }
            if ((identity.size ?: 0) > budgetBytes) quota()
            val id = UUID.randomUUID()
            val part = File(directory(), "part-$id")
            val final = File(directory(), "generation-$id")
            if (!part.mkdir()) throw FsException(FsError.IO, "Cannot create an archive staging directory")
            val data = File(part, "data")
            try {
                val count = FileSystems.of(container).openInput(container).use { input ->
                    copy(input, data, identity.size) { onProgress(it, identity.size) }
                }
                if (identityOf(container) != identity || data.length() != count) changed()
                File(part, "meta").writeText(JSONObject().put("container", container.toJson())
                    .put("version", identity.version).put("length", count).toString())
                currentCoroutineContext().ensureActive()
                synchronized(this) {
                    if (epoch != start) throw FsException(FsError.CANCELLED, "Archive cache cleared during copy")
                    Files.move(part.toPath(), final.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    val file = File(final, "data")
                    active.remove(data)
                    staged.put(container, Generation(file, identity.version, count))?.file?.parentFile?.deleteRecursively()
                    ArchiveFileSystem.invalidate(container)
                    file
                }
            } finally {
                part.deleteRecursively()
                synchronized(this) { active.remove(data) }
            }
        }
    }

    /** Unknown-size TAR inputs share the download budget, including concurrent reservations. */
    internal suspend fun spool(input: InputStream, checkpoint: suspend () -> Unit): File {
        val file = File.createTempFile("scratch-", ".tmp", directory())
        try {
            copy(input, file, null) { checkpoint() }
            return file
        } catch (failure: Throwable) {
            discard(file)
            throw failure
        }
    }

    @Synchronized internal fun discard(file: File) {
        file.delete()
        active.remove(file)
    }

    private suspend fun copy(input: InputStream, file: File, size: Long?, progress: suspend (Long) -> Unit): Long {
        var count = 0L
        val buffer = ByteArray(256 * 1024)
        file.outputStream().use { out ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                if (size != null && n > size - count) changed()
                synchronized(this) {
                    evict(n.toLong())
                    if (n > budgetBytes - usedBytes() || directory().usableSpace < (64L shl 20) + n) quota()
                    count += n
                    active[file] = count
                }
                out.write(buffer, 0, n)
                progress(count)
            }
        }
        if (size != null && count != size) changed()
        return count
    }

    @Synchronized fun usedBytes(): Long = active.values.sum() + staged.values.sumOf { it.length }

    /** Never unlink a live spool. In-flight downloads cannot publish across a clear. */
    @Synchronized fun clear() {
        epoch++
        staged.keys.toList().forEach(::remove)
    }

    private fun evict(extra: Long) {
        while (extra > budgetBytes - usedBytes()) {
            val oldest = staged.minByOrNull { it.value.file.lastModified() } ?: break
            if (!remove(oldest.key)) break
        }
    }

    private fun remove(container: Location): Boolean {
        val generation = staged[container] ?: return true
        if (!generation.file.parentFile!!.deleteRecursively()) return false
        staged.remove(container)
        ArchiveFileSystem.invalidate(container)
        return true
    }

    private fun changed(): Nothing = throw FsException(FsError.INVALID, "Archive changed. Review the copy request again.")
    private fun quota(): Nothing = throw FsException(FsError.IO, "Archive cache limit or available space exceeded")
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
