package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Complete original canonical call facts. These values grant no transport or cleanup authority. */
data class JobRemoteIoRequest(override val kind:String,override val location:Location.Remote,val expected:ObjectEvidence?=null,
    val offsetBytes:Long?=null,val rawName:String?=null,val creationKind:CreationKind?=null,
    val operationId:String?=null,val stage:StagedObject?=null,val resume:ResumePoint?=null):JobIoRequest{
    override val hasEffect:Boolean get()=kind in setOf("CREATE","STAGE","WRITE","REPLACE","RENAME","DELETE")
    override fun owned():JobRemoteIoRequest{
        require(kind in setOf("INSPECT","PROPERTIES","PROTECTION","PARENT","CAPABILITIES","LIST","READ","CREATE","STAGE","WRITE","RELEASE_STAGE","REFUSAL_VALIDATION","REPLACE","RENAME","DELETE"))
        var units=0
        fun text(v:String){require(v.length<=16384);units=Math.addExact(units,v.length);require(units<=262144)}
        fun address(v:Location):Location.Remote{require(v is Location.Remote&&v.endpoint==location.endpoint);text(v.endpoint.id.value);text(v.endpoint.host);v.endpoint.share?.let(::text);text(v.path.value);return v.copy(endpoint=v.endpoint.copy())}
        fun evidence(v:ObjectEvidence):ObjectEvidence{v.objectToken?.let(::text);v.revisionToken?.let(::text);listOf(v.sizeBytes,v.modified).forEach{if(it is Metadata.Synthetic)text(it.explanation)};return v.copy()}
        val loc=address(location)
        require((kind=="READ")== (offsetBytes!=null));require(offsetBytes==null||offsetBytes>=0)
        rawName?.let{require(it.isNotEmpty()&&it !in setOf(".","..")&&'\u0000' !in it);text(it)}
        require((kind=="CREATE")== (rawName!=null&&creationKind!=null))
        require(rawName==null||kind in setOf("CREATE","RENAME"));require(kind!="RENAME"||rawName!=null)
        require(creationKind==null||kind=="CREATE")
        require(expected==null||kind in setOf("READ","REFUSAL_VALIDATION","REPLACE","RENAME","DELETE"))
        require((kind in setOf("WRITE","RELEASE_STAGE"))==(stage!=null));require(resume==null||kind=="WRITE")
        require(kind !in setOf("STAGE","WRITE","RELEASE_STAGE","REPLACE")||operationId!=null)
        require(operationId==null||kind in setOf("STAGE","WRITE","RELEASE_STAGE","REPLACE","CREATE"))
        operationId?.let{require(it.isNotBlank());text(it)}
        val originalStage=stage?.let{require(it.operationId==operationId&&it.location==location);text(it.backendId);text(it.operationId);it.copy(location=address(it.location),initialEvidence=evidence(it.initialEvidence))}
        return copy(location=loc,expected=expected?.let(::evidence),stage=originalStage,
            resume=resume?.let{it.copy(expected=evidence(it.expected),prefixSha256=it.prefixSha256.copy())})
    }
}
/** Durable metadata only; reconstruction cannot recreate any of the live classes below. */
data class JobRemoteEffectRecord(val unit:String,val job:JobId,val item:ItemId,val entry:String,
    val backendId:String,val transportOwner:String,val request:JobRemoteIoRequest,
    val returnedAddress:Location.Remote?,val localRetirementConfirmed:Boolean,val executionScopeJoined:Boolean){
    fun owned():JobRemoteEffectRecord{
        for(v in listOf(unit,job.value,item.value,entry,backendId,transportOwner))require(v.length in 1..128)
        val original=request.owned();require(original.hasEffect)
        val address=returnedAddress?.let{JobRemoteIoRequest("INSPECT",it).owned().location}
        // A foreign returned address is retained as facts, never followed as an IO target.
        return copy(request=original,returnedAddress=address)
    }
}

/** Final concrete native-journal continuity. Only the engine holds actualOwner. The App
 * registers its exact backend cohort through the retained actual session before wake.
 * This is NOT the private graph seal or permission to mutate any target. */
class JobEffectSession private constructor(private val member:PrivateIoMember,private val binding:PrivateIoStoreBinding,
    private val store:Any,private val actualOwner:Any){
    private val monitor=Any()
    private val members=IdentityHashMap<StorageBackend,JobEffectBackendMember>()
    private val units=IdentityHashMap<Any,JobEffectUse>()
    private val issuers=IdentityHashMap<JobEffectBackendIssuer,Any>()
    private var ready=false;private var closed=false;private var failed=false
    companion object{
        fun open(member:PrivateIoMember,binding:PrivateIoStoreBinding,actualJournalStore:Any,actualOwner:Any,
            retain:(JobEffectSession)->Unit):JobEffectSession{
            val actual=JobEffectSession(member,binding,actualJournalStore,actualOwner)
            retain(actual) // Before native binding metadata validation.
            try{actual.validateBinding();return actual}catch(error:Throwable){synchronized(actual.monitor){actual.failed=true};throw error}
        }
    }
    private fun validateBinding(){binding.requireMember(member);member.gate.validateStoreBinding(binding,store)}
    fun registerBackend(actualBackend:StorageBackend):JobEffectBackendMember{
        validateBinding() // No native calls under this session's monitor.
        return synchronized(monitor){
            check(!ready&&!closed&&!failed);check(!members.containsKey(actualBackend)&&members.size<16)
            JobEffectBackendMember(this,actualBackend).also{members[actualBackend]=it}
        }
    }
    /** Root reserves the concrete issuer BEFORE start; future delegates require this
     * SAME original Root/RuntimeRemotes reference. No forwarder/name substitution. */
    fun reserveBackendIssuer(actualRootIssuer:Any):JobEffectBackendIssuer = synchronized(monitor){
        check(!ready&&!closed&&!failed&&issuers.size<8)
        check(issuers.values.none{it===actualRootIssuer})
        JobEffectBackendIssuer(this,actualRootIssuer).also{issuers[it]=actualRootIssuer}
    }
    internal fun registerDelegate(issuer:JobEffectBackendIssuer,root:Any,backend:StorageBackend):JobEffectBackendMember{
        synchronized(monitor){require(issuers[issuer]===root);check(!closed&&!failed)}
        validateBinding() // Root calls outside Holder/backend/registry monitors, before client IO.
        return synchronized(monitor){
            require(issuers[issuer]===root);check(!closed&&!failed&&members.size<64&&!members.containsKey(backend))
            JobEffectBackendMember(this,backend).also{members[backend]=it}
        }
    }
    internal fun retireDelegate(issuer:JobEffectBackendIssuer,root:Any,backend:StorageBackend,member:JobEffectBackendMember):Outcome<Unit> = synchronized(monitor){
        require(issuers[issuer]===root&&members[backend]===member)
        if(units.values.any{use->use.entries.keys.any{it.member===member}})
            return@synchronized Outcome.Failed(Failure(FailureCode.CONFLICT,"Original job IO/effect metadata still references this backend"))
        members.remove(backend);Outcome.Success(Unit) // Metadata only; Root first requires actual concrete transport retirement.
    }
    /** Engine-private post-App-binding step, never a caller supplied coverage Boolean. */
    fun start(actualOwner:Any){require(actualOwner===this.actualOwner);validateBinding();synchronized(monitor){check(!closed&&!failed&&!ready);ready=true}}
    suspend fun begin(actualOwner:Any,executionTicket:Any,job:JobId,item:ItemId,actualScope:Job):JobEffectUse{
        require(actualOwner===this.actualOwner&&currentCoroutineContext()[Job]===actualScope)
        validateBinding()
        return synchronized(monitor){
            check(ready&&!closed&&!failed&&units.size<32&&!units.containsKey(executionTicket))
            JobEffectUse(this,executionTicket,job,item,actualScope).also{units[executionTicket]=it}
        }
    }
    internal fun member(actual:JobEffectBackendMember,backend:StorageBackend)=synchronized(monitor){
        check(!closed&&!failed&&members[backend]===actual&&actual.backend===backend)
    }
    internal fun register(use:JobEffectUse,actual:JobEffectBackendMember,slot:OwnedIoRegistry.Slot,request:JobIoRequest,
        acknowledgement:()->Unit):JobEffectEntry{
        val frozen=request.owned();require(checkNotNull(actual.registry).containsActual(slot))
        return synchronized(monitor){
            check(!closed&&!failed&&ready&&units[use.ticket]===use&&!use.sealed)
            check(members[actual.backend]===actual&&use.entries.size<64)
            JobEffectEntry(this,use,actual,slot,frozen,acknowledgement).also{use.entries[it]=it}
        }
    }
    internal fun returned(entry:JobEffectEntry,address:Location){
        val frozen=if(entry.request is JobRemoteIoRequest&&address is Location.Remote)
            JobRemoteIoRequest("INSPECT",address).owned().location else ownedIoReturnedAddress(address)
        synchronized(monitor){check(!closed&&entry.use.entries[entry]===entry);check(entry.returned==null||entry.returned==frozen);entry.returned=frozen}
    }
    internal fun locallyRetired(entry:JobEffectEntry,receipt:OwnedIoRegistry.ClosedSlotReceipt){synchronized(monitor){
        require(receipt.registry===entry.registry&&receipt.slot===entry.slot)
        check(!closed&&entry.use.entries[entry]===entry)
        entry.localRetired=true // Called only by SAME canonical owner after typed actual closure.
        if(!entry.request.hasEffect)entry.use.entries.remove(entry)
    }}
    /** Exact actual execution scope must have joined. persist must be the engine's original
     * full-image native journal save; no callback or snapshot can substitute for that source. */
    suspend fun publish(actualOwner:Any,use:JobEffectUse,actualScope:Job,
        persist:suspend(List<JobRemoteEffectRecord>)->Unit):Outcome<Unit> =
        publishIo(actualOwner,use,actualScope){records->persist(Collections.unmodifiableList(records.map{it.remoteOnly()}))}
    suspend fun publishIo(actualOwner:Any,use:JobEffectUse,actualScope:Job,
        persist:suspend(List<JobIoEffectRecord>)->Unit):Outcome<Unit>{
        require(actualOwner===this.actualOwner)
        val records=synchronized(monitor){
            check(!closed&&!failed&&units[use.ticket]===use&&use.scope===actualScope&&actualScope.isCompleted&&!use.publishing)
            use.sealed=true;use.publishing=true
            use.entries.keys.filter{it.request.hasEffect}.map{it.record()}.let{Collections.unmodifiableList(it)}
        }
        try{persist(records)}catch(primary:Throwable){synchronized(monitor){failed=true};throw primary}
        val entries=synchronized(monitor){
            if(use.entries.keys.any{!it.localRetired}){use.publishing=false;return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original transport retirement remains unconfirmed; effect metadata held"))}
            use.entries.keys.toList()
        }
        // Metadata ownership moves only AFTER the original full-image save returned ACK.
        // Trusted backend callbacks run outside the journal/session/registry monitors.
        var callbackFailure:Throwable?=null
        for(entry in entries)try{entry.acknowledgement()}catch(primary:Throwable){
            if(callbackFailure==null)callbackFailure=primary else if(callbackFailure!==primary)callbackFailure.addSuppressed(primary)
        }
        callbackFailure?.let{primary->synchronized(monitor){failed=true};throw primary}
        synchronized(monitor){check(units[use.ticket]===use);use.entries.clear();units.remove(use.ticket);use.publishing=false;use.published=true}
        return Outcome.Success(Unit)
    }
    fun close(actualOwner:Any):Outcome<Unit>{
        require(actualOwner===this.actualOwner)
        return synchronized(monitor){
            if(failed)return@synchronized Outcome.Failed(Failure(FailureCode.IO,"Original effect publication is unconfirmed"))
            if(units.isNotEmpty())return@synchronized Outcome.Failed(Failure(FailureCode.CONFLICT,"Original effect execution references remain held"))
            closed=true;Outcome.Success(Unit)
        }
    }
}
class JobEffectUse internal constructor(internal val session:JobEffectSession,internal val ticket:Any,
    internal val job:JobId,internal val item:ItemId,internal val scope:Job):AbstractCoroutineContextElement(Key){
    companion object Key:CoroutineContext.Key<JobEffectUse>
    internal val unit=UUID.randomUUID().toString()
    internal val entries=IdentityHashMap<JobEffectEntry,JobEffectEntry>()
    @Volatile internal var sealed=false;internal var publishing=false;internal var published=false
    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun accepts(caller:Job?):Boolean{
        var actual=caller;var depth=0
        while(actual!=null&&actual!==scope&&depth++<64)actual=actual.parent
        return actual===scope&&!sealed
    }
}
/** A final Root-issued child factory; no public interface, endpoint equality or facts
 * can mint a member for a lazy delegate. Retirement removes metadata membership only. */
class JobEffectBackendIssuer internal constructor(private val session:JobEffectSession,private val root:Any){
    fun register(actualRootIssuer:Any,actualBackend:StorageBackend):JobEffectBackendMember{
        require(actualRootIssuer===root);return session.registerDelegate(this,root,actualBackend)
    }
    fun retireMetadata(actualRootIssuer:Any,actualBackend:StorageBackend,member:JobEffectBackendMember):Outcome<Unit>{
        require(actualRootIssuer===root);return session.retireDelegate(this,root,actualBackend,member)
    }
}
class JobEffectBackendMember internal constructor(private val session:JobEffectSession,internal val backend:StorageBackend){
    @Volatile internal var registry:OwnedIoRegistry?=null;private set
    fun bindRegistry(actualBackend:StorageBackend,actualRegistry:OwnedIoRegistry){
        session.member(this,actualBackend)
        synchronized(this){check(registry==null);registry=actualRegistry}
    }
    fun belongsTo(actualBackend:StorageBackend)=backend===actualBackend
    suspend fun capture(actualBackend:StorageBackend):Outcome<CapturedJobEffectUse?>{
        if(backend!==actualBackend)return Outcome.Failed(Failure(FailureCode.CHANGED,"Foreign actual backend effect member"))
        session.member(this,actualBackend)
        val context=currentCoroutineContext()
        context[ForwardedJobEffectUse]?.let{forwarded->
            if(forwarded.actual.member!==this||forwarded.actual.use.sealed)
                return Outcome.Failed(Failure(FailureCode.CHANGED,"Foreign or sealed original forwarded job use"))
            return Outcome.Success(forwarded.actual)
        }
        val use=context[JobEffectUse]?:return Outcome.Success(null)
        if(use.session!==session||!use.accepts(context[Job]))return Outcome.Failed(Failure(FailureCode.CHANGED,"Copied effect context is outside the original actual execution scope"))
        return Outcome.Success(CapturedJobEffectUse(session,use,this))
    }
}
/** Private source passes this explicitly into independent producer fields. It is never
 * automatically copied with positive coroutine context or exposed in inspection. */
private class ForwardedJobEffectUse(val actual:CapturedJobEffectUse):AbstractCoroutineContextElement(Key){
    companion object Key:CoroutineContext.Key<ForwardedJobEffectUse>
}
class CapturedJobEffectUse internal constructor(private val session:JobEffectSession,internal val use:JobEffectUse,
    internal val member:JobEffectBackendMember,private val forwardedAcknowledgements:List<()->Unit> = emptyList(),
    private val forwardedReservations:List<()->Unit> = emptyList()){
    fun belongsTo(actualSession:JobEffectSession)=session===actualSession
    /** Root captures before its independent task switch, then explicitly carries this exact
     * per-backend reference around ONLY that delegated call. Producers still copy negatives. */
    suspend fun <T> call(actualBackend:StorageBackend,action:suspend()->T):T{
        require(member.backend===actualBackend&&!use.sealed)
        session.member(member,actualBackend)
        return withContext(ForwardedJobEffectUse(this)){action()}
    }
    suspend fun <T> call(actualBackend:StorageBackend,onEffectMetadataAcknowledged:()->Unit,action:suspend()->T):T{
        require(member.backend===actualBackend&&!use.sealed&&forwardedAcknowledgements.size<8)
        session.member(member,actualBackend)
        val call=CapturedJobEffectUse(session,use,member,forwardedAcknowledgements+onEffectMetadataAcknowledged,forwardedReservations)
        return withContext(ForwardedJobEffectUse(call)){action()}
    }
    suspend fun <T> call(actualBackend:StorageBackend,onEffectReserved:()->Unit,
        onEffectMetadataAcknowledged:()->Unit,action:suspend()->T):T{
        require(member.backend===actualBackend&&!use.sealed&&forwardedAcknowledgements.size<8&&forwardedReservations.size<8)
        session.member(member,actualBackend)
        val call=CapturedJobEffectUse(session,use,member,forwardedAcknowledgements+onEffectMetadataAcknowledged,
            forwardedReservations+onEffectReserved)
        return withContext(ForwardedJobEffectUse(call)){action()}
    }
    fun reserve(actualBackend:StorageBackend,actualSlot:OwnedIoRegistry.Slot,request:JobIoRequest,
        onMetadataAcknowledged:()->Unit):JobEffectEntry = reserve(actualBackend,actualSlot,request,onMetadataAcknowledged,{})
    fun reserve(actualBackend:StorageBackend,actualSlot:OwnedIoRegistry.Slot,request:JobIoRequest,
        onMetadataAcknowledged:()->Unit,retainActualEntry:(JobEffectEntry)->Unit):JobEffectEntry{
        require(member.backend===actualBackend)
        val callbacks=listOf(onMetadataAcknowledged)+if(request.hasEffect)forwardedAcknowledgements else emptyList()
        val entry=session.register(use,member,actualSlot,request){
            var failure:Throwable?=null
            for(callback in callbacks)try{callback()}catch(error:Throwable){if(failure==null)failure=error else if(failure!==error)failure.addSuppressed(error)}
            failure?.let{throw it}
        }
        retainActualEntry(entry) // Actual owner captures it BEFORE Root reservation hook can throw.
        if(request.hasEffect)for(callback in forwardedReservations)callback() // Outside Session monitor, before producer allocation.
        return entry
    }
}
class JobEffectEntry internal constructor(private val session:JobEffectSession,internal val use:JobEffectUse,
    internal val member:JobEffectBackendMember,internal val slot:OwnedIoRegistry.Slot,internal val request:JobIoRequest,
    internal val acknowledgement:()->Unit){
    internal val registry=checkNotNull(member.registry)
    private val id=UUID.randomUUID().toString()
    internal var localRetired=false;internal var returned:Location?=null
    fun returnedAddress(actual:Location)=session.returned(this,actual)
    fun localRetirementConfirmed(receipt:OwnedIoRegistry.ClosedSlotReceipt)=session.locallyRetired(this,receipt)
    internal fun record()=JobIoEffectRecord(use.unit,use.job,use.item,id,member.backend.id,slot.id.value,request,returned,localRetired,true).owned()
}
