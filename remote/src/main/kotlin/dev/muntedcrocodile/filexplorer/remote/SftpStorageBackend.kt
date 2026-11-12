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
class SftpStorageBackend(profiles: List<SftpProfile>, private val observedLimits: ObservedRemoteLimits = ObservedRemoteLimits()) : StorageBackend, AutoCloseable, OwnedIoInspection {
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
    private enum class ConnectionPurpose { LEGACY, OWNED_IO }
    private val ownedTransport = SftpOwnedCustody()
    private val ownedIo = OwnedIoRegistry(id, maxWriters = observedLimits.maxLiveWriters)
    override fun inspectOwnedIo(limit: Int) = ownedIo.inspectOwnedIo(limit)
    private fun connection(loc: Location.Remote, purpose: ConnectionPurpose = ConnectionPurpose.LEGACY): SftpConnection = synchronized(lock) {
        if (closed) reject(FailureCode.DISCONNECTED, "SFTP backend closed")
        val released: (SftpConnection) -> Unit = { actual -> synchronized(lock) {
            connections.remove(actual)
            stages.entries.removeIf { it.value.connection === actual }
        } }
        val profile = profiles.getValue(loc.endpoint.id)
        (if (purpose == ConnectionPurpose.OWNED_IO) SftpConnection.owned(profile, released, ownedTransport)
            else SftpConnection(profile, released)).also { connections.add(it) }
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
    override fun observedPathInterpretations() = setOf(ObservedPathInterpretation.SFTP_PATH_RESOLUTION)
    override fun observedPathCapabilities() = setOf(ObservedPathVerb.READ, ObservedPathVerb.READ_OWNED, ObservedPathVerb.CREATE_FILE_OWNED, ObservedPathVerb.REPLACE_FILE_OWNED)
    private val observedKind = ObservedPathInterpretation.SFTP_PATH_RESOLUTION
    private fun observedLocation(location: Location, directory: Boolean = false) = remote(location).also { observedPath(it, observedLimits, directory) }
    private suspend fun pathEntry(raw: SftpObservedHandle, loc: Location.Remote): DirectoryEntry {
        var prefix = ""
        for (part in loc.path.value.trimEnd('/').split('/').filter { it.isNotEmpty() }.dropLast(1)) {
            prefix += "/$part"
            val a = raw.lstat(prefix)
            if (type(a) != EntryType.DIRECTORY) unsupported("Known SFTP ancestor link/non-directory refused")
        }
        return entry(loc, raw.lstat(loc.path.value))
    }
    private suspend fun regular(raw: SftpObservedHandle, loc: Location.Remote, source: ObservedPathSource?, afterRead: Boolean = false): DirectoryEntry {
        val e = entry(loc, raw.stat())
        if (e.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE)) unsupported("SFTP actual handle is not positively REGULAR")
        source?.let { observedCheck(e, it, afterRead) }
        return e
    }
    override suspend fun inspectObservedFile(source: ObservedPathSource, afterOwnRead: Boolean) = outcome(source.location) {
        observedKind(source, observedKind); val loc = observedLocation(source.location)
        val lease = SftpBackendLease(ownedIo, id, OwnedIoOperation.OTHER, source)
        var primary: Throwable? = null
        try {
            val c = connection(loc, ConnectionPurpose.OWNED_IO); lease.attach(c)
            c.io { c.connect() }; val raw = SftpObservedHandle(c, ObservedRemoteBudget(observedLimits))
            val e = pathEntry(raw, loc); observedCheck(e, source, afterOwnRead)
            if (e.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE)) unsupported("Known SFTP link/nonregular source refused")
            e
        } catch (failure: Throwable) { primary = failure; throw failure }
        finally { try { lease.close() } catch (close: Throwable) {
            if (primary == null) throw close else primary.addSuppressed(IllegalStateException("Owned SFTP metadata retirement unconfirmed"))
        } }
    }
    override suspend fun openReadObserved(source: ObservedPathSource, offset: Long) = outcome(source.location) {
        observedKind(source, observedKind); require(offset >= 0)
        val loc = observedLocation(source.location)
        val lease = SftpBackendLease(ownedIo, id, OwnedIoOperation.READ, source)
        try {
            val c = connection(loc, ConnectionPurpose.OWNED_IO); lease.attach(c)
            c.io { c.connect() }; val raw = SftpObservedHandle(c, ObservedRemoteBudget(observedLimits))
            val before = pathEntry(raw, loc); observedCheck(before, source)
            if (before.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE)) unsupported("Known SFTP link/nonregular source refused")
            raw.open(loc.path.value, 1); regular(raw, loc, source)
            object : ContentReader {
                var at = offset
                override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    checkBounds(buffer, offset, length); if (length == 0) return 0
                    return raw.read(at, buffer, offset, length).also { if (it > 0) at = Math.addExact(at, it.toLong()) }
                }
                override fun close() { runBlocking(Dispatchers.IO) { lease.close() } }
            }
        } catch (e: Throwable) {
            try { lease.close() } catch (_: Throwable) { e.addSuppressed(IllegalStateException("Owned SFTP read retirement unconfirmed")) }
            throw e
        }
    }
    override suspend fun openReadOwnedObserved(request: ObservedReadRequest, retain: (OwnedObservedRead) -> Unit): Outcome<Unit> {
        val frozen = try { request.owned() } catch (_: Exception) { return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Invalid owned SFTP read request")) }
        if (frozen.maxObservedBytes == 0L || frozen.offsetBytes != 0L || frozen.source.interpretation != observedKind || !accepts(frozen.source.location))
            return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Exact owned SFTP read context unavailable"))
        val loc = try { observedLocation(frozen.source.location) } catch (e: Exception) { return Outcome.Failed(safeFailure(e, false)) }
        val slot = when (val r = ownedIo.reserve(OwnedIoOperation.READ)) { is Outcome.Success -> r.value; is Outcome.Failed -> return r }
        val holder = object : OwnedObservedReadOwner(frozen, id, ownedIo, slot) {
            var c: SftpConnection? = null
            var allocating = false
            var raw: SftpObservedHandle? = null
            var position = 0L
            override fun classifyFailure(error: Exception): Failure = if (error is SftpIoException) error.failure else super.classifyFailure(error)
            override suspend fun acquire(): DirectoryEntry {
                allocating = true
                c = connection(loc, ConnectionPurpose.OWNED_IO)
                val actual = c!!; actual.io { actual.connect() }
                val handle = SftpObservedHandle(actual, ObservedRemoteBudget(observedLimits)); raw = handle
                val current = pathEntry(handle, loc); observedCheck(current, frozen.source)
                if (current.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE)) unsupported("Known SFTP link/nonregular source refused")
                handle.open(loc.path.value, 1)
                return regular(handle, loc, frozen.source)
            }
            override suspend fun readActual(buffer: ByteArray, length: Int): Int = raw!!.read(position, buffer, 0, length).also { if (it > 0) position += it }
            override suspend fun inspectAfter(): DirectoryEntry {
                val afterRead = snapshot().readCalls > 0
                val handle = raw!!
                observedCheck(pathEntry(handle, loc), frozen.source, afterRead)
                return regular(handle, loc, frozen.source, afterRead)
            }
            override fun abortActual() { c?.close() }
            override suspend fun closeActualAndJoin() {
                val actual = c
                if (actual != null) retireSftp(actual)
                else if (allocating) reject(FailureCode.AMBIGUOUS_OUTCOME, "Owned SFTP construction remains retained in transport custody")
            }
        }
        return holder.open(retain)
    }
    private fun observedChecks(ownRead: Boolean) = listOf(ObservedPathCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_EFFECT,
        ObservedPathCheck.EXACT_PARENT_OBSERVATION, ObservedPathCheck.COMPLETE_BOUNDED_NAME_SCAN,
        ObservedPathCheck.SFTP_PATH_RESOLUTION_ACCEPTED, ObservedPathCheck.SFTP_REQUEST_PATH_ATTRIBUTION,
        ObservedPathCheck.SFTP_OPEN_HANDLE_REGULAR_FILE_CHECKED, ObservedPathCheck.DIRECT_NON_ATOMIC_WRITE) +
        if (ownRead) listOf(ObservedPathCheck.READ_ACCESS_TIME_MAY_CHANGE) else emptyList()
    override suspend fun openCreateObserved(request: ObservedPathCreateRequest, retain: suspend (ObservedPathOutput) -> Unit) =
        sftpObservedWriter(request, null, retain)
    override suspend fun openReplaceOwnedObserved(request: ObservedPathReplaceRequest, retain: suspend (ObservedPathOutput) -> Unit): Outcome<ObservedPathStreamWriter> =
        sftpObservedWriter(ObservedPathCreateRequest(request.parent, request.source.expected.rawName, request.operationId,
            request.source.interpretation, request.maxDirectoryEntries, request.maxPayloadBytes, request.afterOwnDirectoryRead), request.source, retain)
    private suspend fun sftpObservedWriter(request: ObservedPathCreateRequest, replacing: ObservedPathSource?, retain: suspend (ObservedPathOutput) -> Unit): Outcome<ObservedPathStreamWriter> = outcome(request.parent.location) {
        if (request.interpretation != observedKind) unsupported("Explicit SFTP path resolution choice required")
        val p = observedLocation(request.parent.location, true); val loc = child(p, request.rawName); observedLocation(loc)
        replacing?.let { observedKind(it, observedKind); if (it.location != loc) reject(FailureCode.INVALID_INPUT, "Replacement address mismatch"); observedParent(loc, p) }
        val lease = SftpBackendLease(ownedIo, id, OwnedIoOperation.WRITER_PREFLIGHT, replacing, request.parent, loc, request.operationId)
        try {
            val actual = connection(loc, ConnectionPurpose.OWNED_IO); lease.attach(actual)
            actual.io { actual.connect() }; val raw = SftpObservedHandle(actual, ObservedRemoteBudget(observedLimits))
            val parentSource = ObservedPathSource(p, request.parent.expected)
            suspend fun checkParent(afterRead: Boolean) {
                val e = pathEntry(raw, p); observedCheck(e, parentSource, afterRead)
                if (e.metadata.type != Metadata.Reported(EntryType.DIRECTORY)) unsupported("SFTP parent not an ordinary directory")
            }
            checkParent(request.afterOwnDirectoryRead)
            val names = raw.names(p.path.value, request.maxDirectoryEntries)
            checkParent(true)
            if (replacing == null && loc.path.value.substringAfterLast('/') in names) reject(FailureCode.CONFLICT, "SFTP destination exists")
            if (replacing != null) {
                val e = pathEntry(raw, loc); observedCheck(e, replacing)
                if (e.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE)) unsupported("SFTP replacement is not regular")
                raw.open(loc.path.value, 3) // READ|WRITE; deliberately no TRUNC/CREAT.
                regular(raw, loc, replacing)
            }
            object : RemoteObservedWriter() {
                var started = false; var count = 0L
                val cap = minOf(request.maxPayloadBytes, observedLimits.maxPayloadBytes)
                override fun abortTransport() { actual.close() }
                suspend fun start() {
                    if (started) return
                    checkParent(true)
                    if (replacing == null) {
                        raw.open(loc.path.value, 1 or 2 or 8 or 32) // READ|WRITE|CREAT|EXCL
                        effectAcknowledged = true
                        // Actual HANDLE known: retain requested spelling BEFORE FSTAT/query/suspension.
                        withContext(NonCancellable) { retain(ObservedPathOutput(id, request.operationId, loc, interpretation = observedKind)) }
                        regular(raw, loc, null)
                    } else {
                        observedCheck(pathEntry(raw, loc), replacing)
                        regular(raw, loc, replacing)
                        // Existing target is known before a potentially ambiguous truncate.
                        withContext(NonCancellable) { retain(ObservedPathOutput(id, request.operationId, loc, replacing.expected, observedKind)) }
                        effectAcknowledged = true
                        raw.truncate()
                    }
                    started = true
                }
                override suspend fun writeOwned(buffer: ByteArray, offset: Int, length: Int) {
                    if (length.toLong() > cap - count) unsupported("Original SFTP upload cap exhausted")
                    start(); raw.write(count, buffer, offset, length); count += length
                }
                override suspend fun finishOwned(): ObservedPathMutationReceipt {
                    start()
                    val final = regular(raw, loc, null)
                    raw.close()
                    val current = pathEntry(raw, loc)
                    observedCheck(current, ObservedPathSource(loc, PathObservation.from(final), observedKind), true)
                    val parent = pathEntry(raw, p)
                    return ObservedPathMutationReceipt(ObservedPathResult(ObservedPathSource(loc, PathObservation.from(current), observedKind),
                        ObservedPathDirectory(p, PathObservation.from(parent)), observedChecks(true) + if (replacing == null) listOf(ObservedPathCheck.OWNED_EXCLUSIVE_FILE_CREATE) else emptyList()))
                }
                override suspend fun closeOwned() {
                    lease.close()
                }
            }
        } catch (e: Throwable) {
            // Keep primary cancellation/failure; actual preflight remains inspectable if close fails.
            try { lease.close() } catch (_: Throwable) { e.addSuppressed(IllegalStateException("Owned SFTP preflight retirement unconfirmed")) }
            throw e
        }
    }
    override fun close() {
        val current = synchronized(lock) { closed = true; stages.clear(); connections.toList() }
        current.forEach { it.close() }
    }
}
