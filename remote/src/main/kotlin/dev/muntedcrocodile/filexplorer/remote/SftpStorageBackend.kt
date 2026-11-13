package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.schmizz.sshj.sftp.*
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** SFTP-only storage adapter. No shell/PTY, trust discovery or durable identity inference. */
class SftpStorageBackend private constructor(profiles: List<SftpProfile>, private val observedLimits: ObservedRemoteLimits,
    private val mode: Mode, private val scalarTests: ScalarTestHooks?, private val witnessFactory: SftpWitnessFactory? = null) : StorageBackend, AutoCloseable, OwnedIoInspection, CanonicalRemoteIoInspection {
    constructor(profiles: List<SftpProfile>, observedLimits: ObservedRemoteLimits = ObservedRemoteLimits()) :
        this(profiles, observedLimits, Mode.LEGACY, null)
    private enum class Mode { LEGACY, OWNED_SCALAR_ONLY, OWNED_CANONICAL }
    companion object {
        /** Explicit owned graph; original constructors keep their exact legacy behavior. */
        fun configuredCanonical(profiles: List<SftpProfile>, witnessFactory: SftpWitnessFactory? = null,
            observedLimits: ObservedRemoteLimits = ObservedRemoteLimits()): SftpStorageBackend =
            SftpStorageBackend(profiles, observedLimits, Mode.OWNED_CANONICAL, null, witnessFactory)

        /** Internal opt-in only. No app factory selects it; content/effect ports refuse. */
        internal fun ownedScalarOnly(profiles: List<SftpProfile>, observedLimits: ObservedRemoteLimits = ObservedRemoteLimits()) =
            SftpStorageBackend(profiles, observedLimits, Mode.OWNED_SCALAR_ONLY, null)
        internal fun canonicalForTests(profiles: List<SftpProfile>, hooks: ScalarTestHooks) =
            SftpStorageBackend(profiles, ObservedRemoteLimits(), Mode.OWNED_CANONICAL, hooks)
        internal fun scalarForTests(profiles: List<SftpProfile>, hooks: ScalarTestHooks) =
            SftpStorageBackend(profiles, ObservedRemoteLimits(), Mode.OWNED_SCALAR_ONLY, hooks)
    }
    /** No-op/null in production. Scripted attributes prove no authentication/protocol IO. */
    internal class ScalarTestHooks(val transport: SftpOwnedCustody? = null,
        val captured: (SftpConnection, SftpClientOpening) -> Unit = { _, _ -> },
        val beforeConnect: suspend (SftpConnection) -> Unit = {},
        val scriptedAttributes: ((Location.Remote) -> FileAttributes)? = null,
        val readPublication:CanonicalReadIndex.Hooks=CanonicalReadIndex.Hooks())
    private fun canonicalStreamFailure(error:Throwable):Throwable=if(error is CanonicalIoException)SftpIoException(error.failure)else error
    private val canonical get() = mode == Mode.OWNED_CANONICAL
    private val scalarOnly get() = mode == Mode.OWNED_SCALAR_ONLY
    private fun refuseScalarData() { if(scalarOnly) unsupported("Owned scalar-only SFTP does not implement content, listings or effects") }

    override val id = "sftp-v3-v1"
    private val profiles = profiles.associateBy { it.endpoint.id }
    private val lock = Any()
    private var closed = false
    private val connections = mutableSetOf<SftpConnection>()
    private data class Stage(val value: StagedObject, val connection: SftpConnection, val file: RemoteFile)
    private val stages = ConcurrentHashMap<Location, Stage>()
    /** Resource-lifetime diagnostic, contains no paths/credentials or fabricated identities. */
    internal val pendingStageHandleCount: Int get() = synchronized(lock) { stages.size }
    init { require(this.profiles.size == profiles.size) { "Duplicate endpoint ID" }; witnessFactory?.bindBackend(this) }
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
    private enum class ConnectionPurpose { LEGACY, OWNED_IO, CANONICAL_SCALAR_OWNED, CANONICAL_OWNED }
    private val ownedTransport = scalarTests?.transport ?: SftpOwnedCustody()
    private val ownedIo = OwnedIoRegistry(id, maxWriters = observedLimits.maxLiveWriters)
    private val canonicalIo = CanonicalIoOwners(id, ownedIo)
    private val canonicalReads=CanonicalReadIndex(id,scalarTests?.readPublication?:CanonicalReadIndex.Hooks())
    private val canonicalWriters=java.util.IdentityHashMap<ObservedPathStreamWriter,Unit>()
    private val canonicalClosing=Mutex()
    private var canonicalCloseFailure:Failure?=null
    private fun retainCanonicalCloseFailure(failure:Failure){synchronized(lock){if(canonicalCloseFailure==null)canonicalCloseFailure=failure}}
    private fun signalCanonical(action:()->Unit){try{action()}catch(_:Throwable){retainCanonicalCloseFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual canonical stop signal remains unconfirmed"))}}

    private val canonicalLeases=java.util.IdentityHashMap<SftpBackendLease,Unit>()
    private fun newObservedLease(kind:OwnedIoOperation,source:ObservedPathSource?=null,parent:ObservedPathDirectory?=null,
        attribution:Location?=source?.location,operationId:String?=null):SftpBackendLease {
        if(!canonical)return SftpBackendLease(ownedIo,id,kind,source,parent,attribution,operationId)
        return synchronized(lock){
            if(closed)reject(FailureCode.DISCONNECTED,"SFTP backend closed")
            SftpBackendLease(ownedIo,id,kind,source,parent,attribution,operationId,true).also{canonicalLeases[it]=Unit}
        }
    }
    private suspend fun closeLease(actual:SftpBackendLease){
        actual.close();if(canonical)synchronized(lock){canonicalLeases.remove(actual)}
    }

    private val scalarOpenings = SftpClientOpenings()
    private val scalarCalls = java.util.IdentityHashMap<CanonicalIoOwner, Unit>()
    override fun inspectOwnedIo(limit: Int) = if(canonical)canonicalReads.inspect(ownedIo,limit)else ownedIo.inspectOwnedIo(limit)
    override fun inspectCanonicalIo(limit: Int) = canonicalIo.inspectCanonicalIo(limit)
    private fun connection(loc: Location.Remote, purpose: ConnectionPurpose = ConnectionPurpose.LEGACY,
        opening: SftpClientOpening? = null, capture: ((SftpConnection) -> Unit)? = null): SftpConnection {
        if(purpose == ConnectionPurpose.CANONICAL_SCALAR_OWNED || purpose == ConnectionPurpose.CANONICAL_OWNED) {
            // Check admission under the monitor, construct OUTSIDE it. The canonical
            // operation was already retained and close will signal its original opening.
            val profile = synchronized(lock) {
                if(closed) reject(FailureCode.DISCONNECTED, "SFTP backend closed")
                check((scalarOnly || canonical) && opening != null && capture != null)
                profiles.getValue(loc.endpoint.id)
            }
            val actualOpening = checkNotNull(opening); val actualCapture = checkNotNull(capture)
            val released: (SftpConnection) -> Unit = { actual -> synchronized(lock) { connections.remove(actual) }; Unit }
            val captureSame: (SftpConnection) -> Unit = { actual ->
                synchronized(lock) { connections.add(actual) }
                actualCapture(actual) // SAME c, inside first init, before getter/consumer/library work.
            }
            // Never fall back after an actual selected issuer refuses or fails.
            return if (witnessFactory != null)
                witnessFactory.open(profile, released, ownedTransport, actualOpening, captureSame)
            else SftpConnection.owned(profile, released, ownedTransport, actualOpening, captureSame, SftpOpeningHook.NONE)
        }
        if(canonical) unsupported("Canonical SFTP requires a pre-reserved actual opening; legacy allocation refused")
        return synchronized(lock) {
        if (closed) reject(FailureCode.DISCONNECTED, "SFTP backend closed")
        val released: (SftpConnection) -> Unit = { actual -> synchronized(lock) {
            connections.remove(actual)
            stages.entries.removeIf { it.value.connection === actual }
        } }
        val profile = profiles.getValue(loc.endpoint.id)
        (if (purpose == ConnectionPurpose.OWNED_IO) SftpConnection.owned(profile, released, ownedTransport)
            else SftpConnection(profile, released)).also { connections.add(it) }
    }
    }
    private suspend fun retireScalarOpening(actual: SftpClientOpening) {
        val facts = actual.awaitRetirement()
        if(facts.phase != SftpClientOpening.Phase.RETIRED)
            reject(FailureCode.AMBIGUOUS_OUTCOME, "Actual SFTP scalar opening retirement remains unconfirmed")
        // The actual opening, not caller facts, established its untouched no-allocation
        // stage OR the SAME fully returned client's typed retirement.
        facts.local?.let { local ->
            if(!local.retired || local.rawClose != OwnedSshSocket.RawClose.CONFIRMED || local.admittedCalls != 0 ||
                local.nativeOutputCalls != 0 || local.heldResults != 0 || !local.cleanupComplete)
                reject(FailureCode.AMBIGUOUS_OUTCOME, "Actual SFTP scalar local retirement remains unconfirmed")
        }
        scalarOpenings.retire(actual)
    }
    private suspend fun scalarEntry(loc: Location.Remote, kind: CanonicalIoKind): DirectoryEntry {
        synchronized(lock){if(closed)reject(FailureCode.DISCONNECTED,"SFTP backend closed")}
        val owner=when(val reserved=canonicalIo.reserve(CanonicalIoRequest(kind,loc),
            retainActualOwner=::retainCanonicalOwner,releaseUntouchedOwner=::releaseUntouchedCanonicalOwner)){
            is Outcome.Failed->throw SftpIoException(reserved.failure)
            is Outcome.Success->reserved.value
        }
        try {
            var primary: Throwable? = null
            try {
                return owner.call {
                    val opening = acquire({ scalarOpenings.reserve() }, ::retireScalarOpening, SftpClientOpening::requestClose)
                    var captured: SftpConnection? = null
                    val c = connection(loc, ConnectionPurpose.CANONICAL_SCALAR_OWNED, opening) { actual ->
                        captured = actual
                        scalarTests?.captured?.invoke(actual, opening)
                    }
                    check(c === captured) { "Scalar constructor returned a different actual client" }
                    scalarTests?.beforeConnect?.invoke(c)
                    val scripted = scalarTests?.scriptedAttributes
                    if(scripted != null) c.io { entry(loc, scripted(loc)) }
                    else {
                        c.io { c.connect() }
                        c.io { if(kind == CanonicalIoKind.PARENT) entry(loc, inspectPath(c, loc)) else inspectEntry(c, loc) }
                    }
                }
            } catch(error: Throwable) { primary = error; throw error }
            finally {
                // Original caller context, OUTSIDE the actual producer task. The manager
                // itself refuses producer/child self-join before entering NonCancellable.
                when(val retired = canonicalIo.retire(owner)) {
                    is Outcome.Success -> synchronized(lock) { scalarCalls.remove(owner) }
                    is Outcome.Failed -> {
                        if(primary == null) throw SftpIoException(retired.failure)
                        primary.addSuppressed(IllegalStateException("Actual SFTP scalar owner retained; retirement unconfirmed"))
                    }
                }
            }
        } catch(error: CanonicalIoException) { throw SftpIoException(error.failure) }
    }
    /** One actual canonical operation owns the producer and the complete SSHJ graph.
     * Remote handle references are subordinate to that SAME client's typed retirement;
     * local retirement never claims a server CLOSE acknowledgement or file durability. */
    private inner class CanonicalSession(val owner: CanonicalIoOwner, val opening: SftpClientOpening) {
        lateinit var c: SftpConnection
        var onClientCaptured: (SftpConnection) -> Unit = {}
        val budget = ObservedRemoteBudget(observedLimits)
        private val handles = ArrayList<Any>()
        fun hold(actual: Any) { synchronized(handles) { check(handles.size < 128); handles += actual } }
        fun signal() = opening.requestClose()
        suspend fun retire() {
            if (witnessFactory != null) when(val result = witnessFactory.retireOpening(this@SftpStorageBackend, opening)) {
                is Outcome.Failed -> throw SftpIoException(result.failure)
                is Outcome.Success -> Unit
            } else retireScalarOpening(opening)
            synchronized(handles) { handles.clear() } // ONLY after actual joint local retirement.
        }
        suspend fun <T> call(allowance: Int = 1, mutation: Boolean = false, block: () -> T): T = owner.call {
            repeat(allowance) { budget.metadata() } // reserve conservative RPC allowance BEFORE IO
            c.io(mutation, block)
        }
        suspend fun entry(loc: Location.Remote): DirectoryEntry = call(pathAllowance(loc)) {
            scalarTests?.scriptedAttributes?.let { entry(loc, it(loc)) } ?: inspectEntry(c, loc)
        }
        suspend fun directory(loc: Location.Remote) = call(pathAllowance(loc)) { directory(c, loc) }
    }
    private fun pathAllowance(loc: Location.Remote): Int {
        val count = loc.path.value.split('/').count { it.isNotEmpty() }
        if (count > observedLimits.maxComponents) unsupported("Canonical SFTP path component allowance exceeded")
        return count + 2 // ancestor/final lstat plus possible readlink; not an exact RPC counter.
    }
    /** Root binds the actual private journal member before any selected client IO.
     * Original constructors remain unbound; facts/public type alone grant no use. */
    fun bindJobEffects(member:JobEffectBackendMember):Outcome<Unit>{
        if(!canonical)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Only canonical SFTP supports original job effect custody"))
        synchronized(lock){if(closed)return Outcome.Failed(Failure(FailureCode.DISCONNECTED,"SFTP backend closed"))}
        return canonicalIo.bindJobEffects(this,member)
    }
    private fun retainCanonicalOwner(actual:CanonicalIoOwner){
        val stop=synchronized(lock){scalarCalls[actual]=Unit;closed}
        if(stop)actual.signalClose() // Late admission remains indexed; signal outside backend monitor.
    }
    private fun releaseUntouchedCanonicalOwner(actual:CanonicalIoOwner){synchronized(lock){scalarCalls.remove(actual)}}
    private fun reserveCanonical(loc: Location.Remote, request: CanonicalIoRequest,originalUse:CanonicalJobUse?): CanonicalIoOwner {
        synchronized(lock){
            if (closed) reject(FailureCode.DISCONNECTED, "SFTP backend closed")
            remote(loc); pathAllowance(loc)
        }
        return when(val reserved = canonicalIo.reserve(request,originalUse,::retainCanonicalOwner,::releaseUntouchedCanonicalOwner)) {
            is Outcome.Failed -> throw SftpIoException(reserved.failure)
            is Outcome.Success -> reserved.value
        }
    }
    private suspend fun canonicalSession(loc: Location.Remote, request: CanonicalIoRequest,
        retain: (CanonicalSession) -> Unit = {}): CanonicalSession =
        try{canonicalSessionCaptured(loc,request,canonicalIo.captureJobUse(this),retain)}
        catch(error:CanonicalIoException){throw SftpIoException(error.failure)}
    private suspend fun canonicalSessionCaptured(loc:Location.Remote,request:CanonicalIoRequest,originalUse:CanonicalJobUse?,
        retain:(CanonicalSession)->Unit={}):CanonicalSession{
        val owner = reserveCanonical(loc, request,originalUse)
        try {
            return owner.call {
                val actual = acquire({
                    CanonicalSession(owner, witnessFactory?.reserveOpening(this@SftpStorageBackend) ?: scalarOpenings.reserve())
                }, { it.retire() }, { it.signal() })
                retain(actual) // actual owner/opening retained BEFORE constructor/metadata/network
                val c = connection(loc, ConnectionPurpose.CANONICAL_OWNED, actual.opening) {
                    actual.c = it; actual.onClientCaptured(it); scalarTests?.captured?.invoke(it, actual.opening)
                }
                check(actual.c === c)
                scalarTests?.beforeConnect?.invoke(c)
                if(scalarTests?.scriptedAttributes == null) c.io { c.connect() }
                actual
            }
        } catch (primary: Throwable) {
            finishCanonical(owner, primary)
            throw primary
        }
    }
    private suspend fun finishCanonical(owner: CanonicalIoOwner, primary: Throwable? = null) {
        when(val result = canonicalIo.retire(owner)) {
            is Outcome.Success -> synchronized(lock) { scalarCalls.remove(owner) }
            is Outcome.Failed -> if(primary == null) throw SftpIoException(result.failure)
                else primary.addSuppressed(ContentCloseException(result.failure))
        }
    }
    private suspend fun <T> canonicalUse(loc: Location.Remote, request: CanonicalIoRequest,
        block: suspend (CanonicalSession) -> T): T {
        val actual = canonicalSession(loc, request); var primary: Throwable? = null
        try { return block(actual) } catch (error: Throwable) { primary = error; throw error }
        finally { finishCanonical(actual.owner, primary) }
    }
    private suspend fun canonicalCapabilities(loc: Location.Remote): LocationCapabilities =
        canonicalUse(loc, CanonicalIoRequest(CanonicalIoKind.CAPABILITIES, loc)) { session ->
            val observed = session.entry(loc)
            val caps = Capability.entries.associateWith<Capability, CapabilitySupport> {
                CapabilitySupport.Unavailable("SFTP v3 has no stable file identity/revision for this operation")
            }.toMutableMap()
            if (observed.metadata.type.valueOrNull() == EntryType.DIRECTORY) {
                caps[Capability.LIST] = CapabilitySupport.Supported
                for (cap in listOf(Capability.CREATE_FILE, Capability.CREATE_DIRECTORY))
                    caps[cap] = CapabilitySupport.RequiresAuthorization("Server authorizes child creation; no bound conditional mutation inferred")
            }
            if (observed.metadata.type.valueOrNull() == EntryType.REGULAR_FILE) {
                caps[Capability.READ] = CapabilitySupport.RequiresAuthorization("Server authorizes actual file open; expected strong evidence still refuses")
                caps[Capability.SEEK_READ] = CapabilitySupport.RequiresAuthorization("Unversioned offset reads only; no resume identity inferred")
            }
            caps[Capability.WRITE] = CapabilitySupport.Unavailable("Only original live exclusive staging handle; no durable checkpoint")
            LocationCapabilities(caps)
        }
    private suspend fun canonicalList(loc: Location.Remote, emit: suspend (ListingEvent) -> Unit) =
        canonicalUse(loc, CanonicalIoRequest(CanonicalIoKind.LIST, loc)) { session ->
            session.directory(loc)
            val engine = session.c.sftp.sftpEngine
            fun request(req: Request): Response = engine.request(req).retrieve(engine.timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            val handle = session.call {
                request(engine.newRequest(PacketType.OPENDIR).putString(loc.path.value))
                    .ensurePacketTypeIs(PacketType.HANDLE).readBytes().also { session.hold(it) }
            }
            while (true) {
                val entries = session.call {
                    val response = request(engine.newRequest(PacketType.READDIR).putString(handle))
                    if (response.type == PacketType.STATUS) { response.ensureStatusIs(Response.StatusCode.EOF); null }
                    else {
                        response.ensurePacketTypeIs(PacketType.NAME)
                        val count = response.readUInt32AsInt()
                        if (count !in 1..4096) reject(FailureCode.IO, "Invalid or oversized SFTP directory page")
                        val batch = ArrayList<DirectoryEntry>(count)
                        repeat(count) {
                            val name = decodeUtf8(response.readBytes()); response.readBytes()
                            val attrs = response.readFileAttributes()
                            if (name != "." && name != "..") {
                                component(name); val child = child(loc, name)
                                val target = if (type(attrs) == EntryType.SYMBOLIC_LINK) {
                                    session.budget.metadata(); linkTarget(session.c, child)
                                } else null
                                batch += entry(child, attrs, target)
                            }
                        }
                        batch
                    }
                } ?: break
                for (batch in entries.chunked(128)) { currentCoroutineContext().ensureActive(); emit(ListingEvent.Entries(batch)) }
            }
            session.call { request(engine.newRequest(PacketType.CLOSE).putString(handle)).ensureStatusPacketIsOK() }
            emit(ListingEvent.Totals(Metadata.Unknown(UnknownReason.UNSUPPORTED)))
        }
    private suspend fun canonicalRead(loc: Location.Remote, expected: ObjectEvidence?, offset: Long): ContentReader {
        if (offset < 0) reject(FailureCode.INVALID_INPUT, "Negative SFTP read offset")
        // This generic signature carries no explicit raced-path interpretation. Neither
        // null evidence nor a namespace witness supplies ADR0009 file-read consent.
        if(expected==null)unsupported("Canonical generic SFTP read requires original evidence; choose explicit observed source interpretation")
        val session = canonicalSession(loc, CanonicalIoRequest(CanonicalIoKind.READ, loc, expected, offset))
        try {
            val observed = session.entry(loc)
            if (observed.metadata.type.valueOrNull() != EntryType.REGULAR_FILE) unsupported("SFTP byte reads require an observed ordinary file")
            expected?.let { validate(observed.evidence, it) } // Matching weak facts never become strong identity.
            val file = session.call(2) {
                val actual = session.c.sftp.open(loc.path.value, setOf(OpenMode.READ)).also { session.hold(it) }
                if (type(actual.fetchAttributes()) != EntryType.REGULAR_FILE) unsupported("SFTP opened object is not ordinary")
                actual
            }
            var position = offset
            return CanonicalReader(canonicalIo, session.owner, observedLimits,
                { synchronized(lock) { scalarCalls.remove(session.owner) } }, classify=::canonicalStreamFailure) { buffer, length ->
                session.c.io {
                    val count = file.read(position, buffer, 0, length)
                    if (count > 0) position = Math.addExact(position, count.toLong())
                    count
                }
            }
        } catch (primary: Throwable) { finishCanonical(session.owner, primary); throw primary }
    }
    private suspend fun canonicalCreate(loc: Location.Remote, name: String, kind: CreationKind): DirectoryEntry {
        val target = child(loc, name)
        return canonicalUse(loc, CanonicalIoRequest(CanonicalIoKind.CREATE, loc, rawName=name, creationKind=kind)) { session ->
            session.directory(loc)
            session.owner.call {
                session.budget.metadata()
                session.c.io(true) {
                    if (kind == CreationKind.EMPTY_FILE) {
                        val file = exclusive(session.c, target).also { session.hold(it) }
                        returnedAddress(target) // actual EXCL acknowledgement before FSTAT/await
                        entry(target, file.fetchAttributes())
                    } else {
                        session.c.sftp.sftpEngine.makeDir(target.path.value, FileAttributes.Builder().withPermissions(0x1c0).build())
                        returnedAddress(target)
                        inspectEntry(session.c, target)
                    }
                }
            }
        }
    }
    private data class CanonicalStage(val value: StagedObject, val session: CanonicalSession, val file: RemoteFile, var consumed: Boolean = false)
    private val canonicalStages = java.util.IdentityHashMap<StagedObject, CanonicalStage>()
    private suspend fun canonicalStage(loc: Location.Remote, operationId: String): StagedObject {
        if (operationId.isBlank()) reject(FailureCode.INVALID_INPUT, "Operation ID required")
        val session = canonicalSession(loc, CanonicalIoRequest(CanonicalIoKind.STAGE, loc, operationId=operationId))
        try {
            session.directory(loc); val target = child(loc, ".filexplorer-${UUID.randomUUID()}.partial")
            return session.owner.call {
                session.budget.metadata()
                session.c.io(true) {
                    val file = exclusive(session.c, target).also { session.hold(it) }
                    returnedAddress(target) // actual output custody BEFORE metadata/query/suspension
                    val stage = StagedObject(id, operationId, target, entry(target, file.fetchAttributes()).evidence)
                    synchronized(lock) {
                        if (closed) reject(FailureCode.AMBIGUOUS_OUTCOME, "SFTP stage retained during shutdown")
                        canonicalStages[stage] = CanonicalStage(stage, session, file)
                    }
                    stage
                }
            }
        } catch(primary: Throwable) { finishCanonical(session.owner, primary); throw primary }
    }
    private fun canonicalWrite(stage: StagedObject, resume: ResumePoint?): ContentWriter {
        if (resume != null) unsupported("SFTP has no durable stage identity/revision resume")
        val held = synchronized(lock) {
            if (closed) reject(FailureCode.DISCONNECTED, "SFTP backend closed")
            val original = canonicalStages[stage]
            if (original == null || original.value !== stage || original.consumed) unsupported("Only SAME original live stage may be written once")
            original.consumed = true; original
        }
        var position = 0L
        return CanonicalWriter(canonicalIo, held.session.owner, observedLimits.maxPayloadBytes,
            { synchronized(lock) { canonicalStages.remove(stage); scalarCalls.remove(held.session.owner) } }, { bytes ->
                held.session.budget.request()
                held.session.c.io(true) { held.file.write(position, bytes, 0, bytes.size) }
                position = Math.addExact(position, bytes.size.toLong())
            }, { unsupported("SFTP has no durable identity/revision checkpoint; retain partial") }, ::canonicalStreamFailure)
    }
    private val canonicalAnchors = java.util.IdentityHashMap<SftpCanonicalAnchor, CanonicalSession>()
    /** Retained startup anchor, never a metadata root probe or a public-facts witness. */
    suspend fun openCanonicalAnchor(location: Location.Remote): Outcome<SftpCanonicalAnchor> = outcome(location) {
        if(!canonical || witnessFactory == null) unsupported("Canonical anchor requires selected actual namespace factory")
        val loc = remote(location)
        val session = canonicalSession(loc, CanonicalIoRequest(CanonicalIoKind.INSPECT, loc))
        try {
            val token = SftpCanonicalAnchor.issue()
            synchronized(lock) {
                if(closed) reject(FailureCode.DISCONNECTED, "SFTP backend closed before anchor delivery")
                canonicalAnchors[token] = session
            }
            token
        } catch(primary: Throwable) { finishCanonical(session.owner, primary); throw primary }
    }
    internal fun anchorClient(actual: SftpCanonicalAnchor): SftpConnection = synchronized(lock) {
        canonicalAnchors[actual]?.c ?: reject(FailureCode.INVALID_INPUT, "Foreign or retired actual SFTP anchor")
    }
    suspend fun retireCanonicalAnchor(actual: SftpCanonicalAnchor): Outcome<Unit> = outcome(null) {
        val session = synchronized(lock) { canonicalAnchors[actual] }
            ?: reject(FailureCode.INVALID_INPUT, "Foreign or retired actual SFTP anchor")
        finishCanonical(session.owner)
        synchronized(lock) { canonicalAnchors.remove(actual) }
        Unit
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
        if(scalarOnly) return@outcome scalarEntry(loc, CanonicalIoKind.INSPECT)
        if(canonical) return@outcome canonicalUse(loc, CanonicalIoRequest(CanonicalIoKind.INSPECT, loc)) { session -> session.entry(loc) }
        connected(loc) { c -> c.io { inspectEntry(c, loc) } }
    }
    override suspend fun parent(location: Location) = outcome(location) {
        val loc = remote(location)
        if(scalarOnly || canonical) {
            if(scalarOnly) scalarEntry(loc, CanonicalIoKind.PARENT)
            else canonicalUse(loc, CanonicalIoRequest(CanonicalIoKind.PARENT, loc)) { session -> session.entry(loc) }
            val path = loc.path.value.trimEnd('/')
            return@outcome if(path.isEmpty()) ParentNavigation.Boundary(BoundaryKind.ENDPOINT_ROOT, "SFTP endpoint root")
                else ParentNavigation.Available(loc.copy(path = AbsolutePath(path.substringBeforeLast('/').ifEmpty { "/" })))
        }
        connected(loc) { c ->
            c.io { inspectPath(c, loc) }
            val path = loc.path.value.trimEnd('/')
            if (path.isEmpty()) ParentNavigation.Boundary(BoundaryKind.ENDPOINT_ROOT, "SFTP endpoint root")
            else ParentNavigation.Available(loc.copy(path = AbsolutePath(path.substringBeforeLast('/').ifEmpty { "/" })))
        }
    }
    override suspend fun capabilities(location: Location) = outcome(location) {
        val loc = remote(location)
        if(scalarOnly) {
            synchronized(lock) { if(closed) reject(FailureCode.DISCONNECTED, "SFTP backend closed") }
            return@outcome LocationCapabilities(Capability.entries.associateWith {
                CapabilitySupport.Unavailable("Owned scalar-only SFTP; no listing/content/effect capability")
            })
        }
        if(canonical) return@outcome canonicalCapabilities(loc)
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
            refuseScalarData()
            val loc = remote(location)
            if(canonical) return@outcome canonicalList(loc, emit)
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
        refuseScalarData()
        val loc = remote(location)
        if(canonical) return@outcome canonicalRead(loc, expected, offset)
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
        refuseScalarData()
        val loc = remote(parent); val target = child(loc, rawName)
        if(canonical) return@outcome canonicalCreate(loc, rawName, kind)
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
        refuseScalarData()
        if (operationId.isBlank()) reject(FailureCode.INVALID_INPUT, "Operation ID required")
        val loc = remote(parent)
        if(canonical) return@outcome canonicalStage(loc, operationId)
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
        refuseScalarData()
        remote(stage.location)
        if(canonical) return@outcome canonicalWrite(stage, resume)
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
        refuseScalarData()
        if(canonical) {
            val held = synchronized(lock) { canonicalStages[stage] }
                ?: unsupported("Original live stage unavailable")
            if(held.consumed) unsupported("Stage writer owns actual retirement")
            finishCanonical(held.session.owner)
            synchronized(lock) { canonicalStages.remove(stage) }
            return@outcome Unit // only local handle retirement, never pathname cleanup
        }
        val held = stages[stage.location]
        if (held == null || held.value !== stage || !stages.remove(stage.location, held))
            unsupported("Stage handle is unavailable or already consumed")
        try { held.connection.io { held.file.close() } } finally { held.connection.close() }
    }
    private suspend fun refuse(source: SourceObject): Outcome<MutationReceipt> = outcome(source.location) {
        refuseScalarData()
        val loc = remote(source.location)
        if(canonical) canonicalUse(loc, CanonicalIoRequest(CanonicalIoKind.REFUSAL_VALIDATION, loc, expected=source.expected)) { session -> validate(session.entry(loc).evidence, source.expected) }
        else connected(loc) { c -> c.io { validate(inspectEntry(c, loc).evidence, source.expected) } }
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
    override fun observedPathInterpretations() = if(scalarOnly) emptySet() else setOf(ObservedPathInterpretation.SFTP_PATH_RESOLUTION)
    override fun observedPathCapabilities() = if(scalarOnly) emptySet() else setOf(ObservedPathVerb.READ, ObservedPathVerb.READ_OWNED, ObservedPathVerb.CREATE_FILE_OWNED, ObservedPathVerb.REPLACE_FILE_OWNED)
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
        refuseScalarData()
        observedKind(source, observedKind); val loc = observedLocation(source.location)
        if(canonical)return@outcome canonicalUse(loc,CanonicalIoRequest(CanonicalIoKind.REFUSAL_VALIDATION,loc,expected=source.expected.evidence)){session->session.owner.call{
            val raw=SftpObservedHandle(session.c,ObservedRemoteBudget(observedLimits))
            val current=pathEntry(raw,loc);observedCheck(current,source,afterOwnRead)
            if(current.metadata.type!=Metadata.Reported(EntryType.REGULAR_FILE))unsupported("Known SFTP link/nonregular source refused")
            current
        }}
        val lease = newObservedLease(OwnedIoOperation.OTHER, source)
        var primary: Throwable? = null
        try {
            val c = connection(loc, ConnectionPurpose.OWNED_IO); lease.attach(c)
            c.io { c.connect() }; val raw = SftpObservedHandle(c, ObservedRemoteBudget(observedLimits))
            val e = pathEntry(raw, loc); observedCheck(e, source, afterOwnRead)
            if (e.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE)) unsupported("Known SFTP link/nonregular source refused")
            e
        } catch (failure: Throwable) { primary = failure; throw failure }
        finally { try { closeLease(lease) } catch (close: Throwable) {
            if (primary == null) throw close else primary.addSuppressed(IllegalStateException("Owned SFTP metadata retirement unconfirmed"))
        } }
    }
    override suspend fun openReadObserved(source: ObservedPathSource, offset: Long) = outcome(source.location) {
        refuseScalarData()
        observedKind(source, observedKind); require(offset >= 0)
        val loc = observedLocation(source.location)
        if(canonical)return@outcome canonicalObservedRead(source,loc,offset)
        val lease = newObservedLease(OwnedIoOperation.READ, source)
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
                override fun close() { runBlocking(Dispatchers.IO) { closeLease(lease) } }
            }
        } catch (e: Throwable) {
            try { closeLease(lease) } catch (_: Throwable) { e.addSuppressed(IllegalStateException("Owned SFTP read retirement unconfirmed")) }
            throw e
        }
    }
    private suspend fun canonicalObservedRead(source:ObservedPathSource,loc:Location.Remote,offset:Long):ContentReader {
        val session=canonicalSession(loc,CanonicalIoRequest(CanonicalIoKind.READ,loc,source.expected.evidence,offset))
        try{
            val raw=session.owner.call{
                val actual=SftpObservedHandle(session.c,ObservedRemoteBudget(observedLimits))
                val before=pathEntry(actual,loc);observedCheck(before,source)
                if(before.metadata.type!=Metadata.Reported(EntryType.REGULAR_FILE))unsupported("Known SFTP link/nonregular source refused")
                actual.open(loc.path.value,1);regular(actual,loc,source);actual
            }
            var position=offset
            return CanonicalReader(canonicalIo,session.owner,observedLimits,{synchronized(lock){scalarCalls.remove(session.owner)}},classify=::canonicalStreamFailure){buffer,length->
                raw.read(position,buffer,0,length).also{if(it>0)position=Math.addExact(position,it.toLong())}
            }
        }catch(primary:Throwable){finishCanonical(session.owner,primary);throw primary}
    }
    override suspend fun openReadOwnedObserved(request: ObservedReadRequest, retain: (OwnedObservedRead) -> Unit): Outcome<Unit> {
        if(scalarOnly) return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Scalar-only SFTP content unavailable"))
        val frozen = try { request.owned() } catch (_: Exception) { return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Invalid owned SFTP read request")) }
        if (frozen.maxObservedBytes == 0L || frozen.offsetBytes != 0L || frozen.source.interpretation != observedKind || !accepts(frozen.source.location))
            return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Exact owned SFTP read context unavailable"))
        val loc = try { observedLocation(frozen.source.location) } catch (e: Exception) { return Outcome.Failed(safeFailure(e, false)) }
        val originalUse=if(canonical)try{canonicalIo.captureJobUse(this)}catch(error:CanonicalIoException){return Outcome.Failed(error.failure)}else null
        fun newHolder(slot:OwnedIoRegistry.Slot):OwnedObservedReadOwner = object : OwnedObservedReadOwner(frozen, id, ownedIo, slot) {
            var c: SftpConnection? = null
            var session: CanonicalSession? = null
            var allocating = false
            var raw: SftpObservedHandle? = null
            var position = 0L
            override fun closedConfirmed(){if(canonical)canonicalReads.closedConfirmed(this)}
            override fun classifyFailure(error: Exception): Failure = if (error is SftpIoException) error.failure else super.classifyFailure(error)
            override suspend fun acquire(): DirectoryEntry {
                allocating = true
                if(canonical){
                    val actual=canonicalSessionCaptured(loc,CanonicalIoRequest(CanonicalIoKind.READ,loc,frozen.source.expected.evidence,0),originalUse) { kept ->
                        session=kept;kept.onClientCaptured={c=it}
                    }
                    return actual.owner.call {
                        val handle=SftpObservedHandle(actual.c,ObservedRemoteBudget(observedLimits));raw=handle
                        val current=pathEntry(handle,loc);observedCheck(current,frozen.source)
                        if(current.metadata.type!=Metadata.Reported(EntryType.REGULAR_FILE))unsupported("Known SFTP link/nonregular source refused")
                        handle.open(loc.path.value,1);regular(handle,loc,frozen.source)
                    }
                }
                c = connection(loc, ConnectionPurpose.OWNED_IO)
                val actual = c!!; actual.io { actual.connect() }
                val handle = SftpObservedHandle(actual, ObservedRemoteBudget(observedLimits)); raw = handle
                val current = pathEntry(handle, loc); observedCheck(current, frozen.source)
                if (current.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE)) unsupported("Known SFTP link/nonregular source refused")
                handle.open(loc.path.value, 1)
                return regular(handle, loc, frozen.source)
            }
            override suspend fun readActual(buffer: ByteArray, length: Int): Int {
                val kept=session
                return (if(kept!=null)kept.owner.call{raw!!.read(position,buffer,0,length)}else raw!!.read(position,buffer,0,length)).also{if(it>0)position+=it}
            }
            override suspend fun inspectAfter(): DirectoryEntry {
                val afterRead = snapshot().readCalls > 0
                val handle = raw!!
                val kept=session
                if(kept!=null)return kept.owner.call{observedCheck(pathEntry(handle,loc),frozen.source,afterRead);regular(handle,loc,frozen.source,afterRead)}
                observedCheck(pathEntry(handle, loc), frozen.source, afterRead)
                return regular(handle, loc, frozen.source, afterRead)
            }
            override fun abortActual() { session?.signal() ?: c?.close() }
            override suspend fun closeActualAndJoin() {
                session?.let{finishCanonical(it.owner);return}
                val actual = c
                if (actual != null) retireSftp(actual)
                else if (allocating) reject(FailureCode.AMBIGUOUS_OUTCOME, "Owned SFTP construction remains retained in transport custody")
            }
        }
        val holder=if(canonical)synchronized(lock){
            if(closed)return Outcome.Failed(Failure(FailureCode.DISCONNECTED,"SFTP backend closed"))
            try{canonicalReads.requireCapacity()}catch(_:IllegalStateException){return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Actual SFTP read custody capacity retained"))}
            val slot=when(val r=ownedIo.reserve(OwnedIoOperation.READ)){is Outcome.Success->r.value;is Outcome.Failed->return r}
            newHolder(slot).also{canonicalReads.register(slot,it)}
        }else{
            val slot=when(val r=ownedIo.reserve(OwnedIoOperation.READ)){is Outcome.Success->r.value;is Outcome.Failed->return r}
            newHolder(slot)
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
        refuseScalarData()
        if (request.interpretation != observedKind) unsupported("Explicit SFTP path resolution choice required")
        val p = observedLocation(request.parent.location, true); val loc = child(p, request.rawName); observedLocation(loc)
        replacing?.let { observedKind(it, observedKind); if (it.location != loc) reject(FailureCode.INVALID_INPUT, "Replacement address mismatch"); observedParent(loc, p) }
        val lease = newObservedLease(OwnedIoOperation.WRITER_PREFLIGHT, replacing, request.parent, loc, request.operationId)
        var session: CanonicalSession?=null
        suspend fun <T> ownedAction(block:suspend(CanonicalIoProducer?)->T):T = session?.let{it.owner.call{block(this)}}?:block(null)
        try {
            val actual=if(canonical){
                val original=if(replacing==null)CanonicalIoRequest(CanonicalIoKind.CREATE,p,rawName=request.rawName,creationKind=CreationKind.EMPTY_FILE,operationId=request.operationId)
                    else CanonicalIoRequest(CanonicalIoKind.REPLACE,loc,expected=replacing.expected.evidence,operationId=request.operationId)
                canonicalSession(loc,original){kept->
                    session=kept;lease.bindCanonicalRetirement{finishCanonical(kept.owner)}
                    kept.onClientCaptured={lease.attach(it)}
                }.c
            }else connection(loc,ConnectionPurpose.OWNED_IO).also{lease.attach(it);it.io{it.connect()}}
            ownedAction {
            val raw = SftpObservedHandle(actual, ObservedRemoteBudget(observedLimits))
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
            val writer=object : RemoteObservedWriter() {
                var started = false; var count = 0L
                val cap = minOf(request.maxPayloadBytes, observedLimits.maxPayloadBytes)
                override fun abortTransport() { actual.close() }
                suspend fun start(producer:CanonicalIoProducer?) {
                    if (started) return
                    checkParent(true)
                    if (replacing == null) {
                        raw.open(loc.path.value, 1 or 2 or 8 or 32) // READ|WRITE|CREAT|EXCL
                        effectAcknowledged = true
                        producer?.returnedAddress(loc)
                        // Actual HANDLE known: retain requested spelling BEFORE FSTAT/query/suspension.
                        withContext(NonCancellable) { retain(ObservedPathOutput(id, request.operationId, loc, interpretation = observedKind)) }
                        regular(raw, loc, null)
                    } else {
                        observedCheck(pathEntry(raw, loc), replacing)
                        regular(raw, loc, replacing)
                        // Existing target is known before a potentially ambiguous truncate.
                        producer?.returnedAddress(loc)
                        withContext(NonCancellable) { retain(ObservedPathOutput(id, request.operationId, loc, replacing.expected, observedKind)) }
                        effectAcknowledged = true
                        raw.truncate()
                    }
                    started = true
                }
                override suspend fun writeOwned(buffer: ByteArray, offset: Int, length: Int) = ownedAction { producer ->
                    if (length.toLong() > cap - count) unsupported("Original SFTP upload cap exhausted")
                    start(producer); raw.write(count, buffer, offset, length); count += length
                }
                override suspend fun finishOwned(): ObservedPathMutationReceipt = ownedAction { producer ->
                    start(producer)
                    val final = regular(raw, loc, null)
                    raw.close()
                    val current = pathEntry(raw, loc)
                    observedCheck(current, ObservedPathSource(loc, PathObservation.from(final), observedKind), true)
                    val parent = pathEntry(raw, p)
                    ObservedPathMutationReceipt(ObservedPathResult(ObservedPathSource(loc, PathObservation.from(current), observedKind),
                        ObservedPathDirectory(p, PathObservation.from(parent)), observedChecks(true) + if (replacing == null) listOf(ObservedPathCheck.OWNED_EXCLUSIVE_FILE_CREATE) else emptyList()))
                }
                override fun closedConfirmed(){if(canonical)synchronized(lock){canonicalWriters.remove(this)}}
                override suspend fun closeOwned() {
                    closeLease(lease)
                }
            }
            if(canonical){
                val stop=synchronized(lock){canonicalWriters[writer]=Unit;closed}
                if(stop)writer.abort()
            }
            writer
            }
        } catch (e: Throwable) {
            // Keep primary cancellation/failure; actual preflight remains inspectable if close fails.
            try { closeLease(lease) } catch (_: Throwable) { e.addSuppressed(IllegalStateException("Owned SFTP preflight retirement unconfirmed")) }
            throw e
        }
    }
    /** Stops this concrete issuer and joins SAME retained objects. Inspection/facts are
     * never retirement authority; unacknowledged effect records stay separately held. */
    suspend fun closeCanonicalAndJoin():Outcome<Unit>{
        if(!canonical)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Legacy SFTP has no canonical global retirement contract"))
        val forbidden=canonicalIo.globalRetirementRefusal() // BEFORE mutex, NC or any all-owner join
        close();if(forbidden!=null)return Outcome.Failed(forbidden)
        return withContext(NonCancellable){canonicalClosing.withLock{
            for(actual in synchronized(lock){scalarCalls.keys.toList()})when(val result=canonicalIo.retire(actual)){
                is Outcome.Failed->retainCanonicalCloseFailure(result.failure)
                is Outcome.Success->synchronized(lock){scalarCalls.remove(actual);canonicalStages.entries.removeIf{it.value.session.owner===actual};canonicalAnchors.entries.removeIf{it.value.owner===actual}}
            }
            // Keep settling independent originals even when another actual owner failed.
            for(actual in canonicalReads.originals())try{when(val result=actual.closeAndJoin()){
                is Outcome.Failed->retainCanonicalCloseFailure(result.failure)
                is Outcome.Success->Unit // SAME actual post-registry hook removed its index entry.
            }}catch(_:Throwable){retainCanonicalCloseFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual SFTP read custody publication remains held"))}
            for(actual in synchronized(lock){canonicalWriters.keys.toList()})try{
                actual.closeAndJoin();synchronized(lock){canonicalWriters.remove(actual)}
            }catch(_:Throwable){retainCanonicalCloseFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual SFTP writer closure remains held"))}
            for(actual in synchronized(lock){canonicalLeases.keys.toList()})try{closeLease(actual)}
                catch(_:Throwable){retainCanonicalCloseFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual SFTP preflight closure remains held"))}
            synchronized(lock){canonicalCloseFailure}?.let{return@withLock Outcome.Failed(it)}
            val snapshot=when(val r=canonicalIo.inspectCanonicalIo(1000)){is Outcome.Success->r.value;is Outcome.Failed->return@withLock r}
            if(snapshot.truncated||snapshot.entries.isNotEmpty())return@withLock Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual SFTP canonical owners remain held"))
            if(snapshot.effects.isNotEmpty())return@withLock Outcome.Failed(Failure(FailureCode.CONFLICT,"Canonical SFTP effects await actual original job-issuer acknowledgement; local resources settled"))
            Outcome.Success(Unit)
        }}
    }
    override fun close() {
        if(scalarOnly || canonical) {
            val originals = synchronized(lock) { closed = true
                Triple(scalarCalls.keys.toList(),canonicalReads.originals(),canonicalWriters.keys.toList()) }
            originals.first.forEach { actual->signalCanonical { actual.signalClose() } }
            originals.second.forEach { actual->signalCanonical { actual.abort() } };originals.third.forEach { actual->signalCanonical { actual.abort() } }
            val leases=synchronized(lock){canonicalLeases.keys.toList()};leases.forEach{actual->signalCanonical { actual.abort() }} // no IO/consumer callback under backend monitor
            return // Signal only; existing owned inspection retains pending/failed actual owners.
        }
        val current = synchronized(lock) { closed = true; stages.clear(); connections.toList() }
        current.forEach { it.close() }
    }
}
