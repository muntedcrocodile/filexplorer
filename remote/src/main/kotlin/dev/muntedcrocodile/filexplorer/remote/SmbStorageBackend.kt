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
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
class SmbStorageBackend private constructor(profiles: List<SmbProfile>, private val observedLimits: ObservedRemoteLimits,
    private val canonical:Boolean,private val canonicalTests:CanonicalTestHooks?=null) : StorageBackend, AutoCloseable, OwnedIoInspection, CanonicalRemoteIoInspection {
    constructor(profiles:List<SmbProfile>,observedLimits:ObservedRemoteLimits=ObservedRemoteLimits()):this(profiles,observedLimits,false)
    companion object {
        fun configuredCanonical(profiles:List<SmbProfile>,observedLimits:ObservedRemoteLimits=ObservedRemoteLimits())=SmbStorageBackend(profiles,observedLimits,true)
        internal fun canonicalForTests(profiles:List<SmbProfile>,hooks:CanonicalTestHooks)=SmbStorageBackend(profiles,ObservedRemoteLimits(),true,hooks)
    }
    /** Null in production. Constructor gates only; never scripted server/auth success. */
    internal class CanonicalTestHooks(val transport:SmbOwnedCustody?=null,
        val captured:(SmbConnection,SmbClientOpening)->Unit={_,_->},val beforeConnect:suspend(SmbConnection)->Unit={},
        val readPublication:CanonicalReadIndex.Hooks=CanonicalReadIndex.Hooks())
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
    private enum class ConnectionPurpose { LEGACY, OWNED_IO, CANONICAL_OWNED }
    private val ownedTransport = canonicalTests?.transport?:SmbOwnedCustody()
    private val ownedIo = OwnedIoRegistry(id, maxWriters = observedLimits.maxLiveWriters)
    override fun inspectOwnedIo(limit: Int) = if(canonical)canonicalReads.inspect(ownedIo,limit)else ownedIo.inspectOwnedIo(limit)
    private fun connection(loc: Location.Remote, purpose: ConnectionPurpose = ConnectionPurpose.LEGACY,
        opening:SmbClientOpening?=null,capture:((SmbConnection)->Unit)?=null): SmbConnection {
        if(purpose==ConnectionPurpose.CANONICAL_OWNED){
            val profile=synchronized(lock){if(closed)smbReject(FailureCode.DISCONNECTED,"SMB backend closed");check(canonical&&opening!=null&&capture!=null);profiles.getValue(loc.endpoint.id)}
            val released:(SmbConnection)->Unit={actual->synchronized(lock){connections.remove(actual)};Unit}
            return SmbConnection.owned(profile,released,ownedTransport,checkNotNull(opening)){actual->synchronized(lock){connections.add(actual)};checkNotNull(capture)(actual)}
        }
        if(canonical)smbUnsupported("Canonical SMB requires an actual pre-reserved opening; no legacy allocator fallback")
        return synchronized(lock) {
        if (closed) smbReject(FailureCode.DISCONNECTED, "SMB backend closed")
        val release: (SmbConnection) -> Unit = { actual -> synchronized(lock) {
            connections.remove(actual); stages.entries.removeIf { it.value.connection === actual }
        } }
        val profile = profiles.getValue(loc.endpoint.id)
        (if (purpose == ConnectionPurpose.OWNED_IO) SmbConnection.owned(profile, release, ownedTransport)
            else SmbConnection(profile, release)).also { connections.add(it) }
    }
    }
    private fun canonicalStreamFailure(error:Throwable):Throwable=when(error){
        is CanonicalIoException->SmbIoException(error.failure)
        is SftpIoException->SmbIoException(error.failure)
        else->error // original CancellationException is NEVER wrapped
    }
    private fun pathAllowance(loc:Location.Remote)=maxOf(1,SmbNames.parts(loc).size)*3+4
    private val canonicalIo=CanonicalIoOwners(id,ownedIo)
    private val canonicalReads=CanonicalReadIndex(id,canonicalTests?.readPublication?:CanonicalReadIndex.Hooks())
    private val canonicalWriters=java.util.IdentityHashMap<ObservedPathStreamWriter,Unit>()
    private val canonicalClosing=Mutex()
    private var canonicalCloseFailure:Failure?=null
    private fun retainCanonicalCloseFailure(failure:Failure){synchronized(lock){if(canonicalCloseFailure==null)canonicalCloseFailure=failure}}
    private fun signalCanonical(action:()->Unit){try{action()}catch(_:Throwable){retainCanonicalCloseFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual canonical stop signal remains unconfirmed"))}}

    private val canonicalLeases=java.util.IdentityHashMap<SmbBackendLease,Unit>()
    private fun newObservedLease(kind:OwnedIoOperation,source:ObservedPathSource?=null,parent:ObservedPathDirectory?=null,
        attribution:Location?=source?.location,operationId:String?=null):SmbBackendLease {
        if(!canonical)return SmbBackendLease(ownedIo,id,kind,source,parent,attribution,operationId)
        return synchronized(lock){
            if(closed)smbReject(FailureCode.DISCONNECTED,"SMB backend closed")
            SmbBackendLease(ownedIo,id,kind,source,parent,attribution,operationId,true).also{canonicalLeases[it]=Unit}
        }
    }
    private suspend fun closeLease(actual:SmbBackendLease){actual.close();if(canonical)synchronized(lock){canonicalLeases.remove(actual)}}

    private val canonicalOwners=java.util.IdentityHashMap<CanonicalIoOwner,Unit>()
    override fun inspectCanonicalIo(limit:Int)=canonicalIo.inspectCanonicalIo(limit)
    private inner class CanonicalSession(val owner:CanonicalIoOwner,val opening:SmbClientOpening){
        lateinit var c:SmbConnection
        var onClientCaptured:(SmbConnection)->Unit={}
        val budget=ObservedRemoteBudget(observedLimits)
        private val handles=ArrayList<DiskEntry>()
        fun hold(actual:DiskEntry){synchronized(handles){check(handles.size<128);handles+=actual}}
        suspend fun retire(){opening.retire();synchronized(handles){handles.clear()}}
        suspend fun <T> call(mutation:Boolean=false,allowance:Int=1,action:()->T):T=try{
            owner.call{repeat(allowance){budget.metadata()};c.io(mutation,action)}
        }catch(error:Throwable){throw canonicalStreamFailure(error)}
    }
    fun bindJobEffects(member:JobEffectBackendMember):Outcome<Unit>{
        if(!canonical)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Only canonical SMB supports original job effect custody"))
        synchronized(lock){if(closed)return Outcome.Failed(Failure(FailureCode.DISCONNECTED,"SMB backend closed"))}
        return canonicalIo.bindJobEffects(this,member)
    }
    private suspend fun canonicalSession(loc:Location.Remote,request:CanonicalIoRequest,retain:(CanonicalSession)->Unit={}):CanonicalSession =
        try{canonicalSessionCaptured(loc,request,canonicalIo.captureJobUse(this),retain)}
        catch(error:CanonicalIoException){throw SmbIoException(error.failure)}
    private fun retainCanonicalOwner(actual:CanonicalIoOwner){
        val stop=synchronized(lock){canonicalOwners[actual]=Unit;closed}
        if(stop)actual.signalClose()
    }
    private fun releaseUntouchedCanonicalOwner(actual:CanonicalIoOwner){synchronized(lock){canonicalOwners.remove(actual)}}
    private suspend fun canonicalSessionCaptured(loc:Location.Remote,request:CanonicalIoRequest,originalUse:CanonicalJobUse?,retain:(CanonicalSession)->Unit={}):CanonicalSession {
        synchronized(lock){
            if(closed)smbReject(FailureCode.DISCONNECTED,"SMB backend closed")
            if(SmbNames.parts(loc).size>observedLimits.maxComponents)smbUnsupported("Canonical SMB component allowance exceeded")
        }
        val owner=when(val reserved=canonicalIo.reserve(request,originalUse,::retainCanonicalOwner,::releaseUntouchedCanonicalOwner)){
            is Outcome.Failed->throw SmbIoException(reserved.failure)
            is Outcome.Success->reserved.value
        }
        try{return owner.call{
            val session=acquire({CanonicalSession(owner,SmbClientOpening())},{it.retire()},{it.opening.requestClose()})
            retain(session)
            val actual=connection(loc,ConnectionPurpose.CANONICAL_OWNED,session.opening){session.c=it;session.onClientCaptured(it);canonicalTests?.captured?.invoke(it,session.opening)}
            check(session.c===actual);canonicalTests?.beforeConnect?.invoke(actual);actual.io{actual.connect()};session
        }}catch(primary:Throwable){val safe=canonicalStreamFailure(primary);retireCanonical(owner,safe);throw safe}
    }
    private suspend fun retireCanonical(owner:CanonicalIoOwner,primary:Throwable?=null){
        when(val result=canonicalIo.retire(owner)){
            is Outcome.Success->synchronized(lock){canonicalOwners.remove(owner)}
            is Outcome.Failed->if(primary==null)throw SmbIoException(result.failure)else primary.addSuppressed(ContentCloseException(result.failure))
        }
    }
    private suspend fun <T> canonicalUse(loc:Location.Remote,request:CanonicalIoRequest,block:suspend(CanonicalSession)->T):T {
        val actual=canonicalSession(loc,request);var primary:Throwable?=null
        try{return block(actual)}catch(error:Throwable){val safe=canonicalStreamFailure(error);primary=safe;throw safe}finally{retireCanonical(actual.owner,primary)}
    }
    private suspend fun canonicalList(loc:Location.Remote,emit:suspend(ListingEvent)->Unit)=
        canonicalUse(loc,CanonicalIoRequest(CanonicalIoKind.LIST,loc)){session->
            val c=session.c
            val dir=session.call(allowance=pathAllowance(loc)) { ancestors(c,loc){
                val actual=c.share.openDirectory(SmbNames.parts(loc).joinToString("\\"),readAttrs+AccessMask.FILE_LIST_DIRECTORY,
                    EnumSet.noneOf(FileAttributes::class.java),sharedRead,SMB2CreateDisposition.FILE_OPEN,noFollow).also{session.hold(it)}
                if(reparse(attrs(actual).basicInformation.fileAttributes))smbUnsupported("SMB reparse directory traversal refused")
                actual
            }}
            var previous:ByteArray?=null;var pages=0
            while(true){
                val batch=session.call {
                    val tree=c.share.treeConnect
                    val flags=if(pages==0)setOf(SMB2QueryDirectoryRequest.SMB2QueryDirectoryFlags.SMB2_RESTART_SCANS)else emptySet()
                    val request=SMB2QueryDirectoryRequest(tree.negotiatedProtocol.dialect,tree.session.sessionId,tree.treeId,dir.fileId,
                        FileInformationClass.FileDirectoryInformation,flags,0,null,65536)
                    val response=tree.session.send<SMB2QueryDirectoryResponse>(request).get(profiles.getValue(loc.endpoint.id).timeoutMillis.toLong(),TimeUnit.MILLISECONDS)
                    if(response.header.statusCode==NtStatus.STATUS_NO_MORE_FILES.value)null else{
                        if(response.header.statusCode!=NtStatus.STATUS_SUCCESS.value)smbReject(FailureCode.IO,"SMB directory query failed before completion")
                        val buffer=response.outputBuffer?:smbReject(FailureCode.IO,"SMB empty page without completion")
                        if(++pages>100000||buffer.contentEquals(previous))smbReject(FailureCode.IO,"SMB repeated/excessive pages")
                        previous=buffer
                        SmbDirectoryPage.decode(buffer).map{a->entry(SmbNames.child(loc,a.fileName),metadata(a.fileAttributes,a.endOfFile,a.lastWriteTime,a.lastAccessTime,a.changeTime,a.creationTime))}
                    }
                }?:break
                // Backpressure runs on the original cancellable caller, not under the
                // independent actual network producer being joined during cancellation.
                for(batchPart in batch.chunked(128)){currentCoroutineContext().ensureActive();emit(ListingEvent.Entries(batchPart))}
            }
            emit(ListingEvent.Totals(Metadata.Unknown(UnknownReason.UNSUPPORTED)))
        }
    private suspend fun canonicalRead(loc:Location.Remote,expected:ObjectEvidence?,offset:Long):ContentReader {
        if(offset<0)smbReject(FailureCode.INVALID_INPUT,"Negative SMB read offset")
        val session=canonicalSession(loc,CanonicalIoRequest(CanonicalIoKind.READ,loc,expected,offset));val c=session.c
        try{
            val file=session.call(allowance=pathAllowance(loc)) {ancestors(c,loc){
                val actual=open(c,loc,true).also{session.hold(it)};val a=attrs(actual)
                if(actual !is File||reparse(a.basicInformation.fileAttributes)||directory(a.basicInformation.fileAttributes))smbUnsupported("SMB read requires actual non-directory non-reparse file")
                expected?.let{validate(entry(loc,a).evidence,it)}
                actual
            }}
            var position=offset
            return CanonicalReader(canonicalIo,session.owner,observedLimits,{synchronized(lock){canonicalOwners.remove(session.owner)}},classify=::canonicalStreamFailure){buffer,allowed->
                c.io{file.read(buffer,position,0,allowed).also{if(it>0)position=Math.addExact(position,it.toLong())}}
            }
        }catch(primary:Throwable){retireCanonical(session.owner,primary);throw primary}
    }
    private suspend fun canonicalCreate(parent:Location.Remote,name:String,kind:CreationKind):DirectoryEntry {
        val target=SmbNames.child(parent,name)
        return canonicalUse(parent,CanonicalIoRequest(CanonicalIoKind.CREATE,parent,rawName=name,creationKind=kind)){session->session.owner.call{
            repeat(pathAllowance(target)){session.budget.metadata()}
            session.c.io(true){
                val actual=exclusive(session.c,target,kind){known->session.hold(known);returnedAddress(target)}
                entry(target,attrs(actual))
            }
        }}
    }
    private data class CanonicalStage(val value:StagedObject,val session:CanonicalSession,val file:File,var consumed:Boolean=false)
    private val canonicalStages=java.util.IdentityHashMap<StagedObject,CanonicalStage>()
    private suspend fun canonicalStage(parent:Location.Remote,op:String):StagedObject {
        if(op.isBlank())smbReject(FailureCode.INVALID_INPUT,"Stage operation attribution required")
        val session=canonicalSession(parent,CanonicalIoRequest(CanonicalIoKind.STAGE,parent,operationId=op))
        try{return session.owner.call{
            val target=SmbNames.child(parent,".filexplorer-${UUID.randomUUID()}.partial");repeat(pathAllowance(target)){session.budget.metadata()}
            session.c.io(true){
                val actual=exclusive(session.c,target,CreationKind.EMPTY_FILE){known->session.hold(known);returnedAddress(target)}
                if(actual !is File)smbReject(FailureCode.AMBIGUOUS_OUTCOME,"SMB created stage not an actual file handle")
                val value=StagedObject(id,op,target,entry(target,attrs(actual)).evidence)
                synchronized(lock){if(closed)smbReject(FailureCode.AMBIGUOUS_OUTCOME,"SMB actual stage retained at shutdown");canonicalStages[value]=CanonicalStage(value,session,actual)}
                value
            }
        }}catch(primary:Throwable){retireCanonical(session.owner,primary);throw primary}
    }
    private fun canonicalWrite(stage:StagedObject,resume:ResumePoint?):ContentWriter {
        if(resume!=null)smbUnsupported("SMB has no durable stage identity/version resume")
        val held=synchronized(lock){
            if(closed)smbReject(FailureCode.DISCONNECTED,"SMB backend closed")
            val actual=canonicalStages[stage]
            if(actual==null||actual.value!==stage||actual.consumed)smbUnsupported("Only SAME original live SMB stage may be written once")
            actual.consumed=true;actual
        }
        var position=0L
        return CanonicalWriter(canonicalIo,held.session.owner,observedLimits.maxPayloadBytes,
            {synchronized(lock){canonicalStages.remove(stage);canonicalOwners.remove(held.session.owner)}},{bytes->
                held.session.budget.request()
                val n=held.session.c.io(true){held.file.write(bytes,position,0,bytes.size)}
                if(n!=bytes.size.toLong())smbReject(FailureCode.AMBIGUOUS_OUTCOME,"SMB actual partial write; no replay")
                position=Math.addExact(position,n.toLong())
            },{smbUnsupported("SMB durable object/revision checkpoint unavailable; retain partial")},::canonicalStreamFailure)
    }
    private suspend fun <T> connected(loc: Location.Remote, action: suspend (SmbConnection) -> T): T {
        if(canonical)return canonicalUse(loc,CanonicalIoRequest(CanonicalIoKind.INSPECT,loc)){session->session.owner.call{repeat(pathAllowance(loc)){session.budget.metadata()};action(session.c)}}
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
            if(canonical)return@smbOutcome canonicalList(loc,emit)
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
        if(canonical)return@smbOutcome canonicalRead(loc,expected,offset)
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
    private fun exclusive(c: SmbConnection, loc: Location.Remote, kind: CreationKind, capture:(DiskEntry)->Unit = {}): DiskEntry {
        var acknowledged = false
        try {
            return ancestors(c, loc) {
                c.share.open(SmbNames.parts(loc).joinToString("\\"), readAttrs + AccessMask.FILE_WRITE_DATA,
                    if (kind == CreationKind.DIRECTORY) setOf(FileAttributes.FILE_ATTRIBUTE_DIRECTORY) else setOf(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                    emptySet(), SMB2CreateDisposition.FILE_CREATE,
                    noFollow + if (kind == CreationKind.DIRECTORY) SMB2CreateOptions.FILE_DIRECTORY_FILE else SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)
                    .also { acknowledged = true; capture(it) }
            }
        } catch (e: Exception) {
            if (acknowledged) smbReject(FailureCode.AMBIGUOUS_OUTCOME, "SMB create acknowledged; handle release failed; reconcile parent")
            throw e
        }
    }
    override suspend fun create(parent: Location, rawName: String, kind: CreationKind) = smbOutcome(true) {
        if(canonical)return@smbOutcome canonicalCreate(remote(parent),rawName,kind)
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
        if(canonical)return@smbOutcome canonicalStage(loc,operationId)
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
        if(canonical)return@smbOutcome canonicalWrite(stage,resume)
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
        if(canonical){
            val actual=synchronized(lock){canonicalStages[stage]}?:smbUnsupported("Original live stage unavailable")
            if(actual.consumed)smbUnsupported("Stage writer owns actual retirement")
            retireCanonical(actual.session.owner);synchronized(lock){canonicalStages.remove(stage)}
            return@smbOutcome Unit // actual local handle retirement, not pathname cleanup
        }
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
    private suspend fun <T> observedSmbOutcome(mutation: Boolean = false, action: suspend () -> T): Outcome<T> = smbOutcome(mutation) {
        try { action() } catch (e: SftpIoException) { throw SmbIoException(e.failure) }
    }
    override fun observedPathInterpretations() = setOf(ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE)
    override fun observedPathCapabilities() = setOf(ObservedPathVerb.READ, ObservedPathVerb.READ_OWNED, ObservedPathVerb.CREATE_FILE_OWNED, ObservedPathVerb.REPLACE_FILE_OWNED, ObservedPathVerb.RENAME, ObservedPathVerb.DELETE)
    private val observedKind = ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE
    private fun observedLocation(location: Location) = remote(location).also { observedPath(it, observedLimits, it.path.value == "/") }
    private fun heldAncestors(c: SmbConnection, loc: Location.Remote, budget: ObservedRemoteBudget, track: (DiskEntry) -> Unit): List<DiskEntry> {
        val held = ArrayList<DiskEntry>()
        try {
            val parts = SmbNames.parts(loc)
            for (path in listOf("") + parts.dropLast(1).indices.map { parts.take(it + 1).joinToString("\\") }) {
                budget.metadata()
                val h = c.share.openDirectory(path, readAttrs, EnumSet.noneOf(FileAttributes::class.java), sharedRead, SMB2CreateDisposition.FILE_OPEN, noFollow)
                track(h); held += h; budget.metadata()
                val a = attrs(h).basicInformation.fileAttributes
                if (reparse(a) || !directory(a)) smbUnsupported("Observed SMB ancestor is reparse/non-directory")
            }
            return held
        } catch (failure: Throwable) { throw failure }
    }
    /** Keep exact original-fact failures typed BEFORE the actual connection IO mapper. */
    private fun smbObservedCheck(entry: DirectoryEntry, source: ObservedPathSource, afterRead: Boolean = false) {
        observedPathMismatch(entry, source, afterRead)?.let { throw SmbIoException(it) }
    }
    private fun ordinary(file: DiskEntry, loc: Location.Remote, budget: ObservedRemoteBudget, source: ObservedPathSource? = null, afterRead: Boolean = false): DirectoryEntry {
        budget.metadata(); val a = attrs(file)
        if (reparse(a.basicInformation.fileAttributes) || directory(a.basicInformation.fileAttributes) || file !is File) smbUnsupported("Observed SMB handle is reparse/directory, never a byte file")
        val e = entry(loc, a); source?.let { smbObservedCheck(e, it, afterRead) }; return e
    }
    private fun observedNames(c: SmbConnection, loc: Location.Remote, max: Int, budget: ObservedRemoteBudget, track: (DiskEntry) -> Unit): Set<String> {
        budget.metadata()
        val dir = c.share.openDirectory(SmbNames.parts(loc).joinToString("\\"), readAttrs + AccessMask.FILE_LIST_DIRECTORY, EnumSet.noneOf(FileAttributes::class.java), sharedRead, SMB2CreateDisposition.FILE_OPEN, noFollow)
        track(dir)
        run {
            budget.metadata(); val a = attrs(dir).basicInformation.fileAttributes
            if (reparse(a) || !directory(a)) smbUnsupported("SMB scan requires ordinary directory")
            val names = HashSet<String>(); var pages = 0
            while (true) {
                budget.metadata(); val tree = c.share.treeConnect
                val flags = if (pages++ == 0) setOf(SMB2QueryDirectoryRequest.SMB2QueryDirectoryFlags.SMB2_RESTART_SCANS) else emptySet()
                val req = SMB2QueryDirectoryRequest(tree.negotiatedProtocol.dialect, tree.session.sessionId, tree.treeId, dir.fileId, FileInformationClass.FileDirectoryInformation, flags, 0, null, 65536)
                val r = tree.session.send<SMB2QueryDirectoryResponse>(req).get(profiles.getValue(loc.endpoint.id).timeoutMillis.toLong(), TimeUnit.MILLISECONDS)
                if (r.header.statusCode == NtStatus.STATUS_NO_MORE_FILES.value) return names
                if (r.header.statusCode != NtStatus.STATUS_SUCCESS.value) smbReject(FailureCode.IO, "Observed SMB scan incomplete")
                val entries = SmbDirectoryPage.decode(r.outputBuffer)
                if (entries.isEmpty()) smbReject(FailureCode.IO, "Observed SMB scan made no progress")
                for (e in entries) if (e.fileName !in setOf(".", "..")) {
                    if (!names.add(e.fileName) || names.size > max) smbUnsupported("Observed SMB name scan duplicate/over budget")
                }
            }
        }
    }
    private class ObservedClient(val c:SmbConnection,val session:CanonicalSession?){
        val connected get()=session!=null
        suspend fun <T> run(block:suspend(CanonicalIoProducer?)->T):T=if(session!=null)session.owner.call{block(this)}else block(null)
        suspend fun <T> io(mutation:Boolean=false,block:()->T):T=run{smbObservedIo(c,mutation,block)}
        // Only a producer received from this private actual client's run is threaded
        // through the backend's nested helpers. No caller fact/Boolean selects it.
        suspend fun <T> io(producer:CanonicalIoProducer?,mutation:Boolean=false,block:()->T):T=
            if(producer!=null)smbObservedIo(c,mutation,block)else io(mutation,block)
    }
    private suspend fun observedClient(loc:Location.Remote,request:CanonicalIoRequest,lease:SmbBackendLease):ObservedClient {
        if(!canonical)return ObservedClient(connection(loc,ConnectionPurpose.OWNED_IO).also{lease.attach(it)},null)
        val session=canonicalSession(loc,request){kept->
            lease.bindCanonicalRetirement{retireCanonical(kept.owner)}
            kept.onClientCaptured={lease.attach(it)}
        }
        return ObservedClient(session.c,session)
    }
    override suspend fun inspectObservedFile(source: ObservedPathSource, afterOwnRead: Boolean) = observedSmbOutcome {
        observedKind(source, observedKind); val loc = observedLocation(source.location)
        val lease = newObservedLease(OwnedIoOperation.OTHER, source)
        var primary: Throwable? = null
        try {
            val client=observedClient(loc,CanonicalIoRequest(CanonicalIoKind.REFUSAL_VALIDATION,loc,expected=source.expected.evidence),lease);val c=client.c
            client.io {
                if(!client.connected)c.connect(); val b = ObservedRemoteBudget(observedLimits); heldAncestors(c, loc, b) { lease.track(it) }
                b.metadata(); ordinary(lease.track(open(c, loc)), loc, b, source, afterOwnRead)
            }
        } catch (failure: Throwable) { primary = failure; throw failure }
        finally { try { closeLease(lease) } catch (close: Throwable) { if (primary == null) throw close else primary.addSuppressed(IllegalStateException("Owned SMB retirement unconfirmed")) } }
    }
    override suspend fun openReadObserved(source: ObservedPathSource, offset: Long) = observedSmbOutcome {
        observedKind(source, observedKind); require(offset >= 0); val loc = observedLocation(source.location)
        if(canonical)return@observedSmbOutcome canonicalObservedRead(source,loc,offset)
        val lease = newObservedLease(OwnedIoOperation.READ, source)
        try {
            val c = connection(loc, ConnectionPurpose.OWNED_IO); lease.attach(c)
            val b = ObservedRemoteBudget(observedLimits)
            val file = smbObservedIo(c) {
                c.connect(); heldAncestors(c, loc, b) { lease.track(it) }; b.metadata()
                lease.track(open(c, loc, true)).also { ordinary(it, loc, b, source) } as File
            }
            object : ContentReader {
                var position = offset
                override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    checkBounds(buffer, offset, length); if (length == 0) return 0
                    return smbObservedIo(c) {
                        val requested = b.readRequest(minOf(length, 32768)); val n = file.read(buffer, position, offset, requested)
                        if (n != -1 && n !in 1..requested) smbReject(FailureCode.IO, "Invalid observed SMB read count")
                        if (n > 0) { b.data(n); position += n }; n
                    }
                }
                override fun close() { runBlocking(Dispatchers.IO) { closeLease(lease) } }
            }
        } catch (error: Throwable) { try { closeLease(lease) } catch (_: Throwable) { error.addSuppressed(IllegalStateException("Owned SMB read retirement unconfirmed")) }; throw error }
    }
    private suspend fun canonicalObservedRead(source:ObservedPathSource,loc:Location.Remote,offset:Long):ContentReader {
        val lease=newObservedLease(OwnedIoOperation.READ,source)
        try{
            val client=observedClient(loc,CanonicalIoRequest(CanonicalIoKind.READ,loc,source.expected.evidence,offset),lease)
            val c=client.c;val budget=ObservedRemoteBudget(observedLimits)
            val file=client.io{
                heldAncestors(c,loc,budget){lease.track(it)};budget.metadata()
                lease.track(open(c,loc,true)).also{ordinary(it,loc,budget,source)} as File
            }
            var position=offset
            return object:ContentReader,AsyncContentClose{
                private val actual=CanonicalReader(canonicalIo,client.session!!.owner,observedLimits,{},classify=::canonicalStreamFailure){buffer,allowed->
                    smbObservedIo(c){
                        val requested=budget.readRequest(allowed);val n=file.read(buffer,position,0,requested)
                        if(n != -1 && n !in 1..requested)smbReject(FailureCode.IO,"Invalid actual observed SMB read count")
                        if(n>0){budget.data(n);position+=n};n
                    }
                }
                override suspend fun read(buffer:ByteArray,offset:Int,length:Int)=actual.read(buffer,offset,length)
                override fun abort()=actual.abort()
                override fun close()=actual.close()
                override suspend fun closeAndJoin():Outcome<Unit>{
                    val closed=actual.closeAndJoin();if(closed is Outcome.Failed)return closed
                    return try{closeLease(lease);Outcome.Success(Unit)}catch(error:Exception){Outcome.Failed(smbFailure(error,false))}
                }
            }
        }catch(primary:Throwable){try{closeLease(lease)}catch(_:Throwable){primary.addSuppressed(IllegalStateException("Actual observed SMB reader retained"))};throw primary}
    }
    override suspend fun openReadOwnedObserved(request: ObservedReadRequest, retain: (OwnedObservedRead) -> Unit): Outcome<Unit> {
        val frozen = try { request.owned() } catch (_: Exception) { return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Invalid owned SMB request")) }
        if (frozen.maxObservedBytes == 0L || frozen.offsetBytes != 0L || frozen.source.interpretation != observedKind || !accepts(frozen.source.location))
            return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Exact owned SMB context unavailable"))
        val loc = try { observedLocation(frozen.source.location) } catch (e: Exception) { return Outcome.Failed(smbFailure(e, false)) }
        val originalUse=if(canonical)try{canonicalIo.captureJobUse(this)}catch(error:CanonicalIoException){return Outcome.Failed(error.failure)}else null
        fun newHolder(slot:OwnedIoRegistry.Slot):OwnedObservedReadOwner = object : OwnedObservedReadOwner(frozen, id, ownedIo, slot) {
            var actual: SmbConnection? = null; var allocating = false; var position = 0L
            var session:CanonicalSession?=null
            val handles = ArrayList<DiskEntry>(); val b = ObservedRemoteBudget(observedLimits)
            lateinit var file: File
            override fun closedConfirmed(){if(canonical)canonicalReads.closedConfirmed(this)}
            override fun classifyFailure(error: Exception) = when(error) { is SmbIoException -> error.failure; is SftpIoException -> error.failure; else -> super.classifyFailure(error) }
            override suspend fun acquire(): DirectoryEntry {
                allocating = true
                if(canonical){
                    val kept=canonicalSessionCaptured(loc,CanonicalIoRequest(CanonicalIoKind.READ,loc,frozen.source.expected.evidence,0),originalUse){session=it;it.onClientCaptured={actual=it}}
                    return kept.owner.call{smbObservedIo(kept.c){
                        heldAncestors(kept.c,loc,b){handles.add(it)};b.metadata()
                        val f=open(kept.c,loc,true);handles.add(f)
                        ordinary(f,loc,b,frozen.source).also{file=f as File}
                    }}
                }
                actual=connection(loc,ConnectionPurpose.OWNED_IO)
                return smbObservedIo(actual!!) {
                    actual!!.connect(); heldAncestors(actual!!, loc, b) { handles.add(it) }; b.metadata()
                    val f = open(actual!!, loc, true); handles.add(f)
                    ordinary(f, loc, b, frozen.source).also { file = f as File }
                }
            }
            private suspend fun <T> ownedAction(block:()->T):T=session?.let{it.owner.call{smbObservedIo(it.c,action=block)}}?:smbObservedIo(actual!!,action=block)
            override suspend fun readActual(buffer: ByteArray, length: Int): Int = ownedAction {
                val size = b.readRequest(minOf(length, 32768)); val n = file.read(buffer, position, 0, size)
                if (n != -1 && n !in 1..size) smbReject(FailureCode.IO, "Invalid owned SMB read count")
                if (n > 0) { b.data(n); position += n }; n
            }
            override suspend fun inspectAfter(): DirectoryEntry = ownedAction {
                val before = ordinary(file, loc, b, frozen.source, snapshot().readCalls > 0)
                b.metadata(); val current = open(actual!!, loc); handles.add(current)
                ordinary(current, loc, b, frozen.source, snapshot().readCalls > 0)
                before
            }
            override fun abortActual() { session?.opening?.requestClose()?:actual?.close() }
            override suspend fun closeActualAndJoin() {
                session?.let{retireCanonical(it.owner);handles.clear();return}
                actual?.let { retireSmb(it); handles.clear() }
                    ?: if (allocating) smbReject(FailureCode.AMBIGUOUS_OUTCOME, "Owned SMB construction remains retained") else Unit
            }
        }
        val holder=if(canonical)synchronized(lock){
            if(closed)return Outcome.Failed(Failure(FailureCode.DISCONNECTED,"SMB backend closed"))
            try{canonicalReads.requireCapacity()}catch(_:IllegalStateException){return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Actual SMB read custody capacity retained"))}
            val slot=when(val r=ownedIo.reserve(OwnedIoOperation.READ)){is Outcome.Success->r.value;is Outcome.Failed->return r}
            newHolder(slot).also{canonicalReads.register(slot,it)}
        }else{
            val slot=when(val r=ownedIo.reserve(OwnedIoOperation.READ)){is Outcome.Success->r.value;is Outcome.Failed->return r};newHolder(slot)
        }
        return holder.open(retain)
    }
    override suspend fun openCreateObserved(request: ObservedPathCreateRequest, retain: suspend (ObservedPathOutput) -> Unit) = smbObservedWriter(request, null, retain)
    override suspend fun openReplaceOwnedObserved(request: ObservedPathReplaceRequest, retain: suspend (ObservedPathOutput) -> Unit): Outcome<ObservedPathStreamWriter> =
        smbObservedWriter(ObservedPathCreateRequest(request.parent, request.source.expected.rawName, request.operationId, request.source.interpretation,
            request.maxDirectoryEntries, request.maxPayloadBytes, request.afterOwnDirectoryRead), request.source, retain)
    private suspend fun smbObservedWriter(request: ObservedPathCreateRequest, replacing: ObservedPathSource?, retain: suspend (ObservedPathOutput) -> Unit): Outcome<ObservedPathStreamWriter> = observedSmbOutcome {
        if (request.interpretation != observedKind) smbUnsupported("Explicit SMB non-reparse interpretation required")
        val p = observedLocation(request.parent.location); val loc = SmbNames.child(p, request.rawName); observedLocation(loc)
        replacing?.let { observedKind(it, observedKind); if (it.location != loc) smbReject(FailureCode.INVALID_INPUT, "Replacement differs from chosen parent/name") }
        val lease = newObservedLease(OwnedIoOperation.WRITER_PREFLIGHT, replacing, request.parent, loc, request.operationId)
        try {
            val original=if(replacing==null)CanonicalIoRequest(CanonicalIoKind.CREATE,p,rawName=request.rawName,creationKind=CreationKind.EMPTY_FILE,operationId=request.operationId)
                else CanonicalIoRequest(CanonicalIoKind.REPLACE,loc,expected=replacing.expected.evidence,operationId=request.operationId)
            val client=observedClient(loc,original,lease);val c=client.c
            client.run { preflightProducer ->
            client.io(preflightProducer) { if(!client.connected)c.connect() }
            val budget = ObservedRemoteBudget(observedLimits)
            val held = client.io(preflightProducer) { heldAncestors(c, loc, budget) { lease.track(it) } }
            val parentHandle = held.last()
            suspend fun checkParent(afterRead: Boolean, producer:CanonicalIoProducer?=preflightProducer): DirectoryEntry = client.io(producer) {
                budget.metadata(); entry(p, attrs(parentHandle)).also { smbObservedCheck(it, ObservedPathSource(p, request.parent.expected), afterRead) }
            }
            suspend fun checkFile(f: DiskEntry, source: ObservedPathSource? = null, producer:CanonicalIoProducer?=preflightProducer) = client.io(producer) { ordinary(f, loc, budget, source) }
            checkParent(request.afterOwnDirectoryRead)
            val names = client.io(preflightProducer) { observedNames(c, p, request.maxDirectoryEntries, budget) { lease.track(it) } }; checkParent(true)
            if (replacing == null && request.rawName in names) smbReject(FailureCode.CONFLICT, "SMB destination exists")
            suspend fun openFile(create: Boolean,producer:CanonicalIoProducer?=preflightProducer): File = client.io(producer) {
                budget.metadata()
                lease.track(c.share.openFile(SmbNames.parts(loc).joinToString("\\"), readAttrs + AccessMask.FILE_WRITE_DATA + AccessMask.FILE_READ_DATA,
                    setOf(FileAttributes.FILE_ATTRIBUTE_NORMAL), sharedRead, if (create) SMB2CreateDisposition.FILE_CREATE else SMB2CreateDisposition.FILE_OPEN,
                    noFollow + SMB2CreateOptions.FILE_NON_DIRECTORY_FILE))
            }
            var file: File? = if (replacing != null) openFile(false).also { checkFile(it, replacing) } else null
            val writer=object : RemoteObservedWriter() {
                override fun classify(error: Exception) = if (error is SftpIoException) error.failure else smbFailure(error, true)
                var started = false; var count = 0L
                val cap = minOf(request.maxPayloadBytes, observedLimits.maxPayloadBytes)
                override fun abortTransport() { c.close() }
                suspend fun start(producer:CanonicalIoProducer?) {
                    if (started) return
                    checkParent(true,producer)
                    if (replacing == null) {
                        file = openFile(true,producer); effectAcknowledged = true
                        producer?.returnedAddress(loc)
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { retain(ObservedPathOutput(id, request.operationId, loc, interpretation = observedKind)) }
                        checkFile(file!!,producer=producer)
                    } else {
                        checkFile(file!!, replacing,producer)
                        producer?.returnedAddress(loc)
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { retain(ObservedPathOutput(id, request.operationId, loc, replacing.expected, observedKind)) }
                        effectAcknowledged = true; client.io(producer,true) { budget.metadata(); file!!.setLength(0) }
                    }
                    started = true
                }
                override suspend fun writeOwned(buffer: ByteArray, offset: Int, length: Int) = client.run { producer ->
                    if (length.toLong() > cap - count) smbUnsupported("Original SMB upload cap exhausted")
                    start(producer); var n = 0
                    while (n < length) {
                        val part = minOf(length - n, 32768); budget.request(); budget.data(part)
                        if (client.io(producer,true) { file!!.write(buffer, count, offset + n, part) } != part.toLong()) smbReject(FailureCode.AMBIGUOUS_OUTCOME, "Observed SMB short write")
                        n += part; count += part
                    }
                }
                override suspend fun finishOwned(): ObservedPathMutationReceipt = client.run { producer ->
                    start(producer); client.io(producer,true) { budget.metadata(); file!!.flush() }
                    val final = checkFile(file!!,producer=producer)
                    client.io(producer,true) { file!!.close() }; file = null
                    // Held ancestry remains live through final namespace observation.
                    client.io(producer) { budget.metadata(); ordinary(lease.track(open(c, loc)), loc, budget, ObservedPathSource(loc, PathObservation.from(final), observedKind), true) }
                    val parentAfter = client.io(producer) { budget.metadata(); entry(p, attrs(parentHandle)) }
                    ObservedPathMutationReceipt(ObservedPathResult(ObservedPathSource(loc, PathObservation.from(final), observedKind), ObservedPathDirectory(p, PathObservation.from(parentAfter)),
                        listOf(ObservedPathCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_EFFECT, ObservedPathCheck.EXACT_PARENT_OBSERVATION, ObservedPathCheck.COMPLETE_BOUNDED_NAME_SCAN,
                            ObservedPathCheck.READ_ACCESS_TIME_MAY_CHANGE, ObservedPathCheck.SMB_NON_REPARSE_DISK_FILE_CHECKED, ObservedPathCheck.DIRECT_NON_ATOMIC_WRITE) +
                            if (replacing == null) listOf(ObservedPathCheck.OWNED_EXCLUSIVE_FILE_CREATE) else emptyList()))
                }
                override fun closedConfirmed(){if(canonical)synchronized(lock){canonicalWriters.remove(this)}}
                override suspend fun closeOwned() {
                    closeLease(lease); file = null
                }
            }
            if(canonical){val stop=synchronized(lock){canonicalWriters[writer]=Unit;closed};if(stop)writer.abort()}
            writer
            }
        } catch (failure: Throwable) {
            try { closeLease(lease) } catch (_: Throwable) { failure.addSuppressed(IllegalStateException("Owned SMB preflight retirement unconfirmed")) }
            throw failure
        }
    }
    override suspend fun renameObserved(source: ObservedPathSource, parent: ObservedPathDirectory, rawName: String, destination: ObservedPathDestinationExpectation,
        maxDirectoryEntries: Int, afterOwnDirectoryRead: Boolean, retain: suspend (Location) -> Unit) = observedSmbOutcome(true) {
        observedKind(source, observedKind)
        if (destination !is ObservedPathDestinationExpectation.Absent) smbUnsupported("SMB observed rename currently requires absent destination")
        val loc = observedLocation(source.location); val p = observedLocation(parent.location); observedParent(loc, p)
        val target = SmbNames.child(p, rawName)
        val lease = newObservedLease(OwnedIoOperation.OTHER, source, parent, target)
        var primary: Throwable? = null
        try {
            val client=observedClient(loc,CanonicalIoRequest(CanonicalIoKind.RENAME,loc,expected=source.expected.evidence,rawName=rawName),lease);val c=client.c
            client.run { producer -> c.io(true) {
                if(!client.connected)c.connect(); val b = ObservedRemoteBudget(observedLimits); val held = heldAncestors(c, loc, b) { lease.track(it) }
                b.metadata(); smbObservedCheck(entry(p, attrs(held.last())), ObservedPathSource(p, parent.expected), afterOwnDirectoryRead)
                val names = observedNames(c, p, maxDirectoryEntries, b) { lease.track(it) }
                b.metadata(); smbObservedCheck(entry(p, attrs(held.last())), ObservedPathSource(p, parent.expected), true)
                if (rawName in names) smbReject(FailureCode.CONFLICT, "SMB rename destination exists")
                b.metadata(); val f = lease.track(c.share.openFile(SmbNames.parts(loc).joinToString("\\"), readAttrs + AccessMask.DELETE, EnumSet.noneOf(FileAttributes::class.java), sharedRead,
                    SMB2CreateDisposition.FILE_OPEN, noFollow + SMB2CreateOptions.FILE_NON_DIRECTORY_FILE))
                ordinary(f, loc, b, source); b.metadata(); f.rename(SmbNames.parts(target).joinToString("\\"), false)
                producer?.returnedAddress(target)
                runBlocking(NonCancellable + c.ownedCallbackContext()) { retain(target) } // Actual acknowledgement retained BEFORE suspension/query/delivery.
                val final = ordinary(f, target, b); b.metadata(); val after = entry(p, attrs(held.last()))
                ObservedPathMutationReceipt(ObservedPathResult(ObservedPathSource(target, PathObservation.from(final), observedKind), ObservedPathDirectory(p, PathObservation.from(after)),
                    listOf(ObservedPathCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_EFFECT, ObservedPathCheck.EXACT_PARENT_OBSERVATION, ObservedPathCheck.COMPLETE_BOUNDED_NAME_SCAN,
                        ObservedPathCheck.READ_ACCESS_TIME_MAY_CHANGE, ObservedPathCheck.SMB_NON_REPARSE_DISK_FILE_CHECKED, ObservedPathCheck.RENAME_ACKNOWLEDGED)))
            } }
        } catch (error: Throwable) { primary = error; throw error }
        finally { try { closeLease(lease) } catch (close: Throwable) { if (primary == null) throw close else primary.addSuppressed(IllegalStateException("Owned SMB rename retirement unconfirmed")) } }
    }
    override suspend fun deleteObserved(source: ObservedPathSource, maxDirectoryEntries: Int) = observedSmbOutcome(true) {
        observedKind(source, observedKind); require(maxDirectoryEntries in 1..100_000)
        val loc = observedLocation(source.location)
        val lease = newObservedLease(OwnedIoOperation.OTHER, source)
        var primary: Throwable? = null
        try {
            val client=observedClient(loc,CanonicalIoRequest(CanonicalIoKind.DELETE,loc,expected=source.expected.evidence),lease);val c=client.c
            client.run { c.io(true) {
                if(!client.connected)c.connect(); val b = ObservedRemoteBudget(observedLimits); heldAncestors(c, loc, b) { lease.track(it) }
                b.metadata(); val f = lease.track(c.share.openFile(SmbNames.parts(loc).joinToString("\\"), readAttrs + AccessMask.DELETE, EnumSet.noneOf(FileAttributes::class.java), sharedRead,
                    SMB2CreateDisposition.FILE_OPEN, noFollow + SMB2CreateOptions.FILE_NON_DIRECTORY_FILE))
                ordinary(f, loc, b, source); b.metadata(); f.deleteOnClose(); f.close()
                try { b.metadata(); lease.track(open(c, loc)); smbReject(FailureCode.AMBIGUOUS_OUTCOME, "SMB deleted address still occupied") }
                catch (e: Exception) { if (smbFailure(e, false).code != FailureCode.NOT_FOUND) throw e }
                ObservedPathMutationReceipt(ObservedPathResult(null, null, listOf(ObservedPathCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_EFFECT,
                    ObservedPathCheck.SMB_NON_REPARSE_DISK_FILE_CHECKED, ObservedPathCheck.DELETE_ACKNOWLEDGED, ObservedPathCheck.POST_DELETE_ADDRESS_ABSENT)))
            } }
        } catch (error: Throwable) { primary = error; throw error }
        finally { try { closeLease(lease) } catch (close: Throwable) { if (primary == null) throw close else primary.addSuppressed(IllegalStateException("Owned SMB delete retirement unconfirmed")) } }
    }
    /** Stops this concrete issuer and joins SAME retained objects. Inspection/facts are
     * never retirement authority; unacknowledged effect records stay separately held. */
    suspend fun closeCanonicalAndJoin():Outcome<Unit>{
        if(!canonical)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Legacy SMB has no canonical global retirement contract"))
        val forbidden=canonicalIo.globalRetirementRefusal() // BEFORE mutex, NC or any all-owner join
        close();if(forbidden!=null)return Outcome.Failed(forbidden)
        return withContext(NonCancellable){canonicalClosing.withLock{
            for(actual in synchronized(lock){canonicalOwners.keys.toList()})when(val result=canonicalIo.retire(actual)){
                is Outcome.Failed->retainCanonicalCloseFailure(result.failure)
                is Outcome.Success->synchronized(lock){canonicalOwners.remove(actual);canonicalStages.entries.removeIf{it.value.session.owner===actual}}
            }
            // Keep settling independent originals even when another actual owner failed.
            for(actual in canonicalReads.originals())try{when(val result=actual.closeAndJoin()){
                is Outcome.Failed->retainCanonicalCloseFailure(result.failure)
                is Outcome.Success->Unit // SAME actual post-registry hook removed its index entry.
            }}catch(_:Throwable){retainCanonicalCloseFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual SMB read custody publication remains held"))}
            for(actual in synchronized(lock){canonicalWriters.keys.toList()})try{
                actual.closeAndJoin();synchronized(lock){canonicalWriters.remove(actual)}
            }catch(_:Throwable){retainCanonicalCloseFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual SMB writer closure remains held"))}
            for(actual in synchronized(lock){canonicalLeases.keys.toList()})try{closeLease(actual)}
                catch(_:Throwable){retainCanonicalCloseFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual SMB preflight closure remains held"))}
            synchronized(lock){canonicalCloseFailure}?.let{return@withLock Outcome.Failed(it)}
            val snapshot=when(val r=canonicalIo.inspectCanonicalIo(1000)){is Outcome.Success->r.value;is Outcome.Failed->return@withLock r}
            if(snapshot.truncated||snapshot.entries.isNotEmpty())return@withLock Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual SMB canonical owners remain held"))
            if(snapshot.effects.isNotEmpty())return@withLock Outcome.Failed(Failure(FailureCode.CONFLICT,"Canonical SMB effects await actual original job-issuer acknowledgement; local resources settled"))
            Outcome.Success(Unit)
        }}
    }
    override fun close() {
        if(canonical){
            val originals=synchronized(lock){closed=true;Triple(canonicalOwners.keys.toList(),canonicalReads.originals(),canonicalWriters.keys.toList())}
            originals.first.forEach{actual->signalCanonical{actual.signalClose()}};originals.second.forEach{actual->signalCanonical{actual.abort()}};originals.third.forEach{actual->signalCanonical{actual.abort()}}
            synchronized(lock){canonicalLeases.keys.toList()}.forEach{actual->signalCanonical{actual.abort()}};return
        }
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
