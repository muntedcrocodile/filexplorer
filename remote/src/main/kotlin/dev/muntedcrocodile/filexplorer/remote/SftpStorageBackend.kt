package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import net.schmizz.sshj.sftp.*
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** SFTP-only storage adapter. No shell/PTY, trust discovery or durable identity inference. */
class SftpStorageBackend(profiles: List<SftpProfile>) : StorageBackend, AutoCloseable {
    override val id = "sftp-v3-v1"
    private val profiles = profiles.associateBy { it.endpoint.id }
    private val lock = Any()
    private var closed = false
    private val connections = mutableSetOf<SftpConnection>()
    private data class Stage(val value: StagedObject, val connection: SftpConnection, val file: RemoteFile)
    private val stages = ConcurrentHashMap<Location, Stage>()
    /** Resource-lifetime diagnostic, contains no paths/credentials or fabricated identities. */
    internal val pendingStageHandleCount: Int get() = synchronized(lock) { stages.size }
    init { require(this.profiles.size == profiles.size) { "Duplicate endpoint ID" } }
    override fun accepts(location: Location) = location is Location.Remote &&
        location.endpoint.protocol == RemoteProtocol.SFTP && profiles[location.endpoint.id]?.endpoint == location.endpoint

    private fun remote(location: Location): Location.Remote {
        if (!accepts(location)) reject(FailureCode.INVALID_INPUT, "Unregistered SFTP endpoint")
        val loc = location as Location.Remote
        val path = loc.path.value
        if (path.any { it.isSurrogate() } && !validUtf8(path)) reject(FailureCode.INVALID_INPUT, "Unencodable SFTP path")
        if (path.split('/').any { it == "." || it == ".." })
            reject(FailureCode.INVALID_INPUT, "Dot components require explicit navigation")
        return loc
    }
    private fun validUtf8(value: String) = runCatching {
        Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(value))
    }.isSuccess
    private fun decodeUtf8(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: Exception) { unsupported("SFTP name or link target is not reversible UTF-8") }
    private fun linkTarget(c: SftpConnection, loc: Location.Remote): String {
        val engine = c.sftp.sftpEngine
        val response = engine.request(engine.newRequest(PacketType.READLINK).putString(loc.path.value))
            .retrieve(engine.timeoutMs.toLong(), TimeUnit.MILLISECONDS).ensurePacketTypeIs(PacketType.NAME)
        if (response.readUInt32AsInt() != 1) reject(FailureCode.IO, "Invalid SFTP readlink reply")
        return decodeUtf8(response.readBytes())
    }
    private fun component(name: String) {
        if (name.isEmpty() || name in setOf(".", "..") || name.any { it == '/' || it == '\u0000' } || !validUtf8(name))
            reject(FailureCode.INVALID_INPUT, "Invalid raw SFTP name component")
    }
    private fun child(parent: Location.Remote, name: String): Location.Remote {
        component(name)
        return parent.copy(path = AbsolutePath(parent.path.value.trimEnd('/') + "/" + name))
    }
    private fun connection(loc: Location.Remote): SftpConnection = synchronized(lock) {
        if (closed) reject(FailureCode.DISCONNECTED, "SFTP backend closed")
        SftpConnection(profiles.getValue(loc.endpoint.id)) { released -> synchronized(lock) {
            connections.remove(released)
            stages.entries.removeIf { it.value.connection === released }
        } }
            .also { connections.add(it) }
    }
    private suspend fun <T> connected(loc: Location.Remote, block: suspend (SftpConnection) -> T): T {
        val c = connection(loc)
        try { c.io { c.connect() }; return block(c) } finally { c.close() }
    }
    /** Reject observed links; never recursively traverse the fixture's cycle or broken link.
     * V3 cannot make this walk atomic against a concurrent malicious pathname replacement. */
    private fun inspectPath(c: SftpConnection, loc: Location.Remote): FileAttributes {
        val path = loc.path.value.trimEnd('/').ifEmpty { "/" }
        var prefix = ""
        val parts = path.split('/').filter { it.isNotEmpty() }
        for (part in parts.dropLast(1)) {
            prefix += "/$part"
            val attrs = c.sftp.lstat(prefix)
            if (!attrs.has(FileAttributes.Flag.MODE) || attrs.type != FileMode.Type.DIRECTORY)
                unsupported("SFTP ancestor is not an observed ordinary directory")
        }
        return c.sftp.lstat(path)
    }
    private fun type(a: FileAttributes): EntryType? = if (!a.has(FileAttributes.Flag.MODE)) null else when (a.type) {
        FileMode.Type.DIRECTORY -> EntryType.DIRECTORY
        FileMode.Type.REGULAR -> EntryType.REGULAR_FILE
        FileMode.Type.SYMLINK -> EntryType.SYMBOLIC_LINK
        FileMode.Type.BLOCK_SPECIAL -> EntryType.BLOCK_DEVICE
        FileMode.Type.CHAR_SPECIAL -> EntryType.CHARACTER_DEVICE
        FileMode.Type.FIFO_SPECIAL -> EntryType.FIFO
        FileMode.Type.SOCKET_SPECIAL -> EntryType.SOCKET
        else -> EntryType.OTHER
    }
    private fun entry(loc: Location.Remote, a: FileAttributes, link: String? = null): DirectoryEntry {
        val size: Metadata<Long> = if (a.has(FileAttributes.Flag.SIZE) && a.size >= 0) Metadata.Reported(a.size) else unknown()
        val modified: Metadata<Instant> = if (a.has(FileAttributes.Flag.ACMODTIME)) Metadata.Reported(Instant.ofEpochSecond(a.mtime)) else unknown()
        val metadata = EntryMetadata(
            type = type(a)?.let { Metadata.Reported(it) } ?: unknown(),
            mode = if (a.has(FileAttributes.Flag.MODE)) Metadata.Reported(PosixMode(a.mode.permissionsMask)) else unknown(),
            owner = if (a.has(FileAttributes.Flag.UIDGID)) Metadata.Reported(Principal(a.uid.toLong() and 0xffffffffL, null)) else unknown(),
            group = if (a.has(FileAttributes.Flag.UIDGID)) Metadata.Reported(Principal(a.gid.toLong() and 0xffffffffL, null)) else unknown(),
            sizeBytes = size, modified = modified,
            accessed = if (a.has(FileAttributes.Flag.ACMODTIME)) Metadata.Reported(Instant.ofEpochSecond(a.atime)) else unknown(),
            symlinkTarget = link?.let { Metadata.Reported(it) } ?: unknown(),
        )
        val rawName = loc.path.value.trimEnd('/').substringAfterLast('/').ifEmpty { "/" }
        return DirectoryEntry(loc, rawName, metadata, ObjectEvidence(null, null, size, modified))
    }
    private fun inspectEntry(c: SftpConnection, loc: Location.Remote): DirectoryEntry {
        val a = inspectPath(c, loc)
        val target = if (type(a) == EntryType.SYMBOLIC_LINK) linkTarget(c, loc) else null
        return entry(loc, a, target)
    }
    private fun directory(c: SftpConnection, loc: Location.Remote) {
        if (type(inspectPath(c, loc)) != EntryType.DIRECTORY) unsupported("SFTP listing/creation requires an ordinary directory")
    }
    override suspend fun inspect(location: Location) = outcome(location) {
        val loc = remote(location)
        connected(loc) { c -> c.io { inspectEntry(c, loc) } }
    }
    override suspend fun parent(location: Location) = outcome(location) {
        val loc = remote(location)
        connected(loc) { c ->
            c.io { inspectPath(c, loc) }
            val path = loc.path.value.trimEnd('/')
            if (path.isEmpty()) ParentNavigation.Boundary(BoundaryKind.ENDPOINT_ROOT, "SFTP endpoint root")
            else ParentNavigation.Available(loc.copy(path = AbsolutePath(path.substringBeforeLast('/').ifEmpty { "/" })))
        }
    }
    override suspend fun capabilities(location: Location) = outcome(location) {
        val loc = remote(location)
        connected(loc) { c ->
            val attrs = c.io { inspectPath(c, loc) }
            val caps = Capability.entries.associateWith<Capability, CapabilitySupport> {
                CapabilitySupport.Unavailable("SFTP v3 supplies no durable object identity/revision for this operation")
            }.toMutableMap()
            if (type(attrs) == EntryType.DIRECTORY) {
                caps[Capability.LIST] = CapabilitySupport.Supported
                // Protocol supports these requests, but mode bits alone do not prove ACL access.
                for (cap in listOf(Capability.CREATE_FILE, Capability.CREATE_DIRECTORY))
                    caps[cap] = CapabilitySupport.RequiresAuthorization("Server must authorize exclusive child creation")
            }
            if (type(attrs) == EntryType.REGULAR_FILE) {
                caps[Capability.READ] = CapabilitySupport.RequiresAuthorization("Server must authorize opening this file")
                caps[Capability.SEEK_READ] = CapabilitySupport.RequiresAuthorization("Offset reads without expected identity only; server must authorize open")
            }
            if (attrs.has(FileAttributes.Flag.MODE)) caps[Capability.POSIX_MODE] = CapabilitySupport.Supported
            caps[Capability.WRITE] = CapabilitySupport.Unavailable("Only a newly exclusive-created live staging handle may be written once")
            LocationCapabilities(caps)
        }
    }

    /** One READDIR response at a time; callbacks suspend between batches with backpressure.
     * Uses SSHJ's request/response API rather than ls(), which collects the entire tree. */
    override suspend fun list(location: Location, emit: suspend (ListingEvent) -> Unit): Outcome<Unit> {
        val result = outcome(location) {
            val loc = remote(location)
            connected(loc) { c ->
                c.io { directory(c, loc) }
                val engine = c.sftp.sftpEngine
                fun request(req: Request): Response = engine.request(req).retrieve(engine.timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                val handle = c.io { request(engine.newRequest(PacketType.OPENDIR).putString(loc.path.value)).ensurePacketTypeIs(PacketType.HANDLE).readBytes() }
                try {
                    while (true) {
                        val entries = c.io {
                            val response = request(engine.newRequest(PacketType.READDIR).putString(handle))
                            if (response.type == PacketType.STATUS) {
                                response.ensureStatusIs(Response.StatusCode.EOF)
                                null
                            } else {
                                response.ensurePacketTypeIs(PacketType.NAME)
                                val count = response.readUInt32AsInt()
                                if (count !in 1..4096) reject(FailureCode.IO, "Invalid or oversized SFTP directory page")
                                val batch = ArrayList<DirectoryEntry>(count)
                                repeat(count) {
                                    val bytes = response.readBytes()
                                    val name = decodeUtf8(bytes)
                                    response.readBytes() // Protocol longname is display text, never an operation handle.
                                    val attrs = response.readFileAttributes()
                                    if (name != "." && name != "..") {
                                        component(name)
                                        val child = child(loc, name)
                                        val target = if (type(attrs) == EntryType.SYMBOLIC_LINK) linkTarget(c, child) else null
                                        batch.add(entry(child, attrs, target))
                                    }
                                }
                                batch
                            }
                        } ?: break
                        for (batch in entries.chunked(128)) {
                            currentCoroutineContext().ensureActive()
                            emit(ListingEvent.Entries(batch))
                        }
                    }
                    emit(ListingEvent.Totals(Metadata.Unknown(UnknownReason.UNSUPPORTED)))
                } finally {
                    // Connection close also releases OPENDIR on failure/cancellation.
                    if (currentCoroutineContext().isActive) c.io {
                        request(engine.newRequest(PacketType.CLOSE).putString(handle)).ensureStatusPacketIsOK()
                    }
                }
            }
        }
        if (result is Outcome.Failed) emit(ListingEvent.Incomplete(result.failure))
        return result
    }
    private fun validate(actual: ObjectEvidence, expected: ObjectEvidence) {
        // Different reported facts establish a change; matching facts do not establish identity.
        if ((expected.sizeBytes.valueOrNull() != null && actual.sizeBytes.valueOrNull() != expected.sizeBytes.valueOrNull()) ||
            (expected.modified.valueOrNull() != null && actual.modified.valueOrNull() != expected.modified.valueOrNull()))
            reject(FailureCode.CHANGED, "SFTP reported source facts changed")
        unsupported("SFTP v3 cannot positively validate object identity or revision")
    }
    override suspend fun openRead(location: Location, expected: ObjectEvidence?, offset: Long): Outcome<ContentReader> = outcome(location) {
        val loc = remote(location)
        if (offset < 0) reject(FailureCode.INVALID_INPUT, "Negative SFTP read offset")
        val c = connection(loc)
        try {
            c.io { c.connect() }
            val file = c.io {
                val observed = inspectEntry(c, loc)
                if (observed.metadata.type.valueOrNull() != EntryType.REGULAR_FILE) unsupported("SFTP byte reads require an ordinary file; links are not followed")
                expected?.let { validate(observed.evidence, it) }
                val opened = c.sftp.open(loc.path.value, setOf(OpenMode.READ))
                try {
                    if (type(opened.fetchAttributes()) != EntryType.REGULAR_FILE) unsupported("SFTP opened object is not an ordinary file")
                    opened
                } catch (e: Exception) { runCatching { opened.close() }; throw e }
            }
            object : ContentReader {
                private var position = offset
                @Volatile private var done = false
                override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    checkBounds(buffer, offset, length); check(!done) { "Reader closed" }
                    currentCoroutineContext().ensureActive()
                    if (length == 0) return 0
                    return c.io {
                        val count = file.read(position, buffer, offset, minOf(length, 32768))
                        if (count == 0) reject(FailureCode.IO, "SFTP read made no progress")
                        if (count > 0) position = Math.addExact(position, count.toLong())
                        count
                    }
                }
                @Synchronized override fun close() {
                    if (!done) { done = true; closeFile(c, file, false) }
                }
            }
        } catch (e: Exception) { c.close(); throw e }
    }
    private fun closeFile(c: SftpConnection, file: RemoteFile, mutation: Boolean) {
        try { file.close() } catch (e: Exception) { throw SftpIoException(safeFailure(e, mutation)) } finally { c.close() }
    }
    private fun exclusive(c: SftpConnection, loc: Location.Remote): RemoteFile = c.sftp.open(loc.path.value,
        setOf(OpenMode.READ, OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL), FileAttributes.Builder().withPermissions(0x180).build())

    override suspend fun create(parent: Location, rawName: String, kind: CreationKind) = outcome(parent, true) {
        val loc = remote(parent); val target = child(loc, rawName)
        connected(loc) { c -> c.io(true) {
            directory(c, loc)
            when (kind) {
                CreationKind.EMPTY_FILE -> {
                    val file = exclusive(c, target)
                    try { file.use { entry(target, it.fetchAttributes()) } }
                    catch (_: Exception) { reject(FailureCode.AMBIGUOUS_OUTCOME, "SFTP created file may exist; reconcile parent") }
                }
                CreationKind.DIRECTORY -> {
                    c.sftp.sftpEngine.makeDir(target.path.value, FileAttributes.Builder().withPermissions(0x1c0).build())
                    try { inspectEntry(c, target) }
                    catch (_: Exception) { reject(FailureCode.AMBIGUOUS_OUTCOME, "SFTP created directory may exist; reconcile parent") }
                }
            }
        } }
    }
    override suspend fun stage(parent: Location, operationId: String) = outcome(parent, true) {
        if (operationId.isBlank()) reject(FailureCode.INVALID_INPUT, "Operation ID required")
        val loc = remote(parent)
        val c = connection(loc)
        try {
            c.io { c.connect() }
            c.io(true) {
                directory(c, loc)
                val target = child(loc, ".filexplorer-${UUID.randomUUID()}.partial")
                val file = exclusive(c, target)
                try {
                    val staged = StagedObject(id, operationId, target, entry(target, file.fetchAttributes()).evidence)
                    // In-memory handle ownership, NEVER a fabricated persistent object/revision token.
                    synchronized(lock) {
                        if (closed || c.isClosed || c !in connections)
                            reject(FailureCode.AMBIGUOUS_OUTCOME, "SFTP stage connection closed; reconcile retained partial")
                        stages[target] = Stage(staged, c, file)
                    }
                    staged
                } catch (_: Exception) {
                    reject(FailureCode.AMBIGUOUS_OUTCOME, "SFTP created partial may exist; reconcile parent")
                }
            }
        } catch (e: Exception) { c.close(); throw e }
    }
    override suspend fun openWrite(stage: StagedObject, resume: ResumePoint?): Outcome<ContentWriter> = outcome(stage.location) {
        remote(stage.location)
        if (stage.backendId != id) reject(FailureCode.INVALID_INPUT, "Staging backend mismatch")
        if (resume != null) unsupported("SFTP staging cannot validate a durable resume; restart unfinished item into a new stage")
        val held = stages[stage.location]
        if (held == null || held.value !== stage || !stages.remove(stage.location, held))
            unsupported("Only the original live exclusive-created stage can be opened once")
        val c = held.connection
        object : ContentWriter {
            private var position = 0L
            @Volatile private var done = false
            override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
                checkBounds(buffer, offset, length); check(!done) { "Writer closed" }
                currentCoroutineContext().ensureActive()
                var written = 0
                while (written < length) {
                    val count = minOf(length - written, 32768)
                    c.io(true) { held.file.write(position, buffer, offset + written, count) }
                    position = Math.addExact(position, count.toLong()); written += count
                }
            }
            override suspend fun checkpoint(): ObjectEvidence {
                currentCoroutineContext().ensureActive()
                // Acknowledged WRITE is not a durable checkpoint or a revision guarantee.
                unsupported("No SFTP durable identity/revision checkpoint is implemented; retain the partial and restart this item")
            }
            @Synchronized override fun close() {
                if (!done) { done = true; closeFile(c, held.file, true) }
            }
        }
    }
    /** Release an unused staging handle. The remote partial is retained, never path-deleted.
     * A caller must reconcile it manually; this is NOT a successful cleanup operation. */
    suspend fun releaseStage(stage: StagedObject): Outcome<Unit> = outcome(stage.location) {
        val held = stages[stage.location]
        if (held == null || held.value !== stage || !stages.remove(stage.location, held))
            unsupported("Stage handle is unavailable or already consumed")
        try { held.connection.io { held.file.close() } } finally { held.connection.close() }
    }
    private suspend fun refuse(source: SourceObject): Outcome<MutationReceipt> = outcome(source.location) {
        val loc = remote(source.location)
        connected(loc) { c -> c.io { validate(inspectEntry(c, loc).evidence, source.expected) } }
        unsupported("SFTP mutation requires unavailable object/version evidence")
    }
    override suspend fun rename(source: SourceObject, parent: Location, rawName: String, destination: DestinationExpectation, guarantee: MutationGuarantee) = refuse(source)
    override suspend fun delete(source: SourceObject, guarantee: MutationGuarantee) = refuse(source)
    override suspend fun publish(stage: StagedObject, expected: ObjectEvidence, parent: Location, rawName: String, destination: DestinationExpectation, guarantee: MutationGuarantee) = refuse(SourceObject(stage.location, expected))
    override suspend fun setMode(source: SourceObject, mode: PosixMode) = noMutation(source.location)
    override suspend fun setOwner(source: SourceObject, uid: Int?, gid: Int?) = noMutation(source.location)
    override suspend fun setModified(source: SourceObject, time: Instant) = noMutation(source.location)
    private fun noMutation(location: Location): Outcome<DirectoryEntry> = Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "SFTP metadata mutation lacks required identity/revision evidence", location))
    override suspend fun createLink(parent: Location, rawName: String, target: LinkTarget, guarantee: MutationGuarantee): Outcome<DirectoryEntry> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "SFTP link creation needs an explicit server ordering policy and source evidence; existing links are read without traversal", parent))
    /** Only transport/handle release. Does not claim to remove remote staging pathnames. */
    override fun close() {
        val current = synchronized(lock) { closed = true; stages.clear(); connections.toList() }
        current.forEach { it.close() }
    }
}
