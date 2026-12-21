// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.LocalFileSystem
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.Transfer
import dev.muntedcrocodile.filexplorer.remote.RemoteFileSystem
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** Explicitly consented, immutable local generations of non-local archive containers. */
object ArchiveStaging {
    @ConsistentCopyVisibility
    data class Request internal constructor(
        val container: Location, val sizeBytes: Long?, val version: String,
        internal val ticket: String?, internal val owner: String?,
    ) {
        val name get() = container.name
        val source get() = container.display
        // Accessed only under the container's staging mutex. Eviction must not renew consent.
        internal var consumed = false
            private set
        internal fun consume() { if (ticket != null) consumed = true }
        internal fun consent() = JSONArray().put(container.toJson()).put(version).put(ticket).toString()
        internal fun approved(consent: String): Request? {
            val parts = runCatching { JSONArray(consent) }.getOrNull() ?: return null
            val approved = if (ticket == null) this else copy(ticket = parts.optString(2).takeIf { it.isNotEmpty() } ?: return null)
            return approved.takeIf { it.consent() == consent }
        }
    }

    internal data class Identity(val size: Long?, val modified: Long?, val version: String, val strong: Boolean, val etag: String? = null) {
        fun request(container: Location) = Request(container, size, version,
            if (strong) null else UUID.randomUUID().toString(), ArchivePasswords.owner)
    }

    internal class Resolved(
        val file: File, val identity: Identity, val check: () -> Unit, val consent: String? = null,
        private val release: () -> Unit,
    ) : Closeable {
        private var closed = false
        @Synchronized override fun close() {
            if (!closed) {
                closed = true
                release()
            }
        }
    }

    private data class Key(val container: Location, val owner: String?)
    private class Generation(val file: File, val version: String, val length: Long, val sha256: String, val ticket: String?) {
        var leases = 0
        var verified = true

        /** Validate persisted bytes once on first access, outside the cache monitor. */
        @Synchronized fun verify() {
            if (verified) return
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(Transfer.BUFFER)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            if (Transfer.hex(digest.digest()) != sha256) changed()
            verified = true
        }
    }

    @Volatile private var dir: File? = null
    private val staged = HashMap<Key, Generation>()
    private val retired = HashSet<Generation>()
    private val locks = Array(64) { Mutex() }
    private val active = HashMap<File, Long>()
    private var epoch = 0L
    @Volatile var budgetBytes: Long = 4L shl 30

    /** Only complete generation directories survive a restart. Old split records are untrusted. */
    @Synchronized fun init(directory: File) {
        dir = directory.apply { mkdirs() }
        staged.clear()
        retired.clear()
        epoch++
        for (generation in directory.listFiles().orEmpty().sortedBy { it.lastModified() }) {
            try {
                require(generation.name.startsWith("generation-"))
                val meta = JSONObject(File(generation, "meta").readText())
                val file = File(generation, "data")
                val length = meta.getLong("length")
                require(file.isFile && file.length() == length)
                val loc = Location.fromJson(meta.getJSONObject("container"))
                val ticket = meta.optString("ticket").takeIf { it.isNotEmpty() }
                val owner = meta.optString("owner").takeIf { it.isNotEmpty() }
                require(ticket == null || owner?.startsWith("job:") == true)
                val sha256 = meta.getString("sha256")
                val value = Generation(file, meta.getString("version"), length, sha256, ticket)
                value.verified = false
                staged.put(Key(loc, owner), value)?.file?.parentFile?.deleteRecursively()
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
        val parent = if (container is Location.Archive) resolve(container.container).use { it.identity.version } else null
        val version = JSONArray().put(e.size).put(e.modified).put(e.device).put(e.inode)
            .put(e.changed).put(e.etag).put(parent).toString()
        val strong = parent != null || (e.inode != null && e.device != null && e.modified != null) ||
            (e.etag?.let { it.startsWith('"') && it.endsWith('"') } == true)
        return Identity(e.size, e.modified, version, strong, e.etag?.takeIf { strong })
    }

    @Synchronized private fun current(key: Key, identity: Identity): Generation? {
        val generation = staged[key] ?: return null
        return generation.takeIf { it.file.isFile && it.file.length() == it.length && identity.version == it.version }
    }

    /** New navigation or extraction requests never reuse a weak source's earlier consent. */
    fun needed(location: Location): Request? {
        val container = if (location is Location.Archive) location.container else location
        if (localFile(container) != null) return null
        if (container is Location.Archive) {
            try { resolve(container.container).close() } catch (e: FsException) {
                return ArchiveErrors.stagingNeeded(e) ?: throw e
            }
        }
        val identity = identityOf(container)
        if (identity.strong && current(Key(container, null), identity) != null) return null
        return identity.request(container)
    }

    /** Android readers reopen the same pinned inode through procfs. Host file backends
     * without an Android descriptor revalidate the source at each library open.
     */
    internal fun resolve(container: Location): Resolved {
        val identity = identityOf(container)
        localFile(container)?.let { file ->
            val check = { if (identityOf(container) != identity) changed() }
            if (FileSystems.of(container) !== LocalFileSystem) return Resolved(file, identity, check) {}
            // Resolve a user-selected link first, then refuse a replacement link at the leaf.
            val raw = Os.open(file.canonicalPath, OsConstants.O_RDONLY or OsConstants.O_CLOEXEC or
                OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW, 0)
            val fd = try {
                val stat = Os.fstat(raw)
                val version = JSONArray(identity.version)
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_dev != version.getLong(2) ||
                    stat.st_ino != version.getLong(3) || stat.st_size != identity.size ||
                    stat.st_mtime * 1000 + (stat.st_mtim?.tv_nsec ?: 0L) / 1_000_000 != identity.modified ||
                    stat.st_ctime * 1000 + (stat.st_ctim?.tv_nsec ?: 0L) / 1_000_000 != version.getLong(4)) changed()
                check()
                val flags = Os.fcntlInt(raw, OsConstants.F_GETFL, 0)
                Os.fcntlInt(raw, OsConstants.F_SETFL, flags and OsConstants.O_NONBLOCK.inv())
                ParcelFileDescriptor.dup(raw)
            } finally { Os.close(raw) }
            return Resolved(File("/proc/self/fd/" + fd.fd), identity, check) { fd.close() }
        }
        val key = Key(container, if (identity.strong) null else ArchivePasswords.owner)
        val generation = synchronized(this) {
            val value = current(key, identity)
                ?: throw FsException(FsError.UNSUPPORTED, "Copy " + container.name + " to app storage before opening it",
                    StagingNeeded(identity.request(container)))
            value.leases++
            value
        }
        try {
            generation.verify()
            val pinned = identity.copy(version = identity.version + ":" + generation.sha256)
            val consent = generation.ticket?.let { Request(container, identity.size, identity.version, it, key.owner).consent() }
            return Resolved(generation.file, pinned, {
                if (!generation.file.isFile || generation.file.length() != generation.length) changed()
            }, consent) { release(generation) }
        } catch (failure: Throwable) {
            synchronized(this) {
                if (staged[key] === generation) remove(key)
                release(generation)
            }
            throw failure
        }
    }

    @Synchronized private fun release(generation: Generation) {
        generation.leases--
        if (generation.leases == 0 && generation in retired) retire(generation)
    }

    suspend fun stage(request: Request, onProgress: (Long, Long?) -> Unit = { _, _ -> }): File {
        val container = request.container
        return locks[container.hashCode() and (locks.size - 1)].withLock {
            val start = synchronized(this) { epoch }
            val identity = identityOf(container)
            if (request.consumed || request.version != identity.version || request.sizeBytes != identity.size ||
                identity.strong != (request.ticket == null)) changed()
            val key = Key(container, if (identity.strong) null else request.owner ?: request.ticket)
            current(key, identity)?.let {
                if (identity.strong) return@withLock it.file
                if (it.ticket == request.ticket) changed()
            }
            if ((identity.size ?: 0) > budgetBytes) quota()
            val id = UUID.randomUUID()
            val part = File(directory(), "part-$id")
            val final = File(directory(), "generation-$id")
            if (!part.mkdir()) throw FsException(FsError.IO, "Cannot create an archive staging directory")
            val data = File(part, "data")
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                val fs = FileSystems.of(container)
                val raw = if (fs is RemoteFileSystem && identity.etag != null) {
                    fs.openInput(container, identity.etag)
                } else fs.openInput(container)
                val count = DigestInputStream(raw, digest).use { input ->
                    copy(input, data, identity.size) { onProgress(it, identity.size) }
                }
                val sha256 = Transfer.hex(digest.digest())
                if (identityOf(container) != identity || data.length() != count) changed()
                File(part, "meta").writeText(JSONObject().put("container", container.toJson())
                    .put("version", identity.version).put("length", count).put("sha256", sha256)
                    .put("ticket", request.ticket).put("owner", key.owner).toString())
                currentCoroutineContext().ensureActive()
                synchronized(this) {
                    if (epoch != start) throw FsException(FsError.CANCELLED, "Archive cache cleared during copy")
                    Files.move(part.toPath(), final.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    val file = File(final, "data")
                    active.remove(data)
                    staged.put(key, Generation(file, identity.version, count, sha256, request.ticket))?.let(::retire)
                    request.consume()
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

    @Synchronized fun usedBytes(): Long = active.values.sum() + staged.values.sumOf { it.length } + retired.sumOf { it.length }

    /** Never unlink a live spool. In-flight downloads cannot publish across a clear. */
    @Synchronized fun clear() {
        epoch++
        staged.keys.toList().forEach(::remove)
    }

    private fun evict(extra: Long) {
        while (extra > budgetBytes - usedBytes()) {
            val oldest = staged.filterValues { it.leases == 0 }.minByOrNull { it.value.file.lastModified() } ?: break
            if (!remove(oldest.key)) break
        }
    }

    private fun remove(key: Key): Boolean {
        val generation = staged.remove(key) ?: return true
        ArchiveFileSystem.invalidate(key.container)
        return retire(generation)
    }

    private fun retire(generation: Generation): Boolean {
        val directory = generation.file.parentFile!!
        File(directory, "meta").delete()
        if (generation.leases == 0 && directory.deleteRecursively()) {
            retired.remove(generation)
            return true
        }
        retired.add(generation)
        return false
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
