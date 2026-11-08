package dev.muntedcrocodile.filexplorer.remote

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msdtyp.FileTime
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.FileInformationClass
import com.hierynomus.msfscc.fileinformation.*
import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.*
import com.hierynomus.mssmb2.messages.SMB2QueryDirectoryRequest
import com.hierynomus.mssmb2.messages.SMB2QueryDirectoryResponse
import com.hierynomus.smbj.share.DiskEntry
import com.hierynomus.smbj.share.File
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.util.UUID
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Reported SMB facts, deliberately separate from durable object/version authorization. */
data class SmbProperties(val fileIndex: Long, val attributes: Long, val changeTime: Instant?)

/** SMB3-only adapter. It cannot supply durable source identity/revision, publication or
 * namespace durability. Existing jobs must retain sources and refuse those operations. */
class SmbStorageBackend(profiles: List<SmbProfile>) : StorageBackend, AutoCloseable {
    override val id = "smb3-v1"
    private val profiles = profiles.associateBy { it.endpoint.id }
    private val lock = Any()
    private var closed = false
    private val connections = mutableSetOf<SmbConnection>()
    private data class Stage(val value: StagedObject, val connection: SmbConnection, val file: File)
    private val stages = ConcurrentHashMap<Location, Stage>()
    internal val pendingStageHandleCount: Int get() = synchronized(lock) { stages.size }
    internal val activeConnectionCount: Int get() = synchronized(lock) { connections.size }
    init { require(this.profiles.size == profiles.size) { "Duplicate endpoint ID" } }
    override fun accepts(location: Location) = location is Location.Remote &&
        location.endpoint.protocol == RemoteProtocol.SMB3 && profiles[location.endpoint.id]?.endpoint == location.endpoint

    private fun remote(location: Location): Location.Remote {
        if (!accepts(location)) smbReject(FailureCode.INVALID_INPUT, "Unregistered SMB endpoint/share")
        return (location as Location.Remote).also { SmbNames.parts(it) }
    }
    private fun connection(loc: Location.Remote): SmbConnection = synchronized(lock) {
        if (closed) smbReject(FailureCode.DISCONNECTED, "SMB backend closed")
        SmbConnection(profiles.getValue(loc.endpoint.id)) { released -> synchronized(lock) {
            connections.remove(released)
            stages.entries.removeIf { it.value.connection === released }
        } }.also { connections.add(it) }
    }
    private suspend fun <T> connected(loc: Location.Remote, action: suspend (SmbConnection) -> T): T {
        val c = connection(loc)
        try { c.io { c.connect() }; return action(c) } finally { c.close() }
    }
    private val readAttrs = setOf(AccessMask.FILE_READ_ATTRIBUTES)
    private val sharedRead = setOf(SMB2ShareAccess.FILE_SHARE_READ)
    private val noFollow = setOf(SMB2CreateOptions.FILE_OPEN_REPARSE_POINT)
    private fun reparse(attributes: Long) = attributes and FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value != 0L
    private fun directory(attributes: Long) = attributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L
    private fun attrs(file: DiskEntry) = file.getFileInformation(FileAllInformation::class.java)
    /** Hold ordinary ancestors with no SMB write/delete sharing until the final operation.
     * The library resolver never follows substitutions. OPEN_REPARSE_POINT applies to each
     * opened component, not just the final flag. A server/local administrator can bypass SMB
     * sharing semantics; this is not a server filesystem sandbox or durable identity proof. */
    private fun <T> ancestors(c: SmbConnection, loc: Location.Remote, action: () -> T): T {
        val held = mutableListOf<DiskEntry>()
        try {
            val parts = SmbNames.parts(loc)
            val prefixes = listOf("") + parts.dropLast(1).indices.map { parts.take(it + 1).joinToString("\\") }
            for (path in prefixes) {
                val handle = c.share.openDirectory(path, readAttrs, EnumSet.noneOf(FileAttributes::class.java), sharedRead,
                    SMB2CreateDisposition.FILE_OPEN, noFollow)
                held.add(handle)
                val a = attrs(handle).basicInformation.fileAttributes
                if (reparse(a) || !directory(a)) smbUnsupported("SMB ancestor is not an observed ordinary directory")
            }
            return action()
        } finally { held.asReversed().forEach { it.close() } }
    }
    private fun open(c: SmbConnection, loc: Location.Remote, readData: Boolean = false): DiskEntry {
        val access = if (readData) readAttrs + AccessMask.FILE_READ_DATA else readAttrs
        return c.share.open(SmbNames.parts(loc).joinToString("\\"), access, emptySet(), sharedRead,
            SMB2CreateDisposition.FILE_OPEN, noFollow)
    }
    private fun time(value: FileTime): Metadata<Instant> = if (value.windowsTimeStamp == 0L || value.windowsTimeStamp == -1L)
        unknown() else Metadata.Reported(value.toInstant())
    private fun metadata(attributes: Long, size: Long, modified: FileTime, accessed: FileTime,
                         changed: FileTime, created: FileTime, links: Long? = null): EntryMetadata = EntryMetadata(
        type = when {
            reparse(attributes) -> Metadata.Synthetic(EntryType.OTHER, "SMB reparse point; tag/target not resolved or followed")
            directory(attributes) -> Metadata.Reported(EntryType.DIRECTORY)
            else -> Metadata.Synthetic(EntryType.REGULAR_FILE, "SMB non-directory without a reparse attribute; POSIX special type unknown")
        },
        sizeBytes = if (size >= 0) Metadata.Reported(size) else unknown(), modified = time(modified),
        accessed = time(accessed), changed = time(changed), created = time(created),
        linkCount = links?.let { Metadata.Reported(it) } ?: unknown(),
    )
    private fun entry(loc: Location.Remote, metadata: EntryMetadata) = DirectoryEntry(loc,
        SmbNames.parts(loc).lastOrNull() ?: "/", metadata,
        ObjectEvidence(null, null, metadata.sizeBytes, metadata.modified))
    private fun entry(loc: Location.Remote, a: FileAllInformation): DirectoryEntry {
        val b = a.basicInformation; val s = a.standardInformation
        return entry(loc, metadata(b.fileAttributes, s.endOfFile, b.lastWriteTime, b.lastAccessTime,
            b.changeTime, b.creationTime, s.numberOfLinks))
    }
    private fun inspect(c: SmbConnection, loc: Location.Remote): DirectoryEntry = ancestors(c, loc) {
        open(c, loc).use { entry(loc, attrs(it)) }
    }
    override suspend fun inspect(location: Location) = smbOutcome {
        val loc = remote(location); connected(loc) { c -> c.io { inspect(c, loc) } }
    }
    suspend fun properties(location: Location): Outcome<SmbProperties> = smbOutcome {
        val loc = remote(location)
        connected(loc) { c -> c.io { ancestors(c, loc) { open(c, loc).use {
            val a = attrs(it)
            SmbProperties(a.internalInformation.indexNumber, a.basicInformation.fileAttributes,
                time(a.basicInformation.changeTime).valueOrNull())
        } } } }
    }
    suspend fun protection(location: Location): Outcome<SmbProtection> = smbOutcome {
        val loc = remote(location); connected(loc) { it.protection }
    }
    override suspend fun parent(location: Location) = smbOutcome {
        val loc = remote(location)
        connected(loc) { c -> c.io { inspect(c, loc) } }
        if (loc.path.value == "/") ParentNavigation.Boundary(BoundaryKind.ENDPOINT_ROOT, "Approved SMB share root")
        else ParentNavigation.Available(loc.copy(path = AbsolutePath(loc.path.value.substringBeforeLast('/').ifEmpty { "/" })))
    }
    override suspend fun capabilities(location: Location) = smbOutcome {
        val loc = remote(location)
        val e = connected(loc) { c -> c.io { inspect(c, loc) } }
        val caps = Capability.entries.associateWith<Capability, CapabilitySupport> {
            CapabilitySupport.Unavailable("SMB durable identity/revision, publication and namespace sync are unproven")
        }.toMutableMap()
        if (e.metadata.type.valueOrNull() == EntryType.DIRECTORY) {
            caps[Capability.LIST] = CapabilitySupport.RequiresAuthorization("Server must authorize directory query")
            for (cap in listOf(Capability.CREATE_FILE, Capability.CREATE_DIRECTORY))
                caps[cap] = CapabilitySupport.RequiresAuthorization("Server must authorize exclusive FILE_CREATE")
        } else if (e.metadata.type.valueOrNull() == EntryType.REGULAR_FILE) {
            for (cap in listOf(Capability.READ, Capability.SEEK_READ))
                caps[cap] = CapabilitySupport.RequiresAuthorization("Unversioned read only; server must grant a protected live handle")
        }
        caps[Capability.WRITE] = CapabilitySupport.Unavailable("Only an original live exclusive-created stage can be written once")
        LocationCapabilities(caps)
    }
    override suspend fun list(location: Location, emit: suspend (ListingEvent) -> Unit): Outcome<Unit> {
        val result = smbOutcome {
            val loc = remote(location)
            connected(loc) { c ->
                // Each page remains bounded; no recursive walk and no whole-directory collector.
                val dir = c.io { ancestors(c, loc) {
                    val handle = c.share.openDirectory(SmbNames.parts(loc).joinToString("\\"),
                        readAttrs + AccessMask.FILE_LIST_DIRECTORY, EnumSet.noneOf(FileAttributes::class.java), sharedRead,
                        SMB2CreateDisposition.FILE_OPEN, noFollow)
                    try {
                        if (reparse(attrs(handle).basicInformation.fileAttributes)) smbUnsupported("SMB reparse directory traversal refused")
                        handle
                    } catch (e: Exception) { handle.close(); throw e }
                } }
                var previous: ByteArray? = null
                var pages = 0
                while (true) {
                    val batch = c.io {
                        val tree = c.share.treeConnect
                        val flags = if (pages == 0) setOf(SMB2QueryDirectoryRequest.SMB2QueryDirectoryFlags.SMB2_RESTART_SCANS) else emptySet()
                        val request = SMB2QueryDirectoryRequest(tree.negotiatedProtocol.dialect,
                            tree.session.sessionId, tree.treeId, dir.fileId, FileInformationClass.FileDirectoryInformation,
                            flags, 0, null, 65536)
                        val response = tree.session.send<SMB2QueryDirectoryResponse>(request)
                            .get(profiles.getValue(loc.endpoint.id).timeoutMillis.toLong(), TimeUnit.MILLISECONDS)
                        if (response.header.statusCode == NtStatus.STATUS_NO_MORE_FILES.value) null
                        else {
                            if (response.header.statusCode != NtStatus.STATUS_SUCCESS.value)
                                smbReject(FailureCode.IO, "SMB directory enumeration failed before completion")
                            val buffer = response.outputBuffer ?: smbReject(FailureCode.IO, "SMB empty directory page without completion")
                            if (++pages > 100000 || buffer.contentEquals(previous)) smbReject(FailureCode.IO, "SMB repeated or excessive directory pages")
                            previous = buffer
                            SmbDirectoryPage.decode(buffer).map { a ->
                                val child = SmbNames.child(loc, a.fileName)
                                entry(child, metadata(a.fileAttributes, a.endOfFile, a.lastWriteTime, a.lastAccessTime, a.changeTime, a.creationTime))
                            }
                        }
                    } ?: break
                    for (chunk in batch.chunked(128)) {
                        currentCoroutineContext().ensureActive()
                        emit(ListingEvent.Entries(chunk))
                    }
                }
                // Socket close releases directory handle even on cancellation/failure.
                emit(ListingEvent.Totals(Metadata.Unknown(UnknownReason.UNSUPPORTED)))
            }
        }
        if (result is Outcome.Failed) emit(ListingEvent.Incomplete(result.failure))
        return result
    }
    private fun validate(actual: ObjectEvidence, expected: ObjectEvidence): Nothing {
        if ((expected.sizeBytes.valueOrNull() != null && actual.sizeBytes.valueOrNull() != expected.sizeBytes.valueOrNull()) ||
            (expected.modified.valueOrNull() != null && actual.modified.valueOrNull() != expected.modified.valueOrNull()))
            smbReject(FailureCode.CHANGED, "SMB reported source facts changed")
        smbUnsupported("SMB file index/open FILEID and matching times do not prove durable object identity/revision")
    }
    override suspend fun openRead(location: Location, expected: ObjectEvidence?, offset: Long): Outcome<ContentReader> = smbOutcome {
        val loc = remote(location)
        if (offset < 0) smbReject(FailureCode.INVALID_INPUT, "Negative SMB offset")
        val c = connection(loc)
        try {
            c.io { c.connect() }
            val file = c.io { ancestors(c, loc) {
                val f = open(c, loc, true)
                try {
                    val a = attrs(f)
                    if (f !is File || reparse(a.basicInformation.fileAttributes)) smbUnsupported("SMB byte reads require an ordinary non-reparse file")
                    expected?.let { validate(entry(loc, a).evidence, it) }
                    f
                } catch (e: Exception) { f.close(); throw e }
            } }
            object : ContentReader {
                private var position = offset
                override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    checkBounds(buffer, offset, length); currentCoroutineContext().ensureActive()
                    if (length == 0) return 0
                    return c.io {
                        val count = file.read(buffer, position, offset, minOf(length, 65536))
                        if (count == 0 || count < -1 || count > minOf(length, 65536)) smbReject(FailureCode.IO, "Invalid SMB read result")
                        if (count > 0) position = Math.addExact(position, count.toLong())
                        count
                    }
                }
                override fun close() { c.close() }
            }
        } catch (e: Exception) { c.close(); throw e }
    }
    private fun exclusive(c: SmbConnection, loc: Location.Remote, kind: CreationKind): DiskEntry {
        var acknowledged = false
        try {
            return ancestors(c, loc) {
                c.share.open(SmbNames.parts(loc).joinToString("\\"), readAttrs + AccessMask.FILE_WRITE_DATA,
                    if (kind == CreationKind.DIRECTORY) setOf(FileAttributes.FILE_ATTRIBUTE_DIRECTORY) else setOf(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                    emptySet(), SMB2CreateDisposition.FILE_CREATE,
                    noFollow + if (kind == CreationKind.DIRECTORY) SMB2CreateOptions.FILE_DIRECTORY_FILE else SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)
                    .also { acknowledged = true }
            }
        } catch (e: Exception) {
            if (acknowledged) smbReject(FailureCode.AMBIGUOUS_OUTCOME, "SMB create acknowledged; handle release failed; reconcile parent")
            throw e
        }
    }
    override suspend fun create(parent: Location, rawName: String, kind: CreationKind) = smbOutcome(true) {
        val loc = SmbNames.child(remote(parent), rawName)
        connected(loc) { c -> c.io(true) {
            val f = exclusive(c, loc, kind)
            try { f.use { entry(loc, attrs(it)) } } catch (_: Exception) {
                smbReject(FailureCode.AMBIGUOUS_OUTCOME, "SMB create acknowledged; observation/close failed; reconcile parent")
            }
        } }
    }
    override suspend fun stage(parent: Location, operationId: String) = smbOutcome(true) {
        val loc = remote(parent)
        if (operationId.isBlank()) smbReject(FailureCode.INVALID_INPUT, "Stage operation attribution required")
        val c = connection(loc)
        try {
            c.io { c.connect() }
            c.io(true) {
                val target = SmbNames.child(loc, ".filexplorer-${UUID.randomUUID()}.partial")
                val f = exclusive(c, target, CreationKind.EMPTY_FILE) as File
                try {
                    val value = StagedObject(id, operationId, target, entry(target, attrs(f)).evidence)
                    synchronized(lock) {
                        if (closed || c.isClosed || c !in connections) smbReject(FailureCode.AMBIGUOUS_OUTCOME, "SMB stage closed; reconcile retained partial")
                        stages[target] = Stage(value, c, f)
                    }
                    value
                } catch (_: Exception) { smbReject(FailureCode.AMBIGUOUS_OUTCOME, "SMB created partial may exist; reconcile parent") }
            }
        } catch (e: Exception) { c.close(); throw e }
    }
    override suspend fun openWrite(stage: StagedObject, resume: ResumePoint?): Outcome<ContentWriter> = smbOutcome {
        remote(stage.location)
        if (stage.backendId != id) smbReject(FailureCode.INVALID_INPUT, "SMB stage backend mismatch")
        if (resume != null) smbUnsupported("SMB durable resume is unimplemented; retain partial and restart into a new stage")
        val held = synchronized(lock) {
            val s = stages[stage.location]
            if (s == null || s.value !== stage || s.connection.isClosed || !stages.remove(stage.location, s))
                smbUnsupported("Only the original live SMB stage may be consumed once")
            s
        }
        // Use cancellation-aware delivery so a lost writer is closed immediately too.
        held.connection.io {
            object : ContentWriter {
                private var position = 0L
                @Volatile private var done = false
                override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
                    checkBounds(buffer, offset, length); currentCoroutineContext().ensureActive()
                    if (done) smbReject(FailureCode.DISCONNECTED, "SMB writer closed")
                    var written = 0
                    while (written < length) {
                        val count = minOf(length - written, 65536)
                        held.connection.io(true) {
                            val n = held.file.write(buffer, position, offset + written, count)
                            if (n != count.toLong()) smbReject(FailureCode.AMBIGUOUS_OUTCOME, "SMB short write; retain partial for reconciliation")
                        }
                        written += count; position = Math.addExact(position, count.toLong())
                    }
                }
                override suspend fun checkpoint(): ObjectEvidence {
                    currentCoroutineContext().ensureActive()
                    smbUnsupported("SMB FLUSH cannot establish durable identity/revision or namespace publication; checkpoint refused")
                }
                @Synchronized override fun close() {
                    if (!done) {
                        done = true
                        try { held.file.close() } catch (e: Exception) { throw SmbIoException(smbFailure(e, true)) }
                        finally { held.connection.close() }
                    }
                }
            }
        }
    }
    /** Release handles only; explicitly no removal of a remote partial pathname. */
    suspend fun releaseStage(stage: StagedObject): Outcome<Unit> = smbOutcome {
        remote(stage.location)
        val held = synchronized(lock) {
            val s = stages[stage.location]
            if (s == null || s.value !== stage || !stages.remove(stage.location, s)) smbUnsupported("SMB stage handle unavailable")
            s
        }
        try { held.connection.io(true) { held.file.close() } } finally { held.connection.close() }
    }
    private suspend fun refuse(location: Location): Outcome<MutationReceipt> = smbOutcome {
        remote(location)
        smbUnsupported("SMB durable identity/revision, conditional publication and namespace durability are not implemented")
    }
    override suspend fun rename(source: SourceObject, parent: Location, rawName: String, destination: DestinationExpectation, guarantee: MutationGuarantee) = refuse(source.location)
    override suspend fun publish(stage: StagedObject, expected: ObjectEvidence, parent: Location, rawName: String, destination: DestinationExpectation, guarantee: MutationGuarantee) = refuse(stage.location)
    override suspend fun delete(source: SourceObject, guarantee: MutationGuarantee) = refuse(source.location)
    private suspend fun noMutation(location: Location): Outcome<DirectoryEntry> = smbOutcome {
        remote(location); smbUnsupported("SMB metadata/link mutation guarantees are not implemented")
    }
    override suspend fun setMode(source: SourceObject, mode: PosixMode) = noMutation(source.location)
    override suspend fun setOwner(source: SourceObject, uid: Int?, gid: Int?) = noMutation(source.location)
    override suspend fun setModified(source: SourceObject, time: Instant) = noMutation(source.location)
    override suspend fun createLink(parent: Location, rawName: String, target: LinkTarget, guarantee: MutationGuarantee) = noMutation(parent)
    override fun close() {
        val all = synchronized(lock) { closed = true; stages.clear(); connections.toList() }
        all.forEach { it.close() }
    }
}

/** Strict reversible UTF-16 identity/offset bounds around SMBJ's existing directory decoder.
 * No alternate names, short-name aliases or display normalization become operation paths. */
internal object SmbDirectoryPage {
    fun decode(bytes: ByteArray): List<FileDirectoryInformation> {
        if (bytes.isEmpty() || bytes.size > 65536) smbReject(FailureCode.IO, "Invalid SMB directory page size")
        val names = ArrayList<String>()
        val view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var start = 0
        while (true) {
            if (start > bytes.size - 64 || names.size >= 1024) smbReject(FailureCode.IO, "Invalid SMB directory record bounds")
            val next = view.getInt(start).toLong() and 0xffffffffL
            val length = view.getInt(start + 60).toLong() and 0xffffffffL
            if (length !in 2L..510L || length % 2 != 0L || length > bytes.size - start - 64L ||
                (next != 0L && (next < 64 + length || next > bytes.size - start - 64L || next % 8 != 0L)))
                smbReject(FailureCode.IO, "Invalid SMB directory record/name length")
            val name = try { Charsets.UTF_16LE.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes, start + 64, length.toInt())).toString()
            } catch (_: Exception) { smbUnsupported("SMB name is not reversible UTF-16") }
            names.add(name)
            if (next == 0L) break
            start += next.toInt()
        }
        val decoder = FileInformationFactory.getDecoder(FileDirectoryInformation::class.java)
        val iterator = FileInformationFactory.createFileInformationIterator(bytes, decoder)
        val result = ArrayList<FileDirectoryInformation>(names.size)
        var index = 0
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (index >= names.size || item.fileName != names[index++]) smbReject(FailureCode.IO, "SMB directory identity decoding mismatch")
            if (item.fileName !in setOf(".", "..")) { SmbNames.component(item.fileName); result.add(item) }
        }
        if (index != names.size) smbReject(FailureCode.IO, "Incomplete SMB directory page decoding")
        return result
    }
}
