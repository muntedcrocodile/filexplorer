package dev.muntedcrocodile.filexplorer.storage

import android.system.Os
import android.system.OsConstants.*
import android.system.StructStat
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import java.io.File
import java.io.FileDescriptor
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Paths
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/** Android public-API implementation. Path mutations offer CHECKED only, never pretend that
 * lstat + unlink/rename is a conditional syscall. Parents are pinned through /proc/self/fd.
 * Object evidence is scoped to this boot, avoiding accidental inode reuse across reboots.
 */
class LocalStorageBackend(private val principalNames: PrincipalNames = AndroidPrincipalNames()) : StorageBackend, OwnedIoInspection {
    companion object {
        private val retainedRenamePins = java.util.concurrent.ConcurrentLinkedQueue<Any>()
        /** IO-free selection of actual registered original namespace/session objects.
         * Does not construct a legacy Local delegate or enable global graph access. */
        fun configuredPrivateOnly(gate: PrivateIoGate, context: LocalStrictEvidenceContext,
            routes: LocalPrivateReadRouter): StorageBackend {
            routes.select(gate, context)
            return PrivateOnlyLocalStorageBackend(routes)
        }
        /** Explicit original-cohort composition only, not a graph certificate. Root
         * retains the actual IO owner before work. Existing defaults stay unchanged. */
        fun configuredNativeUserAndPrivate(gate:PrivateIoGate,context:LocalStrictEvidenceContext,
            routes:LocalPrivateReadRouter,retain:(NativeLocalIo)->Unit):StorageBackend{
            val shared=OwnedIoRegistry("android-local-v1")
            routes.select(gate,context)
            val io=NativeLocalIo.createWithRegistry(gate,context,shared,retain)
            return NativeUserLocalStorageBackend(io,routes)
        }
    }
    override val id = "android-local-v1"
    private val bootId by lazy { runCatching { File("/proc/sys/kernel/random/boot_id").readText().trim() }.getOrElse { "process-${UUID.randomUUID()}" } }
    override fun accepts(location: Location) = location is Location.Local
    private fun path(location: Location) = ((location as? Location.Local)?.navigationPath?.value
        ?: fail(FailureCode.INVALID_INPUT, "Expected local location")).trimEnd('/').ifEmpty { "/" }
    private fun local(path: String) = Location.Local(AbsolutePath(path))
    private fun child(parent: String, name: String): String { rawComponent(name); return "${parent.trimEnd('/')}/$name" }
    private fun instant(seconds: Long, nanos: Long) = Instant.ofEpochSecond(seconds, nanos)
    private fun evidence(s: StructStat) = ObjectEvidence(
        "$id:$bootId:${s.st_dev}:${s.st_ino}",
        "${s.st_ctim.tv_sec}:${s.st_ctim.tv_nsec}:${s.st_mtim.tv_sec}:${s.st_mtim.tv_nsec}:${s.st_size}:${s.st_mode}:${s.st_uid}:${s.st_gid}:${s.st_nlink}",
        Metadata.Reported(s.st_size.coerceAtLeast(0)), Metadata.Reported(instant(s.st_mtim.tv_sec, s.st_mtim.tv_nsec)),
    )
    private fun type(s: StructStat) = when (s.st_mode and S_IFMT) {
        S_IFDIR -> EntryType.DIRECTORY; S_IFREG -> EntryType.REGULAR_FILE; S_IFLNK -> EntryType.SYMBOLIC_LINK
        S_IFBLK -> EntryType.BLOCK_DEVICE; S_IFCHR -> EntryType.CHARACTER_DEVICE; S_IFIFO -> EntryType.FIFO
        S_IFSOCK -> EntryType.SOCKET; else -> EntryType.OTHER
    }
    private fun emulated(path: String): Boolean {
        val file = File(path)
        val resolved = if (file.name in setOf("", ".", "..")) file.canonicalPath
            else File(file.parentFile?.canonicalFile, file.name).path
        return resolved == "/storage/emulated" || resolved.startsWith("/storage/emulated/") ||
            resolved == "/mnt/runtime" || resolved.startsWith("/mnt/runtime/")
    }
    private fun entry(location: Location, s: StructStat = Os.lstat(path(location))): DirectoryEntry {
        val p = path(location)
        val synthetic = emulated(p)
        fun <T> posix(value: T): Metadata<T> = if (synthetic)
            Metadata.Synthetic(value, "Android emulated-storage access view; not underlying POSIX facts") else Metadata.Reported(value)
        return DirectoryEntry(location, p.trimEnd('/').substringAfterLast('/').let { if (it in setOf("", ".", "..")) File(p).canonicalFile.name.ifEmpty { "/" } else it }, EntryMetadata(
            type = Metadata.Reported(type(s)), mode = posix(PosixMode(s.st_mode and 0xFFF)),
            linkCount = posix(s.st_nlink), owner = posix(Principal(s.st_uid.toLong(), principalNames.user(s.st_uid))),
            group = posix(Principal(s.st_gid.toLong(), principalNames.group(s.st_gid))),
            sizeBytes = if (s.st_size >= 0) Metadata.Reported(s.st_size) else unknown(),
            modified = Metadata.Reported(instant(s.st_mtim.tv_sec, s.st_mtim.tv_nsec)),
            accessed = Metadata.Reported(instant(s.st_atim.tv_sec, s.st_atim.tv_nsec)),
            changed = Metadata.Reported(instant(s.st_ctim.tv_sec, s.st_ctim.tv_nsec)),
            symlinkTarget = if (type(s) == EntryType.SYMBOLIC_LINK) Metadata.Reported(Os.readlink(p)) else unknown(),
            resolvedLocalPath = runCatching { Metadata.Reported(AbsolutePath(File(p).canonicalPath)) }.getOrElse { unknown() },
            inode = posix(BigInteger(java.lang.Long.toUnsignedString(s.st_ino))),
            device = posix(BigInteger(java.lang.Long.toUnsignedString(s.st_dev))),
            allocatedBlocks = if (s.st_blocks >= 0) Metadata.Reported(BlockCount(s.st_blocks, 512)) else unknown(),
        ), evidence(s))
    }
    override suspend fun inspect(location: Location) = withContext(Dispatchers.IO) { guarded(location) { entry(location) } }
    override suspend fun capabilities(location: Location) = withContext(Dispatchers.IO) { guarded(location) {
        val p = path(location); val s = Os.lstat(p); val t = type(s)
        val caps = mutableMapOf<Capability, CapabilitySupport>()
        fun allow(vararg values: Capability) { values.forEach { caps[it] = CapabilitySupport.Supported } }
        fun auth(vararg values: Capability) { values.forEach { caps[it] = CapabilitySupport.RequiresAuthorization("Kernel permissions are rechecked on execution") } }
        if (t == EntryType.REGULAR_FILE && Os.access(p, R_OK)) allow(Capability.READ, Capability.SEEK_READ)
        if (t == EntryType.REGULAR_FILE && Os.access(p, W_OK)) allow(Capability.WRITE, Capability.RESUME_WRITE)
        if (t == EntryType.DIRECTORY) {
            if (Os.access(p, R_OK or X_OK)) allow(Capability.LIST)
            if (Os.access(p, W_OK or X_OK)) allow(Capability.CREATE_FILE, Capability.CREATE_DIRECTORY, Capability.SYMBOLIC_LINK)
        }
        if (!emulated(p)) { allow(Capability.POSIX_MODE); if (t != EntryType.SYMBOLIC_LINK) auth(Capability.CHMOD, Capability.CHOWN, Capability.SET_MODIFIED_TIME) }
        caps[Capability.DELETE] = CapabilitySupport.Unavailable("Conditional identity-checked unlink unavailable; SPI offers explicit CHECKED policy")
        caps[Capability.RENAME] = CapabilitySupport.Unavailable("Conditional identity-checked rename unavailable; SPI offers explicit CHECKED policy")
        caps[Capability.ATOMIC_REPLACE] = CapabilitySupport.Unavailable("No public compare-and-replace syscall")
        LocationCapabilities(caps)
    } }
    override suspend fun parent(location: Location) = withContext(Dispatchers.IO) { guarded(location) {
        val p = path(location).trimEnd('/').ifEmpty { "/" }
        if (p == "/") ParentNavigation.Boundary(BoundaryKind.FILESYSTEM_ROOT, "Filesystem root")
        else {
            // Keep symlink/.. navigation semantics; do not canonicalize the address.
            val target = File(p).parent ?: "/"
            if (!Os.access(target, X_OK)) ParentNavigation.Boundary(BoundaryKind.ACCESS_LIMIT, "Parent access denied")
            else ParentNavigation.Available(local(target))
        }
    } }
    override suspend fun list(location: Location, emit: suspend (ListingEvent) -> Unit): Outcome<Unit> = withContext(Dispatchers.IO) {
        val result = guarded(location) {
            val p = path(location)
            if (type(Os.lstat(p)) != EntryType.DIRECTORY) unsupported("List requires a directory, not a symlink")
            var total = 0L
            Files.newDirectoryStream(Paths.get(p)).use { stream ->
                val batch = ArrayList<DirectoryEntry>(128)
                for (item in stream) {
                    currentCoroutineContext().ensureActive()
                    if (item != Paths.get(item.toString())) unsupported("Filename cannot be represented losslessly by the core String location model")
                    val value = entry(local(child(p, item.fileName.toString())))
                    total = Math.addExact(total, value.metadata.allocatedBlocks.valueOrNull()?.count ?: 0)
                    batch += value
                    if (batch.size == 128) { emit(ListingEvent.Entries(batch.toList())); batch.clear() }
                }
                if (batch.isNotEmpty()) emit(ListingEvent.Entries(batch.toList()))
            }
            emit(ListingEvent.Totals(Metadata.Reported(BlockCount(total, 512))))
        }
        if (result is Outcome.Failed) emit(ListingEvent.Incomplete(result.failure))
        result
    }
    private fun openRegular(p: String, flags: Int): FileDescriptor {
        // O_NONBLOCK prevents a swapped FIFO from blocking before fstat rejects it.
        val fd = Os.open(p, flags or O_NOFOLLOW or O_CLOEXEC or O_NONBLOCK, 0)
        try { if (type(Os.fstat(fd)) != EntryType.REGULAR_FILE) unsupported("Byte IO requires a regular file; links are preserved") }
        catch (e: Exception) { Os.close(fd); throw e }
        return fd
    }
    override suspend fun openRead(location: Location, expected: ObjectEvidence?, offset: Long): Outcome<ContentReader> = resourceIo {
        guarded(location) {
            if (offset < 0) fail(FailureCode.INVALID_INPUT, "Negative read offset")
            val fd = openRegular(path(location), O_RDONLY)
            try {
                expected?.let { validateEvidence(evidence(Os.fstat(fd)), it) }
                Os.lseek(fd, offset, SEEK_SET)
                LocalReader(fd)
            } catch (e: Exception) { Os.close(fd); throw e }
        }
    }
    private class LocalReader(private val fd: FileDescriptor) : ContentReader {
        @Volatile private var closed = false
        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            bounds(buffer, offset, length); check(!closed)
            if (length == 0) return 0
            return cancellableIo({ close() }) { Os.read(fd, buffer, offset, length).let { if (it == 0) -1 else it } }
        }
        @Synchronized override fun close() { if (!closed) { closed = true; Os.close(fd) } }
    }
    /** Pins the selected directory even if another process renames an ancestor. */
    private inline fun <T> inParent(parent: Location, block: (String) -> T): T {
        val fd = Os.open(path(parent), O_RDONLY or O_NONBLOCK or O_CLOEXEC, 0)
        try {
            if (type(Os.fstat(fd)) != EntryType.DIRECTORY) unsupported("Parent must be a directory")
            // FileDescriptor has no public integer accessor. /proc resolution via dup PFD is public.
            val parcel = android.os.ParcelFileDescriptor.dup(fd)
            parcel.use { return block("/proc/self/fd/${it.fd}") }
        } finally { Os.close(fd) }
    }
    override suspend fun create(parent: Location, rawName: String, kind: CreationKind) = withContext(Dispatchers.IO) { guarded(parent, true) {
        rawComponent(rawName)
        inParent(parent) { pinned ->
            val target = child(pinned, rawName)
            when (kind) {
                CreationKind.EMPTY_FILE -> Os.close(Os.open(target, O_WRONLY or O_CREAT or O_EXCL or O_CLOEXEC or O_NOFOLLOW, 0x180))
                CreationKind.DIRECTORY -> Os.mkdir(target, 0x1C0)
            }
            entry(local(child(path(parent), rawName)), Os.lstat(target))
        }
    } }
    override suspend fun stage(parent: Location, operationId: String): Outcome<StagedObject> {
        if (operationId.isBlank()) return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Operation ID required", parent))
        return guarded(parent) {
            val value = create(parent, ".filexplorer-${UUID.randomUUID()}.partial", CreationKind.EMPTY_FILE).get()
            StagedObject(id, operationId, value.location, value.evidence)
        }
    }
    override suspend fun openWrite(stage: StagedObject, resume: ResumePoint?) = resourceIo { guarded(stage.location) {
        if (stage.backendId != id) fail(FailureCode.INVALID_INPUT, "Staging backend mismatch")
        val fd = openRegular(path(stage.location), O_RDWR)
        try {
            val stat = Os.fstat(fd)
            val expected = resume?.expected ?: stage.initialEvidence
            validateEvidence(evidence(stat), expected)
            if (stage.initialEvidence.objectToken != expected.objectToken) fail(FailureCode.CHANGED, "Staging identity changed")
            val offset = resume?.offset ?: 0
            if (stat.st_size != offset) fail(FailureCode.CHANGED, "Staging length differs from checkpoint")
            if (resume != null) {
                val hash = MessageDigest.getInstance("SHA-256"); val bytes = ByteArray(64 * 1024); var remaining = offset
                while (remaining > 0) {
                    currentCoroutineContext().ensureActive()
                    val count = Os.read(fd, bytes, 0, minOf(bytes.size.toLong(), remaining).toInt())
                    if (count <= 0) fail(FailureCode.CHANGED, "Retained prefix ended early")
                    hash.update(bytes, 0, count); remaining -= count
                }
                if (hash.digest().joinToString("") { "%02x".format(it) } != resume.prefixSha256.hex)
                    fail(FailureCode.CHANGED, "Retained prefix digest mismatch")
                validateEvidence(evidence(Os.fstat(fd)), expected)
            }
            Os.lseek(fd, offset, SEEK_SET)
            object : ContentWriter {
                @Volatile private var closed = false
                override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
                    bounds(buffer, offset, length); check(!closed)
                    var done = 0
                    while (done < length) {
                        currentCoroutineContext().ensureActive()
                        val count = cancellableIo({ close() }) { Os.write(fd, buffer, offset + done, minOf(length - done, 64 * 1024)) }
                        if (count <= 0) throw java.io.IOException("Write made no progress")
                        done += count
                    }
                }
                override suspend fun checkpoint(): ObjectEvidence = cancellableIo({ close() }) { Os.fsync(fd); evidence(Os.fstat(fd)) }
                @Synchronized override fun close() { if (!closed) { closed = true; Os.close(fd) } }
            }
        } catch (e: Exception) { Os.close(fd); throw e }
    } }
    private fun checked(guarantee: MutationGuarantee) {
        if (guarantee == MutationGuarantee.CONDITIONAL) unsupported("Android public API lacks conditional identity/version mutation")
    }
    private fun checkAt(p: String, expected: ObjectEvidence) { validateEvidence(evidence(Os.lstat(p)), expected) }
    private fun checkDestination(p: String, expected: DestinationExpectation) {
        when (expected) {
            DestinationExpectation.Absent -> {
                try { Os.lstat(p) } catch (e: android.system.ErrnoException) { if (e.errno == ENOENT) return else throw e }
                fail(FailureCode.CONFLICT, "Destination exists")
            }
            is DestinationExpectation.Existing -> checkAt(p, expected.expected)
        }
    }
    /** Called AFTER the namespace mutation, while both parent descriptors remain pinned.
     * A failed sync/check is ambiguous, never permission for a move worker to delete source.
     * Nonregular renames do not establish durability of an entire directory tree/link target.
     */
    private fun syncPublication(target: String, observed: DirectoryEntry, parents: List<String>): PublicationDurability {
        if (observed.metadata.type.valueOrNull() != EntryType.REGULAR_FILE) return PublicationDurability.NOT_CONFIRMED
        try {
            val fd = openRegular(target, O_RDONLY)
            try {
                validateEvidence(evidence(Os.fstat(fd)), observed.evidence)
                Os.fsync(fd)
                for (parent in parents.distinct()) {
                    val directory = Os.open(parent, O_RDONLY or O_NONBLOCK or O_CLOEXEC, 0)
                    try {
                        if (type(Os.fstat(directory)) != EntryType.DIRECTORY) unsupported("Pinned parent is not a directory")
                        Os.fsync(directory)
                    } finally { Os.close(directory) }
                }
                validateEvidence(evidence(Os.fstat(fd)), observed.evidence)
                checkAt(target, observed.evidence)
            } finally { Os.close(fd) }
            return PublicationDurability.DATA_AND_NAMESPACE_SYNCED
        } catch (e: Exception) {
            fail(FailureCode.AMBIGUOUS_OUTCOME, "Publication changed namespace but sync/identity acknowledgement failed; reconcile")
        }
    }
    private fun publicationReceipt(target: String, location: Location, expectedIdentity: String?, guarantee: MutationGuarantee,
        parents: List<String>): MutationReceipt = try {
        val observed = entry(location, Os.lstat(target))
        if (expectedIdentity == null || observed.evidence.objectToken != expectedIdentity)
            fail(FailureCode.AMBIGUOUS_OUTCOME, "Published identity changed; reconcile before cleanup")
        MutationReceipt(observed, guarantee, syncPublication(target, observed, parents))
    } catch (e: Exception) {
        fail(FailureCode.AMBIGUOUS_OUTCOME, "Namespace changed but publication acknowledgement failed; reconcile")
    }
    override suspend fun rename(source: SourceObject, parent: Location, rawName: String,
        destination: DestinationExpectation, guarantee: MutationGuarantee): Outcome<MutationReceipt> = withContext(Dispatchers.IO) {
        renameAdmission(guarantee)?.let { return@withContext it }
        // Legacy direct callers choose now; queued jobs supply their earlier persisted binding.
        // Both paths execute the SAME bound primitive, with no unbound syscall fallback.
        when (val selected = guarded(parent) {
            checked(guarantee); rawComponent(rawName)
            val observed = entry(parent)
            if (observed.metadata.type.valueOrNull() != EntryType.DIRECTORY) unsupported("Rename parent must be a directory")
            DirectoryBinding(DirectoryIdentity(parent, observed.evidence.objectToken!!))
        }) {
            is Outcome.Failed -> selected
            is Outcome.Success -> rename(source, selected.value, rawName, destination, guarantee)
        }
    }
    override suspend fun publish(stage: StagedObject, expected: ObjectEvidence, parent: Location, rawName: String,
        destination: DestinationExpectation, guarantee: MutationGuarantee): Outcome<MutationReceipt> = withContext(Dispatchers.IO) {
        when (val selected = guarded(parent) {
            checked(guarantee)
            val observed = entry(parent)
            if (observed.metadata.type.valueOrNull() != EntryType.DIRECTORY) unsupported("Publication parent must be a directory")
            DirectoryBinding(DirectoryIdentity(parent, observed.evidence.objectToken!!))
        }) {
            is Outcome.Failed -> selected
            is Outcome.Success -> publish(stage, expected, selected.value, rawName, destination, guarantee)
        }
    }
    override suspend fun delete(source: SourceObject, guarantee: MutationGuarantee) = withContext(Dispatchers.IO) { guarded(source.location, true) {
        checked(guarantee)
        val p = path(source.location)
        if (p.trimEnd('/').isEmpty() || File(p).name in setOf(".", "..")) fail(FailureCode.INVALID_INPUT, "Cannot delete navigation boundary")
        inParent(local(File(p).parent ?: "/")) { pinned ->
            val target = child(pinned, File(p).name)
            checkAt(target, source.expected)
            Os.remove(target) // unlink for files/links; rmdir for empty directories
        }
        MutationReceipt(null, guarantee)
    } }
    private suspend fun metadataChange(source: SourceObject, action: (FileDescriptor) -> Unit) = withContext(Dispatchers.IO) { guarded(source.location, true) {
        if (emulated(path(source.location))) unsupported("Emulated-storage POSIX facts are synthetic")
        val fd = Os.open(path(source.location), O_RDONLY or O_NOFOLLOW or O_NONBLOCK or O_CLOEXEC, 0)
        try {
            val s = Os.fstat(fd)
            if (type(s) !in setOf(EntryType.REGULAR_FILE, EntryType.DIRECTORY)) unsupported("Metadata action supports regular files/directories only")
            validateEvidence(evidence(s), source.expected)
            action(fd)
            entry(source.location, Os.fstat(fd))
        } finally { Os.close(fd) }
    } }
    override suspend fun setMode(source: SourceObject, mode: PosixMode) = metadataChange(source) { Os.fchmod(it, mode.bits) }
    override suspend fun setOwner(source: SourceObject, uid: Int?, gid: Int?): Outcome<DirectoryEntry> {
        if ((uid != null && uid < 0) || (gid != null && gid < 0) || (uid == null && gid == null))
            return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Nonnegative owner/group ID required", source.location))
        return metadataChange(source) { Os.fchown(it, uid ?: -1, gid ?: -1) }
    }
    override suspend fun setModified(source: SourceObject, time: Instant) = metadataChange(source) { fd ->
        android.os.ParcelFileDescriptor.dup(fd).use { parcel ->
            Files.setLastModifiedTime(Paths.get("/proc/self/fd/${parcel.fd}"), java.nio.file.attribute.FileTime.from(time))
        }
    }
    override suspend fun createLink(parent: Location, rawName: String, target: LinkTarget, guarantee: MutationGuarantee) = withContext(Dispatchers.IO) { guarded(parent, true) {
        rawComponent(rawName)
        inParent(parent) { pinned ->
            val dest = child(pinned, rawName)
            when (target) {
                is LinkTarget.Symbolic -> {
                    if (target.rawTarget.isEmpty() || '\u0000' in target.rawTarget) fail(FailureCode.INVALID_INPUT, "Invalid symbolic link target")
                    Os.symlink(target.rawTarget, dest)
                }
                is LinkTarget.Hard -> {
                    checked(guarantee)
                    val p = path(target.source.location)
                    inParent(local(File(p).parent ?: "/")) { from ->
                        val source = child(from, File(p).name)
                        checkAt(source, target.source.expected)
                        Os.link(source, dest)
                        if (evidence(Os.lstat(dest)).objectToken != target.source.expected.objectToken)
                            fail(FailureCode.AMBIGUOUS_OUTCOME, "Linked identity changed; reconcile destination")
                    }
                }
            }
            entry(local(child(path(parent), rawName)), Os.lstat(dest))
        }
    } }
    private inner class BoundChain(val binding: DirectoryBinding, private val strictCleanup: Boolean = false) : AutoCloseable {
        val directories = ArrayList<Pair<DirectoryIdentity, android.os.ParcelFileDescriptor>>()
        var containing: Pair<DirectoryIdentity, android.os.ParcelFileDescriptor>? = null
        private var anchorName: String? = null
        val pinned: String get() = "/proc/self/fd/${directories.last().second.fd}"
        private fun component(parent: DirectoryIdentity, child: DirectoryIdentity): String {
            val prefix = path(parent.location).trimEnd('/') + "/"
            val value = path(child.location)
            if (!value.startsWith(prefix)) fail(FailureCode.INVALID_INPUT, "Binding is not a direct local child chain")
            return value.removePrefix(prefix).also(::rawComponent)
        }
        private fun identity(stat: StructStat, expected: DirectoryIdentity) {
            if (type(stat) != EntryType.DIRECTORY || evidence(stat).objectToken != expected.objectToken)
                fail(FailureCode.CHANGED, "Chosen directory identity changed")
        }
        fun open() {
            val chain = listOf(binding.anchor) + binding.descendants
            for ((index, expected) in chain.withIndex()) {
                val target = if (index == 0) path(expected.location) else child(pinned, component(chain[index - 1], expected))
                val fd = Os.open(target, O_RDONLY or O_NOFOLLOW or O_NONBLOCK or O_CLOEXEC, 0)
                try {
                    identity(Os.fstat(fd), expected)
                    val parcel = android.os.ParcelFileDescriptor.dup(fd)
                    try { directories += expected to parcel }
                    catch (failure: Throwable) { closeAcquired(parcel, failure); throw failure }
                } finally { closeAcquired(fd) }
            }
            val anchor = path(binding.anchor.location)
            if (anchor != "/") {
                val slash = anchor.lastIndexOf('/')
                val name = anchor.substring(slash + 1).also(::rawComponent)
                val parent = anchor.substring(0, slash).ifEmpty { "/" }
                val fd = Os.open(parent, O_RDONLY or O_NOFOLLOW or O_NONBLOCK or O_CLOEXEC, 0)
                try {
                    val stat = Os.fstat(fd)
                    if (type(stat) != EntryType.DIRECTORY) unsupported("Anchor namespace parent must be a directory")
                    val parcel = android.os.ParcelFileDescriptor.dup(fd)
                    try { containing = DirectoryIdentity(local(parent), evidence(stat).objectToken!!) to parcel }
                    catch (failure: Throwable) { closeAcquired(parcel, failure); throw failure }
                    anchorName = name
                } finally { closeAcquired(fd) }
            }
            validate()
        }
        fun validate() {
            containing?.let { (expected, parcel) ->
                identity(Os.fstat(parcel.fileDescriptor), expected)
                identity(Os.lstat(path(expected.location)), expected)
                identity(Os.lstat(child("/proc/self/fd/${parcel.fd}", anchorName!!)), binding.anchor)
            }
            for ((index, pair) in directories.withIndex()) {
                val (expected, parcel) = pair
                identity(Os.fstat(parcel.fileDescriptor), expected)
                // Verify the original address AND the link relative to the pinned predecessor.
                identity(Os.lstat(path(expected.location)), expected)
                if (index > 0) {
                    val previous = directories[index - 1]
                    identity(Os.lstat(child("/proc/self/fd/${previous.second.fd}", component(previous.first, expected))), expected)
                }
            }
        }
        fun sync() { directories.forEach { Os.fsync(it.second.fileDescriptor) }; containing?.let { Os.fsync(it.second.fileDescriptor) } }
        override fun close() {
            var failed = false
            for (parcel in directories.asReversed().map { it.second } + listOfNotNull(containing?.second)) {
                try { parcel.close() } catch (_: Exception) { retainedRenamePins += parcel; failed = true }
            }
            if (failed && strictCleanup) throw PinCloseFailure()
        }
    }
    private fun renameAdmission(guarantee: MutationGuarantee): Outcome.Failed? = when {
        guarantee == MutationGuarantee.CONDITIONAL -> Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Source identity/version-conditioned mutation unavailable"))
        retainedRenamePins.isNotEmpty() -> Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Pinned descriptor cleanup remains uncertain; new bound mutation refused in this process"))
        else -> null
    }
    private class PinCloseFailure : java.io.IOException("Pinned directory cleanup uncertain")
    private fun closeAcquired(fd: FileDescriptor) {
        try { Os.close(fd) } catch (_: Exception) { retainedRenamePins += fd; throw PinCloseFailure() }
    }
    private fun closeAcquired(parcel: android.os.ParcelFileDescriptor, primary: Throwable) {
        try { parcel.close() } catch (_: Exception) { retainedRenamePins += parcel; primary.addSuppressed(PinCloseFailure()) }
    }
    /** No inspect-then-unbound fallback. All destination effects use the held final descriptor. */
    private suspend fun <T> boundMutation(parent: DirectoryBinding, strictCleanup: Boolean = false,
        action: (BoundChain, () -> Unit) -> T): Outcome<T> = withContext(Dispatchers.IO) { guarded(parent.parent.location, true) {
        val owned = parent.copy(descendants = parent.descendants.toList())
        if (owned.anchor.location !is Location.Local) fail(FailureCode.INVALID_INPUT, "Local directory binding required")
        var effected = false
        try {
            BoundChain(owned, strictCleanup).use { chain ->
                chain.open(); chain.validate()
                val result = action(chain) { effected = true }
                chain.validate()
                result
            }
        } catch (e: CancellationException) { throw e }
          catch (e: Exception) {
            if (effected || e is PinCloseFailure || e.suppressed.any { it is PinCloseFailure })
                fail(FailureCode.AMBIGUOUS_OUTCOME, "Bound mutation/cleanup occurred but lineage/sync/result is uncertain")
            if (e is android.system.ErrnoException && e.errno in setOf(ENOENT, ENOTDIR, ELOOP))
                fail(FailureCode.CHANGED, "Chosen directory path/lineage changed before effect")
            throw e
        }
    } }
    override suspend fun syncDirectory(directory: DirectoryBinding): Outcome<MutationReceipt> = boundMutation(directory) { chain, effected ->
        val observed = entry(directory.parent.location, Os.fstat(chain.directories.last().second.fileDescriptor))
        effected(); chain.sync()
        validateEvidence(evidence(Os.fstat(chain.directories.last().second.fileDescriptor)), observed.evidence)
        chain.validate()
        // CONDITIONAL describes only identity-bound fd sync; it grants no destructive authority.
        MutationReceipt(observed, MutationGuarantee.CONDITIONAL, PublicationDurability.DATA_AND_NAMESPACE_SYNCED)
    }
    override suspend fun create(parent: DirectoryBinding, rawName: String, kind: CreationKind, guarantee: MutationGuarantee): Outcome<MutationReceipt> =
        boundMutation(parent) { chain, effected ->
            rawComponent(rawName)
            if (kind == CreationKind.DIRECTORY) checked(guarantee) // mkdir->open association race is explicit CHECKED only
            val target = child(chain.pinned, rawName)
            val fd = when (kind) {
                CreationKind.EMPTY_FILE -> Os.open(target, O_RDWR or O_CREAT or O_EXCL or O_CLOEXEC or O_NOFOLLOW, 0x180).also { effected() }
                CreationKind.DIRECTORY -> {
                    Os.mkdir(target, 0x1C0); effected() // EEXIST never opens/adopts the old object
                    Os.open(target, O_RDONLY or O_NOFOLLOW or O_NONBLOCK or O_CLOEXEC, 0)
                }
            }
            try {
                val stat = Os.fstat(fd)
                val expectedType = if (kind == CreationKind.DIRECTORY) EntryType.DIRECTORY else EntryType.REGULAR_FILE
                if (type(stat) != expectedType) fail(FailureCode.AMBIGUOUS_OUTCOME, "Observed creation type differs")
                // For files this is the O_EXCL-created fd, held throughout. mkdir cannot return
                // an fd: CHECKED accepts the separate post-mkdir/pre-open association race.
                val observed = entry(local(child(path(parent.parent.location), rawName)), stat)
                checkAt(target, observed.evidence)
                Os.fsync(fd); chain.sync()
                validateEvidence(evidence(Os.fstat(fd)), observed.evidence); checkAt(target, observed.evidence)
                MutationReceipt(observed, guarantee, PublicationDurability.DATA_AND_NAMESPACE_SYNCED)
            } finally { Os.close(fd) }
        }
    override suspend fun stage(parent: DirectoryBinding, operationId: String, guarantee: MutationGuarantee): Outcome<StagedObject> {
        if (operationId.isBlank()) return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Operation ID required"))
        return when (val created = create(parent, ".filexplorer-${UUID.randomUUID()}.partial", CreationKind.EMPTY_FILE, guarantee)) {
            is Outcome.Failed -> created
            is Outcome.Success -> {
                val value = created.value.observed ?: return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Stage created without evidence"))
                Outcome.Success(StagedObject(id, operationId, value.location, value.evidence))
            }
        }
    }
    override suspend fun rename(source: SourceObject, parent: DirectoryBinding, rawName: String, destination: DestinationExpectation,
        guarantee: MutationGuarantee): Outcome<MutationReceipt> = renameBound(source, parent, rawName, destination, guarantee)
    private suspend fun renameBound(source: SourceObject, parent: DirectoryBinding, rawName: String, destination: DestinationExpectation,
        guarantee: MutationGuarantee, publicationStage: StagedObject? = null): Outcome<MutationReceipt> = renameAdmission(guarantee) ?: boundMutation(parent, strictCleanup = true) { chain, effected ->
        checked(guarantee); rawComponent(rawName)
        val sourcePath = path(source.location)
        val sourceName = File(sourcePath).name.also(::rawComponent)
        val sourceParent = local(File(sourcePath).parent ?: "/")
        val sourceStat = Os.lstat(path(sourceParent))
        if (type(sourceStat) != EntryType.DIRECTORY) unsupported("Source parent must be a directory, not a link")
        val fromBinding = DirectoryBinding(DirectoryIdentity(sourceParent, evidence(sourceStat).objectToken!!))
        BoundChain(fromBinding, strictCleanup = true).use { from ->
            from.open()
            val a = child(from.pinned, sourceName); val b = child(chain.pinned, rawName)
            checkAt(a, source.expected); checkDestination(b, destination)
            if (publicationStage != null) {
                stageName(publicationStage, fromBinding)
                if (type(Os.lstat(a)) != EntryType.REGULAR_FILE) unsupported("Publication supports regular owned staging files only")
                if (sourceName == rawName && fromBinding.parent.objectToken == parent.parent.objectToken)
                    fail(FailureCode.INVALID_INPUT, "Stage and publication are the same name")
                if (destination is DestinationExpectation.Existing && destination.expected.objectToken == source.expected.objectToken)
                    fail(FailureCode.INVALID_INPUT, "Publication cannot be a rename no-op between inode aliases")
            }
            from.validate(); chain.validate()
            if (destination == DestinationExpectation.Absent) {
                // Actual owned PFD integers, live through the entire syscall + sync + validation.
                // Kernel absence is atomic; source name/version remains explicitly CHECKED.
                NativeNoReplace.rename(from.directories.last().second.fd, sourceName, chain.directories.last().second.fd, rawName)
            } else Os.rename(a, b)
            effected()
            val receipt = publicationReceipt(b, local(child(path(parent.parent.location), rawName)), source.expected.objectToken,
                guarantee, listOf(from.pinned, chain.pinned))
            from.sync(); chain.sync(); from.validate(); chain.validate()
            checkAt(b, receipt.observed!!.evidence)
            if (publicationStage != null) {
                try {
                    if (evidence(Os.lstat(a)).objectToken == publicationStage.initialEvidence.objectToken)
                        fail(FailureCode.AMBIGUOUS_OUTCOME, "Replacement retained/reintroduced the original alias; not adopted")
                } catch (e: android.system.ErrnoException) { if (e.errno != ENOENT) throw e }
                checkAt(b, receipt.observed.evidence)
                receipt.copy(publicationStage = PublicationStage(publicationStage, PublicationStageDisposition.CONSUMED))
            } else receipt
        }
    }
    private fun stageName(stage: StagedObject, parent: DirectoryBinding): String {
        if (stage.backendId != id || stage.operationId.isBlank() || stage.initialEvidence.objectToken == null || stage.initialEvidence.revisionToken == null)
            fail(FailureCode.INVALID_INPUT, "Original owned stage attribution/evidence required")
        val name = File(path(stage.location)).name.also(::rawComponent)
        if (path(stage.location) != child(path(parent.parent.location), name))
            fail(FailureCode.INVALID_INPUT, "Owned stage must be a direct child of the exact chosen parent")
        return name
    }
    override suspend fun publish(stage: StagedObject, expected: ObjectEvidence, parent: DirectoryBinding, rawName: String,
        destination: DestinationExpectation, guarantee: MutationGuarantee): Outcome<MutationReceipt> {
        if (stage.backendId != id || stage.initialEvidence.objectToken != expected.objectToken)
            return Outcome.Failed(Failure(FailureCode.CHANGED, "Staging identity mismatch", stage.location))
        if (destination is DestinationExpectation.Existing)
            return renameBound(SourceObject(stage.location, expected), parent, rawName, destination, guarantee, stage)
        return boundMutation(parent, strictCleanup = true) { chain, effected ->
            checked(guarantee); rawComponent(rawName)
            val sourceName = stageName(stage, parent)
            if (sourceName == rawName) fail(FailureCode.INVALID_INPUT, "Stage and publication are the same name")
            val a = child(chain.pinned, sourceName); val b = child(chain.pinned, rawName)
            checkAt(a, expected)
            if (type(Os.lstat(a)) != EntryType.REGULAR_FILE) unsupported("Publication supports regular owned staging files only")
            chain.validate(); Os.link(a, b); effected()
            val receipt = publicationReceipt(b, local(child(path(parent.parent.location), rawName)), expected.objectToken, guarantee, listOf(chain.pinned))
            val alias = entry(stage.location, Os.lstat(a))
            validateEvidence(alias.evidence, receipt.observed!!.evidence)
            chain.sync(); chain.validate(); checkAt(a, alias.evidence); checkAt(b, receipt.observed.evidence)
            receipt.copy(publicationStage = PublicationStage(stage, PublicationStageDisposition.RETAINED_ALIAS, ObservedObject(stage.location, alias.evidence)))
        }
    }
    override suspend fun cleanupPublishedStage(stage: StagedObject, expectedAlias: ObjectEvidence, published: SourceObject,
        parent: DirectoryBinding, guarantee: MutationGuarantee): Outcome<MutationReceipt> =
        renameAdmission(guarantee) ?: if (expectedAlias.objectToken.isNullOrBlank() || expectedAlias.revisionToken.isNullOrBlank() ||
            published.expected.objectToken.isNullOrBlank() || published.expected.revisionToken.isNullOrBlank())
            Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Strong current alias and publication identity/revision required", stage.location))
        else boundMutation(parent, strictCleanup = true) { chain, effected ->
            val name = stageName(stage, parent)
            val targetName = File(path(published.location)).name.also(::rawComponent)
            if (name == targetName || path(published.location) != child(path(parent.parent.location), targetName))
                fail(FailureCode.INVALID_INPUT, "Alias and publication must be distinct names in the chosen parent")
            if (expectedAlias.objectToken != stage.initialEvidence.objectToken || published.expected.objectToken != stage.initialEvidence.objectToken)
                fail(FailureCode.CHANGED, "Cleanup is not the original owned stage/published inode")
            val alias = child(chain.pinned, name); val target = child(chain.pinned, targetName)
            val fd = openRegular(target, O_RDONLY)
            try {
                val before = Os.fstat(fd)
                validateEvidence(evidence(before), published.expected); validateEvidence(evidence(before), expectedAlias)
                checkAt(alias, expectedAlias); checkAt(target, published.expected); chain.validate()
                if (before.st_nlink < 2) fail(FailureCode.CHANGED, "Publication has no observed retained alias")
                NativeNoReplace.unlinkAlias(chain.directories.last().second.fd, name); effected() // CHECKED check-to-unlink race is NOT a conditional inode unlink.
                val after = Os.fstat(fd)
                if (after.st_ino != before.st_ino || after.st_dev != before.st_dev || after.st_nlink != before.st_nlink - 1 ||
                    after.st_size != before.st_size || after.st_mode != before.st_mode || after.st_uid != before.st_uid || after.st_gid != before.st_gid ||
                    after.st_mtim.tv_sec != before.st_mtim.tv_sec || after.st_mtim.tv_nsec != before.st_mtim.tv_nsec)
                    fail(FailureCode.AMBIGUOUS_OUTCOME, "Alias cleanup changed more than its known link transition")
                try { Os.lstat(alias); fail(FailureCode.AMBIGUOUS_OUTCOME, "Alias name occupied after cleanup; not adopted or removed") }
                catch (e: android.system.ErrnoException) { if (e.errno != ENOENT) throw e }
                val observed = entry(published.location, after)
                Os.fsync(fd); chain.sync()
                validateEvidence(evidence(Os.fstat(fd)), observed.evidence); checkAt(target, observed.evidence); chain.validate()
                MutationReceipt(observed, guarantee, PublicationDurability.DATA_AND_NAMESPACE_SYNCED)
            } finally { closeAcquired(fd) }
        }
    override suspend fun createLink(parent: DirectoryBinding, rawName: String, target: LinkTarget,
        guarantee: MutationGuarantee): Outcome<MutationReceipt> = boundMutation(parent) { chain, effected ->
        rawComponent(rawName)
        val dest = child(chain.pinned, rawName)
        when (target) {
            is LinkTarget.Symbolic -> {
                if (target.rawTarget.isEmpty() || '\u0000' in target.rawTarget) fail(FailureCode.INVALID_INPUT, "Invalid symbolic link target")
                Os.symlink(target.rawTarget, dest); effected()
            }
            is LinkTarget.Hard -> {
                checked(guarantee)
                val p = path(target.source.location)
                inParent(local(File(p).parent ?: "/")) { from ->
                    val source = child(from, File(p).name)
                    checkAt(source, target.source.expected); chain.validate(); Os.link(source, dest); effected()
                    if (evidence(Os.lstat(dest)).objectToken != target.source.expected.objectToken)
                        fail(FailureCode.AMBIGUOUS_OUTCOME, "Linked identity changed; reconcile destination")
                }
            }
        }
        MutationReceipt(entry(local(child(path(parent.parent.location), rawName)), Os.lstat(dest)), guarantee)
        // No symlink durability acknowledgement: a transfer must retain its source.
    }

    override fun observedPathCapabilities() = setOf(ObservedPathVerb.READ, ObservedPathVerb.READ_OWNED, ObservedPathVerb.CREATE_FILE, ObservedPathVerb.WRITE_FRESH, ObservedPathVerb.REPLACE_FILE, ObservedPathVerb.RENAME, ObservedPathVerb.DELETE)
    private fun observedAdmission() { if (retainedRenamePins.isNotEmpty()) fail(FailureCode.AMBIGUOUS_OUTCOME, "Prior descriptor ownership uncertain; observed mutation refused") }
    private fun observedEncoding(value: String) {
        try { Charsets.UTF_8.newEncoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(value)) }
        catch (_: java.nio.charset.CharacterCodingException) { unsupported("Observed local address/name cannot round-trip losslessly as UTF8") }
    }
    private val observedFresh = java.util.concurrent.ConcurrentHashMap<Location, ObservedPathOutput>()
    private fun fileObservation(source: ObservedPathSource, afterRead: Boolean = false): DirectoryEntry {
        observedEncoding(path(source.location))
        return entry(source.location).also {
        checkObserved(it, source, afterRead)
        if (it.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE)) unsupported("Observed-path scope is regular files only; links/directories refused")
    }
    }
    /** Captured physical descriptors protect the actually opened namespace, not the original
     * occupant of a weak caller observation. No DirectoryIdentity is minted from that caller. */
    private inner class ObservedParent(val expected: ObservedPathDirectory, private val afterOwnDirectoryRead: Boolean = false) : AutoCloseable {
        val parcel: android.os.ParcelFileDescriptor
        private val captured: ObjectEvidence
        val pinned get() = "/proc/self/fd/${parcel.fd}"
        init {
            observedEncoding(path(expected.location))
            val fd = Os.open(path(expected.location), O_RDONLY or O_NOFOLLOW or O_NONBLOCK or O_CLOEXEC, 0)
            var duplicate: android.os.ParcelFileDescriptor? = null; var closeAttempted = false
            try {
                duplicate = android.os.ParcelFileDescriptor.dup(fd)
                closeAttempted = true; closeAcquired(fd); parcel = duplicate
            } catch (failure: Throwable) {
                if (!closeAttempted) try { closeAcquired(fd) } catch (close: Exception) { failure.addSuppressed(close) }
                duplicate?.let { closeAcquired(it, failure) }; throw failure
            }
            try {
                val actual = entry(expected.location, Os.fstat(parcel.fileDescriptor))
                if (actual.metadata.type != Metadata.Reported(EntryType.DIRECTORY)) unsupported("Observed parent is not a directory")
                checkObserved(actual, ObservedPathSource(expected.location, expected.expected), afterRead = afterOwnDirectoryRead)
                captured = actual.evidence
            } catch (failure: Throwable) { closeAcquired(parcel, failure); throw failure }
        }
        fun validate() {
            val held = Os.fstat(parcel.fileDescriptor); val named = Os.lstat(path(expected.location))
            if (type(held) != EntryType.DIRECTORY || type(named) != EntryType.DIRECTORY ||
                evidence(held).objectToken != captured.objectToken || evidence(named).objectToken != captured.objectToken)
                fail(FailureCode.CHANGED, "Observed parent moved/replaced after opening; original namespace not acknowledged")
        }
        fun after(): ObservedPathDirectory { validate(); return ObservedPathDirectory(expected.location, PathObservation.from(entry(expected.location, Os.fstat(parcel.fileDescriptor)))) }
        override fun close() { try { parcel.close() } catch (_: Exception) { retainedRenamePins += parcel; throw PinCloseFailure() } }
    }
    private suspend fun <T> observedMutation(location: Location, action: suspend (beforeEffect: () -> Unit, effected: () -> Unit) -> T): Outcome<T> {
        currentCoroutineContext().ensureActive()
        val caller = currentCoroutineContext()
        return try { withContext(NonCancellable + Dispatchers.IO) { guarded(location, true) {
            observedAdmission()
            var effected = false
            try { action({ caller.ensureActive() }, { effected = true }) }
            catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) {
                if (effected) fail(FailureCode.AMBIGUOUS_OUTCOME, "Observed-path mutation outcome/ownership uncertain; reconcile retained addresses")
                throw failure
            }
        } } } catch (failure: Exception) {
            try { caller.ensureActive() } catch (cancel: CancellationException) { if (failure !is CancellationException) cancel.addSuppressed(java.io.IOException("Observed operation requires reconciliation")); throw cancel }
            throw failure
        }
    }
    private val ownedReads = OwnedIoRegistry(id)
    override fun inspectOwnedIo(limit: Int) = ownedReads.inspectOwnedIo(limit)
    override suspend fun openReadOwnedObserved(request: ObservedReadRequest, retain: (OwnedObservedRead) -> Unit): Outcome<Unit> {
        val frozen = try { request.owned() } catch (_: Exception) { return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Invalid owned read request")) }
        val location = frozen.source.location as? Location.Local
            ?: return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Owned Local context unavailable"))
        val raw = location.navigationPath.value
        val parts = raw.removePrefix("/").split('/')
        if (frozen.maxObservedBytes == 0L || frozen.offsetBytes != 0L || frozen.source.interpretation != ObservedPathInterpretation.REPORTED_REGULAR_FILE ||
            parts.size > 64 || parts.any { it.isEmpty() || it in setOf(".", "..") || '\u0000' in it })
            return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Owned Local read request unavailable"))
        val slot = when (val r = ownedReads.reserve(OwnedIoOperation.READ)) { is Outcome.Success -> r.value; is Outcome.Failed -> return r }
        val holder = object : OwnedObservedReadOwner(frozen, id, ownedReads, slot) {
            val resources = ArrayList<() -> Unit>()
            var fd: FileDescriptor? = null
            fun adopt(rawFd: FileDescriptor): android.os.ParcelFileDescriptor {
                resources += { Os.close(rawFd) }
                if (type(Os.fstat(rawFd)) != EntryType.DIRECTORY) unsupported("Owned Local ancestry is not an ordinary directory")
                val parcel = android.os.ParcelFileDescriptor.dup(rawFd)
                resources += { parcel.close() }; return parcel
            }
            override suspend fun acquire(): DirectoryEntry {
                fileObservation(frozen.source)
                var parent = adopt(Os.open("/", O_RDONLY or O_NONBLOCK or O_NOFOLLOW or O_CLOEXEC, 0))
                for (part in parts.dropLast(1)) parent = adopt(Os.open("/proc/self/fd/${parent.fd}/$part", O_RDONLY or O_NONBLOCK or O_NOFOLLOW or O_CLOEXEC, 0))
                fd = Os.open("/proc/self/fd/${parent.fd}/${parts.last()}", O_RDONLY or O_NOFOLLOW or O_CLOEXEC or O_NONBLOCK, 0)
                val opened = fd!!; resources += { Os.close(opened) }
                val stat = Os.fstat(opened)
                if (type(stat) != EntryType.REGULAR_FILE) unsupported("Owned Local reader requires regular file")
                return entry(location, stat)
            }
            override suspend fun readActual(buffer: ByteArray, length: Int): Int = Os.read(fd!!, buffer, 0, length).let { if (it == 0) -1 else it }
            override suspend fun inspectAfter(): DirectoryEntry {
                val actual = entry(location, Os.fstat(fd!!)); checkAt(path(location), actual.evidence); return actual
            }
            override fun abortActual() { } // Actual regular/nonblocking read task is joined; no unsafe close/reused-FD retry.
            override suspend fun closeActualAndJoin() {
                var failed = false
                for (close in resources.asReversed()) try { close() } catch (_: Exception) { failed = true }
                if (failed) throw java.io.IOException("Owned Local descriptor close unconfirmed")
                resources.clear(); fd = null
            }
        }
        return holder.open(retain)
    }
    override suspend fun openReadObserved(source: ObservedPathSource, offset: Long): Outcome<ContentReader> = resourceIo { guarded(source.location) {
        if (offset != 0L) unsupported("Observed-path reads cannot resume a weak snapshot")
        fileObservation(source)
        val fd = openRegular(path(source.location), O_RDONLY)
        try {
            checkObserved(entry(source.location, Os.fstat(fd)), source)
            object : ContentReader {
                private var closed = false
                override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    bounds(buffer, offset, length); check(!closed); if (length == 0) return 0
                    return cancellableIo({ close() }) { val n = Os.read(fd, buffer, offset, length); if (n == 0) -1 else n }
                }
                @Synchronized override fun close() { if (!closed) { closed = true; closeAcquired(fd) } }
            }
        } catch (failure: Throwable) { try { closeAcquired(fd) } catch (close: Exception) { failure.addSuppressed(close) }; throw failure }
    } }
    override suspend fun createFileObserved(parent: ObservedPathDirectory, rawName: String, operationId: String, maxDirectoryEntries: Int, afterOwnDirectoryRead: Boolean,
        retain: suspend (ObservedPathOutput) -> Unit): Outcome<ObservedPathMutationReceipt> = observedMutation(parent.location) { beforeEffect, effected ->
        rawComponent(rawName); observedEncoding(rawName); require(operationId.isNotBlank() && maxDirectoryEntries in 1..100_000)
        ObservedParent(parent, afterOwnDirectoryRead).use { held ->
            held.validate()
            val outputLocation = local(child(path(parent.location), rawName))
            beforeEffect()
            val fd = Os.open(child(held.pinned, rawName), O_CREAT or O_EXCL or O_WRONLY or O_NOFOLLOW or O_CLOEXEC, 0x180)
            effected()
            try {
                // Actual known created address is retained BEFORE any other suspension/query.
                retain(ObservedPathOutput(id, operationId, outputLocation))
                val actual = entry(outputLocation, Os.fstat(fd)); checkAt(path(outputLocation), actual.evidence); held.validate()
                val output = ObservedPathOutput(id, operationId, outputLocation, PathObservation.from(actual))
                observedFresh[outputLocation] = output; retain(output)
                ObservedPathMutationReceipt(ObservedPathResult(ObservedPathSource(outputLocation, output.observed!!), held.after(),
                    listOf(ObservedPathCheck.EXACT_PARENT_OBSERVATION, ObservedPathCheck.LOCAL_EXCLUSIVE_CREATE, ObservedPathCheck.ACTUAL_RETURNED_ADDRESS_AND_NAME) +
                        if (afterOwnDirectoryRead) listOf(ObservedPathCheck.READ_ACCESS_TIME_MAY_CHANGE) else emptyList()))
            } finally { closeAcquired(fd) }
        }
    }
    override suspend fun openWriteObserved(output: ObservedPathOutput): Outcome<ObservedPathWriter> = resourceIo { guarded(output.location, true) {
        observedAdmission()
        if (output.backendId != id || !observedFresh.remove(output.location, output)) unsupported("Only this process's fresh returned output may open once; no weak resume")
        val expected = output.observed ?: unsupported("Output observation unavailable")
        val source = ObservedPathSource(output.location, expected)
        fileObservation(source)
        if (expected.metadata.sizeBytes.valueOrNull() != 0L) unsupported("Fresh output no longer empty")
        observedWriter(source, truncate = false, currentCoroutineContext())
    } }
    override suspend fun openReplaceObserved(source: ObservedPathSource): Outcome<ObservedPathWriter> = resourceIo { guarded(source.location, true) {
        observedAdmission(); fileObservation(source); observedWriter(source, truncate = true, currentCoroutineContext())
    } }
    private fun observedWriter(source: ObservedPathSource, truncate: Boolean, caller: kotlin.coroutines.CoroutineContext): ObservedPathWriter {
        val fd = openRegular(path(source.location), O_WRONLY)
        try {
            checkObserved(entry(source.location, Os.fstat(fd)), source)
            caller.ensureActive()
            if (truncate) Os.ftruncate(fd, 0) // caller persisted OPEN_TRUNCATE intent, no O_TRUNC before fd checks.
            return object : ObservedPathWriter {
                private var closed = false
                override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
                    bounds(buffer, offset, length); check(!closed); var count = 0
                    while (count < length) { val n = cancellableIo({ close() }) { Os.write(fd, buffer, offset + count, length - count) }; if (n <= 0) fail(FailureCode.IO, "Observed writer made no progress"); count += n }
                }
                override suspend fun finish(): ObservedPathMutationReceipt {
                    check(!closed)
                    val result = cancellableIo({ close() }) {
                        Os.fsync(fd)
                        val actual = entry(source.location, Os.fstat(fd)); checkAt(path(source.location), actual.evidence)
                        observedWriteResultMismatch(actual, source)?.let { throw StorageFailure(it) }
                        ObservedPathMutationReceipt(ObservedPathResult(ObservedPathSource(actual.location, PathObservation.from(actual)), null,
                            listOf(ObservedPathCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_EFFECT, ObservedPathCheck.DIRECT_NON_ATOMIC_WRITE)))
                    }
                    close(); return result
                }
                @Synchronized override fun close() { if (!closed) { closed = true; closeAcquired(fd) } }
            }
        } catch (failure: Throwable) { try { closeAcquired(fd) } catch (close: Exception) { failure.addSuppressed(close) }; throw failure }
    }
    override suspend fun renameObserved(source: ObservedPathSource, parent: ObservedPathDirectory, rawName: String,
        destination: ObservedPathDestinationExpectation, maxDirectoryEntries: Int, afterOwnDirectoryRead: Boolean, retain: suspend (Location) -> Unit): Outcome<ObservedPathMutationReceipt> = observedMutation(source.location) { beforeEffect, effected ->
        rawComponent(rawName); observedEncoding(rawName); require(maxDirectoryEntries in 1..100_000)
        if (File(path(source.location)).parent != path(parent.location)) fail(FailureCode.INVALID_INPUT, "Rename must stay in the exact chosen parent")
        ObservedParent(parent, afterOwnDirectoryRead).use { held ->
            val before = fileObservation(source); val from = File(path(source.location)).name
            val targetLocation = local(child(path(parent.location), rawName)); val a = child(held.pinned, from); val b = child(held.pinned, rawName)
            if (from == rawName) fail(FailureCode.INVALID_INPUT, "Rename is the same name")
            checkObserved(entry(source.location, Os.lstat(a)), source)
            when (destination) {
                ObservedPathDestinationExpectation.Absent -> Unit
                is ObservedPathDestinationExpectation.Existing -> {
                    if (destination.source.location != targetLocation) fail(FailureCode.INVALID_INPUT, "Replacement target address differs")
                    val target = fileObservation(destination.source)
                    if (target.evidence.objectToken == before.evidence.objectToken) fail(FailureCode.INVALID_INPUT, "Rename aliases are a no-op")
                }
            }
            held.validate(); beforeEffect()
            when (destination) {
                ObservedPathDestinationExpectation.Absent -> NativeNoReplace.rename(held.parcel.fd, from, held.parcel.fd, rawName)
                is ObservedPathDestinationExpectation.Existing -> Os.rename(a, b)
            }
            effected(); retain(targetLocation)
            val actual = entry(targetLocation, Os.lstat(b))
            if (actual.evidence.objectToken != before.evidence.objectToken || actual.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE))
                fail(FailureCode.AMBIGUOUS_OUTCOME, "Observed rename selected a changed file")
            held.validate()
            ObservedPathMutationReceipt(ObservedPathResult(ObservedPathSource(actual.location, PathObservation.from(actual)), held.after(),
                listOf(ObservedPathCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_EFFECT, ObservedPathCheck.EXACT_PARENT_OBSERVATION, ObservedPathCheck.RENAME_ACKNOWLEDGED) +
                    if (afterOwnDirectoryRead) listOf(ObservedPathCheck.READ_ACCESS_TIME_MAY_CHANGE) else emptyList()))
        }
    }
    override suspend fun deleteObserved(source: ObservedPathSource, maxDirectoryEntries: Int): Outcome<ObservedPathMutationReceipt> = observedMutation(source.location) { beforeEffect, effected ->
        require(maxDirectoryEntries in 1..100_000)
        val before = fileObservation(source)
        val parentLocation = local(File(path(source.location)).parent ?: "/")
        val parent = ObservedPathDirectory(parentLocation, PathObservation.from(entry(parentLocation)))
        ObservedParent(parent).use { held ->
            val name = File(path(source.location)).name; val fd = openRegular(child(held.pinned, name), O_RDONLY)
            try {
                checkObserved(entry(source.location, Os.fstat(fd)), source); held.validate()
                beforeEffect(); NativeNoReplace.unlinkAlias(held.parcel.fd, name); effected()
                val after = Os.fstat(fd)
                if (evidence(after).objectToken != before.evidence.objectToken || after.st_nlink != before.metadata.linkCount.valueOrNull()?.minus(1))
                    fail(FailureCode.AMBIGUOUS_OUTCOME, "Observed unlink did not remove the checked file link")
                try { Os.lstat(child(held.pinned, name)); fail(FailureCode.AMBIGUOUS_OUTCOME, "Deleted pathname has another occupant") }
                catch (e: android.system.ErrnoException) { if (e.errno != ENOENT) throw e }
                held.validate()
                ObservedPathMutationReceipt(ObservedPathResult(null, held.after(), listOf(ObservedPathCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_EFFECT, ObservedPathCheck.DELETE_ACKNOWLEDGED, ObservedPathCheck.POST_DELETE_ADDRESS_ABSENT)))
            } finally { closeAcquired(fd) }
        }
    }

}
