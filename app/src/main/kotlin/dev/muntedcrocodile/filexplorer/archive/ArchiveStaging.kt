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
import dev.muntedcrocodile.filexplorer.fs.deleteTree
import dev.muntedcrocodile.filexplorer.fs.opaqueEntityTag
import dev.muntedcrocodile.filexplorer.fs.strongEntityTag
import dev.muntedcrocodile.filexplorer.jobs.JobManager
import dev.muntedcrocodile.filexplorer.jobs.SignOfLife
import dev.muntedcrocodile.filexplorer.jobs.Transfer
import dev.muntedcrocodile.filexplorer.remote.RemoteFileSystem
import dev.muntedcrocodile.filexplorer.workspace.remoteOrigin
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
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

    /** [version] is the container's own stat. [containing] is the parent generation's
     * fingerprint for nested containers, so a change anywhere up the chain is significant.
     */
    internal data class Identity(
        val size: Long?, val modified: Long?, val version: String, val strong: Boolean, val etag: String? = null,
        val containing: String? = null,
    ) {
        val revision: String get() = if (containing == null) version else JSONArray().put(version).put(containing).toString()
        fun request(container: Location) = Request(container, size, revision,
            if (strong) null else UUID.randomUUID().toString(), ArchivePasswords.owner)
    }

    /** The bytes a parser actually reads: the source validator plus the stat of the pinned
     * descriptor or immutable staged copy. Staged copies also carry their content digest.
     */
    internal data class Generation(
        val source: Identity, val device: Long, val inode: Long, val size: Long,
        val modifiedNanos: Long, val changedNanos: Long, val content: String? = null,
    ) {
        fun fingerprint(): String {
            val fields = JSONArray().put(source.revision).put(source.size).put(source.modified).put(source.etag)
                .put(device).put(inode).put(size).put(modifiedNanos).put(changedNanos).put(content)
            return Transfer.hex(MessageDigest.getInstance("SHA-256").digest(fields.toString().toByteArray()))
        }
    }

    private fun generation(stat: android.system.StructStat, source: Identity) = Generation(source, stat.st_dev, stat.st_ino,
        stat.st_size, stat.st_mtime * 1_000_000_000 + (stat.st_mtim?.tv_nsec ?: 0L),
        stat.st_ctime * 1_000_000_000 + (stat.st_ctim?.tv_nsec ?: 0L))

    /** Only for files nobody else can replace (staged copies) and host-test backends. */
    private fun generation(file: File, source: Identity, content: String? = null): Generation {
        if (android.os.Build.VERSION.SDK_INT != 0) return generation(Os.stat(file.path), source).copy(content = content)
        val attrs = Files.readAttributes(file.toPath(), "unix:dev,ino,size,lastModifiedTime,ctime")
        fun nanos(key: String) = (attrs.getValue(key) as FileTime).to(TimeUnit.NANOSECONDS)
        return Generation(source, attrs.getValue("dev") as Long, attrs.getValue("ino") as Long,
            attrs.getValue("size") as Long, nanos("lastModifiedTime"), nanos("ctime"), content)
    }


    /** [check] re-reads the same pinned descriptor or copy that [generation] came from. */
    internal class Resolved(
        val file: File, val identity: Identity, val generation: Generation, val check: () -> Unit,
        val consent: String? = null, private val release: () -> Unit,
    ) : Closeable {
        /** Persisted by extraction jobs. A staged copy is pinned to its digest. */
        val version: String get() = generation.content?.let { identity.revision + ":" + it } ?: identity.revision

        private var closed = false
        @Synchronized override fun close() {
            if (!closed) {
                closed = true
                release()
            }
        }
    }

    private data class Key(val container: Location, val owner: String?)
    private class Copy(
        val file: File, val version: String, val length: Long, val sha256: String, val ticket: String?,
        /** It came out of an encrypted archive, so it goes as soon as nothing uses it. */
        val decrypted: Boolean,
    ) {
        var leases = 0
        /** The tab it was made for, until that tab moves or gives up. Empty if no tab asked. */
        var awaiting: String? = null
        var verified = true
        /** Jobs that read this copy although it was not made for them: a shared one, or a tab's. */
        val jobs = HashSet<String>()

        /** Validate persisted bytes once on first access, outside the cache monitor. */
        @Synchronized fun verify() {
            if (verified) return
            val digest = MessageDigest.getInstance("SHA-256")
            SignOfLife.reading(file.inputStream()).use { input ->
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
    /** A tab's copy is also listed under each job the tab gave it to. */
    private val staged = HashMap<Key, Copy>()
    private val retired = HashSet<Copy>()
    private val locks = Array(64) { Mutex() }
    private val cleanup = CoroutineScope(Dispatchers.IO)
    private val active = HashMap<File, Long>()
    private var epoch = 0L
    @Volatile var budgetBytes: Long = 4L shl 30

    /** Prefix of a job's owner name and of its claim files. */
    private const val JOB = "job:"

    /** Jobs that were given a copy, from just before they are submitted until they end. */
    private val given = HashSet<String>()

    /** Jobs that can still run or resume, or null while the journal has not been read. */
    @Volatile internal var resumableJobs: () -> Set<String>? = {
        // Staging is initialised before the job queue starts.
        if (runCatching { JobManager.loaded.value }.getOrDefault(false)) {
            JobManager.jobs.value.filterNot { it.status.finished }.mapTo(HashSet()) { it.id }
        } else null
    }

    /** Whether a saved connection still exists. Copies from a deleted one go. */
    @Volatile internal var connectionExists: (id: String) -> Boolean = { true }

    /** Where each open tab is. */
    private var tabs = emptyMap<String, Location>()

    private const val TAB = "tab:"

    /** Only complete generation directories survive a restart. Old split records are untrusted. */
    @Synchronized fun init(directory: File) {
        // A program in the terminal could have put a link here. Its target is not ours to clear.
        if (Files.isSymbolicLink(directory.toPath())) directory.delete()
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
                val sha256 = meta.getString("sha256")
                // Records from before this was noted count as decrypted when they came out of any archive.
                val decrypted = meta.optBoolean("decrypted", loc is Location.Archive)
                val value = Copy(file, meta.getString("version"), length, sha256, ticket, decrypted)
                value.verified = false
                val (notes, jobs) = generation.list().orEmpty().filter { it.startsWith(JOB) }
                    .partition { it.startsWith(JOB + ArchiveAccess.NOTE) }
                notes.forEach { File(generation, it).delete() } // noted items end with the process
                jobs.mapTo(value.jobs) { it.removePrefix(JOB) }
                // A tab's consent ends with the process. The jobs it gave the copy to keep it.
                val owners = if (ticket == null || jobOf(owner) != null) listOf(owner) else value.jobs.map { JOB + it }
                require(owners.isNotEmpty())
                // Only a job can still need it. Whether that job goes on is known once the journal is read.
                require(!decrypted || value.jobs.isNotEmpty() || jobOf(owner) != null)
                for (each in owners) staged.put(Key(loc, each), value)?.let(::dropUnlisted)
            } catch (_: Exception) {
                deleteTree(generation)
            }
        }
        evict(0)
    }

    private fun jobOf(owner: String?) = owner?.takeIf { it.startsWith(JOB) }?.removePrefix(JOB)

    /** A job reads only the version it started with, so a copy it lost cannot be made again. */
    private fun heldByJob(key: Key, copy: Copy, resumable: Set<String>?): Boolean {
        val jobs = copy.jobs + listOfNotNull(jobOf(key.owner))
        return if (resumable == null) jobs.isNotEmpty() else jobs.any { it in resumable || it in given }
    }

    /** Records beside the shared copy that [job] reads it, so a restart remembers. */
    private fun claim(key: Key, copy: Copy, job: String?) {
        if (job != null && key.owner == null) claim(copy, job)
    }

    private fun claim(copy: Copy, job: String) {
        if (!copy.jobs.add(job)) return
        try {
            File(copy.file.parentFile, JOB + job).createNewFile()
        } catch (_: IOException) {
            // The claim still holds until this process ends.
        }
    }

    /** Claims the shared copies a submitted job will read, which may be long before it first runs. */
    @Synchronized internal fun claim(container: Location, job: String) {
        for (at in generateSequence(container) { (it as? Location.Archive)?.container }) {
            val key = Key(at, null)
            staged[key]?.let { claim(key, it, job) }
        }
    }

    /** Lets [job] read the calling tab's copies of [containers]. No other tab or job can. */
    @Synchronized internal fun give(containers: List<Location>, job: String) {
        given.add(job)
        val tab = ArchivePasswords.owner
        for (container in containers) {
            staged[Key(container, null)]?.let { claim(it, job) }
            val copy = tab?.let { staged[Key(container, it)] } ?: continue
            staged[Key(container, JOB + job)] = copy
            claim(copy, job)
        }
    }

    /** [job] has ended. Removes the copies that only it could read. */
    @Synchronized internal fun release(job: String) {
        given.remove(job)
        for (copy in staged.values.toSet()) {
            if (copy.jobs.remove(job)) File(copy.file.parentFile, JOB + job).delete()
        }
        staged.filterKeys { it.owner == JOB + job }.forEach { (key, copy) ->
            staged.remove(key)
            dropUnlisted(copy)
        }
        dropUnused()
    }

    /** The open tabs and where they are now. Also call it when the journal is read or a connection was deleted. */
    @Synchronized internal fun tabsAt(now: Map<String, Location>) {
        for (copy in staged.values) copy.awaiting?.let { if (it !in now || now[it] != tabs[it]) copy.awaiting = null }
        tabs = now
        dropUnused()
    }

    /** The user cancelled or finished what [tab] made copies for. [work] may still be making one. */
    internal fun doneCopying(tab: String?, work: Job? = null) {
        cleanup.launch {
            work?.join()
            synchronized(this@ArchiveStaging) {
                for (copy in staged.values) if (copy.awaiting == tab.orEmpty()) copy.awaiting = null
                dropUnused()
            }
        }
    }

    /** Removes decrypted copies, and those from deleted connections, that no reader, job, noted item or tab uses. */
    private fun dropUnused(among: Collection<Copy> = staged.values.toSet()) {
        val going = among.filter { copy -> copy.leases == 0 && (copy.decrypted || orphaned(copy)) }
        if (going.isEmpty()) return
        val resumable = resumableJobs()
        for (copy in going) {
            val keys = staged.filterValues { it === copy }.keys
            if (keys.any { heldByJob(it, copy, resumable) }) continue
            // A tab can't read an archive of a deleted connection.
            if (!orphaned(copy) && (copy.awaiting != null || keys.any(::openInTab))) continue
            remove(copy)
        }
    }

    private fun orphaned(copy: Copy) = staged.any { (key, value) ->
        value === copy && key.container.remoteOrigin()?.let { !connectionExists(it.connectionId) } == true
    }

    private fun openInTab(key: Key) = tabs.any { (id, location) ->
        (key.owner == null || key.owner == TAB + id) &&
            generateSequence(location) { (it as? Location.Archive)?.container }.any { it == key.container }
    }

    /** Whether [container] is a member of an archive with encrypted content, at any depth. */
    internal fun decrypted(container: Location): Boolean = container is Location.Archive &&
        (ArchiveFileSystem.open(container.container).use { it.index.anyEncrypted } || decrypted(container.container))

    private fun directory() = dir ?: throw FsException(FsError.UNSUPPORTED, "Archive support is not initialised")

    private fun localFile(container: Location): File? =
        if (container is Location.Local) FileSystems.of(container).localPath(container)?.let(::File) else null

    /** ADR-0013: the W/ and strong forms of one tag are the same version when the size and
     * modification time are known and equal, which the identity's version also records.
     */
    private fun validator(e: dev.muntedcrocodile.filexplorer.fs.Entry): String? =
        if (e.size != null && e.modified != null) opaqueEntityTag(e.etag) ?: e.etag else e.etag

    internal fun identityOf(container: Location): Identity {
        val fs = FileSystems.of(container)
        val observed = fs.stat(container)
        val e = if (observed.type == EntryType.SYMLINK && container is Location.Local) {
            fs.stat(Location.Local(File(container.path).canonicalPath))
        } else observed
        if (e.type != EntryType.FILE) throw FsException(FsError.INVALID, "Choose a regular archive file")
        // A staged parent is pinned by its content, so re-staging identical bytes keeps
        // nested copies valid. A local parent is pinned by its descriptor's stat.
        val parent = if (container is Location.Archive) resolve(container.container).use {
            if (it.generation.content != null) it.version else it.generation.fingerprint()
        } else null
        val version = JSONArray().put(e.size).put(e.modified).put(e.device).put(e.inode)
            .put(e.changed).put(validator(e)).toString()
        val strong = parent != null || (e.inode != null && e.device != null && e.modified != null) ||
            strongEntityTag(e.etag) != null
        return Identity(e.size, e.modified, version, strong, e.etag?.takeIf { strong }, parent)
    }

    @Synchronized private fun current(key: Key, identity: Identity): Copy? {
        val generation = staged[key] ?: return null
        return generation.takeIf { it.file.isFile && it.file.length() == it.length && identity.revision == it.version }
    }

    /** Whether the copy that [consent] approved is complete, for [job]. Doesn't contact the server. */
    @Synchronized internal fun copied(consent: String, job: String): Boolean {
        val parts = JSONArray(consent)
        val container = Location.fromJson(parts.getJSONObject(0))
        val version = parts.optString(1)
        return listOf(null, JOB + job).any { owner ->
            staged[Key(container, owner)]?.let { it.version == version && it.file.isFile && it.file.length() == it.length } == true
        }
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
        val wanted = jobOf(ArchivePasswords.owner)?.let { ArchiveAccess.version(it, container) } ?: return find(container)
        val found = try { find(container) } catch (e: FsException) {
            val now = ArchiveErrors.stagingNeeded(e)?.takeIf { it.container == container } ?: throw e
            throw if (wanted.startsWith(now.version + ":")) FsException(FsError.INVALID,
                "The copy of ${container.name} that this job reads is gone. Open the archive again and start a new job.")
            else changedSinceStart(container)
        }
        if (found.version == wanted) return found
        found.close()
        throw changedSinceStart(container)
    }

    private fun changedSinceStart(container: Location) = FsException(FsError.INVALID,
        "${container.name} changed after this job was started. Open the archive again and start a new job.")

    private fun find(container: Location): Resolved {
        val identity = identityOf(container)
        localFile(container)?.let { file ->
            val path = { if (identityOf(container) != identity) changed() }
            if (FileSystems.of(container) !== LocalFileSystem) {
                val bound = generation(file, identity)
                return Resolved(file, identity, bound, {
                    path()
                    if (generation(file, identity) != bound) changed()
                }) {}
            }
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
                path()
                val flags = Os.fcntlInt(raw, OsConstants.F_GETFL, 0)
                Os.fcntlInt(raw, OsConstants.F_SETFL, flags and OsConstants.O_NONBLOCK.inv())
                ParcelFileDescriptor.dup(raw)
            } finally { Os.close(raw) }
            // The generation and every later check come from this one pinned descriptor.
            val bound = try { generation(Os.fstat(fd.fileDescriptor), identity) } catch (e: Throwable) {
                fd.close()
                throw e
            }
            return Resolved(File("/proc/self/fd/" + fd.fd), identity, bound, {
                path()
                if (generation(Os.fstat(fd.fileDescriptor), identity) != bound) changed()
            }) { fd.close() }
        }
        val key = Key(container, if (identity.strong) null else ArchivePasswords.owner)
        val copy = synchronized(this) {
            val value = current(key, identity)
                ?: throw FsException(FsError.UNSUPPORTED, "Copy " + container.name + " to app storage before opening it",
                    StagingNeeded(identity.request(container)))
            value.leases++
            claim(key, value, jobOf(ArchivePasswords.owner))
            value
        }
        try {
            copy.verify()
            val bound = generation(copy.file, identity, copy.sha256)
            val consent = copy.ticket?.let { Request(container, identity.size, identity.revision, it, key.owner).consent() }
            return Resolved(copy.file, identity, bound, {
                if (!copy.file.isFile || copy.file.length() != copy.length ||
                    generation(copy.file, identity, copy.sha256) != bound) changed()
            }, consent) { release(copy) }
        } catch (failure: Throwable) {
            synchronized(this) {
                if (staged[key] === copy) remove(copy)
                release(copy)
            }
            throw failure
        }
    }

    @Synchronized private fun release(generation: Copy) {
        generation.leases--
        if (generation.leases > 0) return
        if (generation in retired) retire(generation) else dropUnused(listOf(generation))
    }

    /** With [waitTurn], a caller waits in there while another one copies this archive. */
    suspend fun stage(request: Request, waitTurn: (suspend () -> Unit)? = null, onProgress: (Long, Long?) -> Unit = { _, _ -> }): File {
        val container = request.container
        val job = jobOf(ArchivePasswords.owner)
        val lock = locks[container.hashCode() and (locks.size - 1)]
        if (waitTurn == null) lock.lock() else while (!lock.tryLock()) waitTurn()
        return lock.unlockedAfter {
            val start = synchronized(this) { epoch }
            val identity = identityOf(container)
            if (request.consumed || request.version != identity.revision || request.sizeBytes != identity.size ||
                identity.strong != (request.ticket == null)) changed()
            val key = Key(container, if (identity.strong) null else request.owner ?: request.ticket)
            synchronized(this) { current(key, identity)?.also { claim(key, it, job) } }?.let {
                if (identity.strong) return@unlockedAfter it.file
                if (it.ticket == request.ticket) changed()
            }
            if ((identity.size ?: 0) > budgetBytes) quota()
            val decrypted = decrypted(container)
            val id = UUID.randomUUID()
            val part = File(directory(), "part-$id")
            val final = File(directory(), "generation-$id")
            if (!part.mkdir()) throw FsException(FsError.IO, "Cannot create an archive staging directory")
            val data = File(part, "data")
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                val fs = FileSystems.of(container)
                val raw = if (fs is RemoteFileSystem && identity.etag != null) {
                    fs.openInput(container, identity.etag, identity.size, identity.modified)
                } else fs.openInput(container)
                val count = DigestInputStream(raw, digest).use { input ->
                    copy(input, data, identity.size) { onProgress(it, identity.size) }
                }
                val sha256 = Transfer.hex(digest.digest())
                if (identityOf(container) != identity || data.length() != count) changed()
                File(part, "meta").writeText(JSONObject().put("container", container.toJson())
                    .put("version", identity.revision).put("length", count).put("sha256", sha256)
                    .put("ticket", request.ticket).put("owner", key.owner)
                    .put("decrypted", decrypted).toString())
                currentCoroutineContext().ensureActive()
                synchronized(this) {
                    // A job's consent is spent by now, so dropping its copy would end the job.
                    if (epoch != start && job == null) throw FsException(FsError.CANCELLED, "Archive cache cleared during copy")
                    Files.move(part.toPath(), final.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    val file = File(final, "data")
                    active.remove(data)
                    val copy = Copy(file, identity.revision, count, sha256, request.ticket, decrypted)
                    if (job == null) copy.awaiting = ArchivePasswords.owner?.removePrefix(TAB).orEmpty()
                    staged.put(key, copy)?.let(::dropUnlisted)
                    claim(key, copy, job)
                    // Whoever watches for deleted connections may have looked just before the copy was there.
                    // A job keeps its copy until it ends.
                    if (job == null && orphaned(copy)) {
                        remove(copy)
                        throw FsException(FsError.INVALID, "The connection was deleted.")
                    }
                    request.consume()
                    ArchiveFileSystem.invalidate(container)
                    file
                }
            } finally {
                deleteTree(part)
                synchronized(this) { active.remove(data) }
            }
        }
    }

    private inline fun <T> Mutex.unlockedAfter(block: () -> T): T = try { block() } finally { unlock() }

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

    private const val COLLECT_NANOS = 200_000_000L

    private suspend fun copy(input: InputStream, file: File, size: Long?, progress: suspend (Long) -> Unit): Long {
        var count = 0L
        val buffer = ByteArray(256 * 1024)
        file.outputStream().use { out ->
            while (true) {
                // A decoder can return as little as 512 bytes at a time. The checks below look at the whole
                // cache, so small pieces are collected first, but not for so long that progress stops.
                var n = 0
                var ended = false
                val since = System.nanoTime()
                do {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer, n, buffer.size - n)
                    if (read < 0) ended = true else n += read
                } while (!ended && n < buffer.size && System.nanoTime() - since < COLLECT_NANOS)
                if (n == 0) if (ended) break else continue
                if (size != null && n > size - count) changed()
                synchronized(this) {
                    evict(n.toLong())
                    if (n > budgetBytes - usedBytes() || directory().usableSpace < (64L shl 20) + n) {
                        val resumable = resumableJobs()
                        quota(staged.any { (key, copy) -> heldByJob(key, copy, resumable) })
                    }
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

    /** Everything on disk, including the copies [clear] keeps for unfinished jobs. */
    @Synchronized fun usedBytes(): Long = active.values.sum() + staged.values.toSet().sumOf { it.length } + retired.sumOf { it.length }

    /**
     * Removes every copy except those an unfinished job still needs. Copies of ended or removed
     * jobs go too. Never unlinks a live spool. In-flight downloads cannot publish across a clear,
     * unless a job is making them.
     */
    @Synchronized fun clear() {
        epoch++
        val resumable = resumableJobs()
        staged.filterNot { (key, copy) -> heldByJob(key, copy, resumable) }.values.toSet().forEach(::remove)
    }

    private fun evict(extra: Long) {
        if (extra <= budgetBytes - usedBytes()) return
        val resumable = resumableJobs()
        while (extra > budgetBytes - usedBytes()) {
            val oldest = staged.filter { (key, copy) -> copy.leases == 0 && !heldByJob(key, copy, resumable) }
                .minByOrNull { it.value.file.lastModified() } ?: break
            if (!remove(oldest.value)) break
        }
    }

    /** Takes [copy] from everyone who could read it. */
    private fun remove(copy: Copy): Boolean {
        for (key in staged.filterValues { it === copy }.keys) {
            staged.remove(key)
            ArchiveFileSystem.invalidate(key.container)
        }
        return retire(copy)
    }

    private fun dropUnlisted(copy: Copy) {
        if (copy !in staged.values) retire(copy)
    }

    private fun retire(generation: Copy): Boolean {
        val directory = generation.file.parentFile!!
        File(directory, "meta").delete()
        if (generation.leases == 0 && deleteTree(directory)) {
            retired.remove(generation)
            return true
        }
        retired.add(generation)
        return false
    }

    private fun changed(): Nothing = throw FsException(FsError.INVALID, "Archive changed. Review the copy request again.")
    private fun quota(heldByJobs: Boolean = false): Nothing = throw FsException(FsError.IO, "Archive cache limit or available space exceeded" +
        if (heldByJobs) ". Unfinished jobs keep their copies. Finish or cancel them to free space." else "")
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
