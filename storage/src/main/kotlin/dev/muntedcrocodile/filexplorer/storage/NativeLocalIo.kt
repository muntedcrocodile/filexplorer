package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Actual gate-backed primitives, NOT a graph seal or selected product backend. No
 * path IO at construction; original App cohort selection is a separate gate. */
class NativeLocalIo private constructor(internal val gate:PrivateIoGate,internal val context:LocalStrictEvidenceContext,
    internal val reads:OwnedIoRegistry):OwnedIoInspection{
    internal val stages=NativeLocalStages(this)
    private val operations=IdentityHashMap<NativeLocalOpening,Unit>()
    private val readers=IdentityHashMap<RegisteredLocalStrict,Unit>()
    private val privateReaders=IdentityHashMap<OwnedStrictRead,Unit>()
    private var stopped=false
    private var active=false
    private var retirementFailure:Failure?=null
    private var factoryBackend:StorageBackend?=null
    private var effectMember:JobEffectBackendMember?=null
    private var effectBindingAttempted=false
    private var admitted=false
    internal fun factoryBackend(actual:StorageBackend)=synchronized(gate.monitor){check(factoryBackend==null&&!admitted);factoryBackend=actual}
    internal fun requireFactoryBackend(actual:StorageBackend)=synchronized(gate.monitor){require(factoryBackend===actual)}
    /** SAME factory-returned delegate/member, before first admission. No facts or
     * public interface can register a replacement delegate for this original IO. */
    fun bindBackendEffects(actualBackend:StorageBackend,member:JobEffectBackendMember){
        synchronized(gate.monitor){check(active&&!stopped&&!admitted&&!effectBindingAttempted);require(factoryBackend===actualBackend);effectBindingAttempted=true}
        // Session/registry callouts deliberately outside gate/backend monitors.
        member.bindRegistry(actualBackend,reads)
        synchronized(gate.monitor){check(!stopped&&!admitted);effectMember=member}
    }
    internal suspend fun captureEffect(actualBackend:StorageBackend):Outcome<CapturedJobEffectUse?>{
        val member=synchronized(gate.monitor){
            require(factoryBackend===actualBackend)
            effectMember?:return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original Native Local effect binding unavailable"))
        }
        return member.capture(actualBackend)
    }
    companion object{
        fun create(gate:PrivateIoGate,context:LocalStrictEvidenceContext,retain:(NativeLocalIo)->Unit):NativeLocalIo{
            return createWithRegistry(gate,context,OwnedIoRegistry("android-local-v1"),retain)
        }
        internal fun createWithRegistry(gate:PrivateIoGate,context:LocalStrictEvidenceContext,reads:OwnedIoRegistry,retain:(NativeLocalIo)->Unit):NativeLocalIo{
            val actual=NativeLocalIo(gate,context,reads);retain(actual)
            synchronized(gate.monitor){check(!actual.stopped);gate.retainNativeLocal(actual,context);actual.active=true};return actual
        }
    }
    internal fun reserveOpening(operation:OwnedIoOperation=OwnedIoOperation.OTHER):Outcome<OwnedIoRegistry.Slot> = synchronized(gate.monitor){
        if(!active||stopped||(effectBindingAttempted&&effectMember==null))return unavailable()
        try{gate.requireEvidence(context)}catch(_:IllegalStateException){return unavailable()}
        admitted=true
        reads.reserve(operation)
    }
    internal fun attach(actual:NativeLocalOpening,slot:OwnedIoRegistry.Slot,location:Location.Local)=synchronized(gate.monitor){
        gate.requireEvidence(context);check(active&&!stopped&&operations.size<64);operations[actual]=Unit
        reads.attach(slot){actual.custody(slot,location)}
    }
    internal fun retireSlot(slot:OwnedIoRegistry.Slot)=reads.closed(slot)
    internal fun retireSlotWithReceipt(slot:OwnedIoRegistry.Slot)=reads.closedWithReceipt(slot)
    internal fun retire(actual:NativeLocalOpening)=synchronized(gate.monitor){check(operations.remove(actual)!=null)}
    suspend fun openRead(location:Location.Local,expected:ObjectEvidence?,offsetBytes:Long,bounds:NativeLocalReadBounds,
        retain:(NativeLocalReader)->Unit):Outcome<Unit> = openReadOwned(location,expected,offsetBytes,bounds,retain)
    internal suspend fun openReadOwned(location:Location.Local,expected:ObjectEvidence?,offsetBytes:Long,bounds:NativeLocalReadBounds,
        retain:(NativeLocalReader)->Unit,beforeAcquire:()->Unit={},closeActual:(Long)->Int=NativePrivateIo::closeSlot0):Outcome<Unit>{
        require(offsetBytes>=0);val bytes=userPathBytes(location.navigationPath.value);val frozen=expected?.copy();val limits=bounds.copy()
        if(limits.maxObservedBytes==0L)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Native read cap zero; no acquisition"))
        val slot=when(val r=reserveOpening(OwnedIoOperation.READ)){is Outcome.Success->r.value;is Outcome.Failed->return r}
        val owner=NativeLocalReader(this,slot,location,frozen,offsetBytes,limits,closeActual)
        try{retain(owner);owner.acquire(bytes,beforeAcquire);return Outcome.Success(Unit)}catch(primary:Throwable){return owner.failed(primary)}
    }
    suspend fun inspect(location:Location.Local,retain:(NativeLocalOpening)->Unit):Outcome<DirectoryEntry> = inspectOwned(location,retain)
    internal suspend fun readSupported(location:Location.Local):Outcome<Boolean>{
        val bytes=userPathBytes(location.navigationPath.value)
        val slot=when(val r=reserveOpening()){is Outcome.Success->r.value;is Outcome.Failed->return r}
        val owner=NativeLocalOpening(this,slot,location)
        try{val supported=owner.perform{val r=owner.resource();nativeResult(NativePrivateIo.userMetadata0(r.token,bytes));NativePrivateIo.userReadPolicy0(r.token)==0}
            return when(val closed=owner.closeAndJoin()){is Outcome.Success->Outcome.Success(supported);is Outcome.Failed->closed}
        }catch(primary:Throwable){return owner.failed(primary)}
    }
    internal suspend fun inspectOwned(location:Location.Local,retain:(NativeLocalOpening)->Unit,beforeMetadata:()->Unit={},closeActual:(Long)->Int=NativePrivateIo::closeSlot0):Outcome<DirectoryEntry>{
        val bytes=userPathBytes(location.navigationPath.value) // before dispatch/holder; no FS
        val slot=when(val r=reserveOpening()){is Outcome.Success->r.value;is Outcome.Failed->return r}
        val owner=NativeLocalOpening(this,slot,location,closeActual)
        try{
            retain(owner)
            val result=owner.perform{
                val r=owner.resource();beforeMetadata();nativeResult(NativePrivateIo.userMetadata0(r.token,bytes))
                userEntry(location,r,context).also{owner.observed=it}
            }
            return when(val closed=owner.closeAndJoin()){is Outcome.Success->Outcome.Success(result);is Outcome.Failed->closed}
        }catch(primary:Throwable){return owner.failed(primary)}
    }
    suspend fun openDirectory(location:Location.Local,bounds:NativeLocalDirectoryBounds,retain:(NativeLocalDirectory)->Unit):Outcome<Unit>{
        val bytes=userPathBytes(location.navigationPath.value);val frozen=bounds.copy()
        val slot=when(val r=reserveOpening()){is Outcome.Success->r.value;is Outcome.Failed->return r}
        val owner=NativeLocalDirectory(this,slot,location,frozen)
        try{retain(owner);owner.acquire(bytes);return Outcome.Success(Unit)}catch(primary:Throwable){return owner.failed(primary)}
    }
    suspend fun openStrict(request:StrictReadRequest,retain:(OwnedStrictRead)->Unit):Outcome<Unit>{
        val frozen=request.owned()
        if(frozen.maxObservedBytes==0L||frozen.offsetBytes!=0L||frozen.source.location !is Location.Local)
            return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Native Local strict bounds unavailable"))
        userPathBytes((frozen.source.location as Location.Local).navigationPath.value)
        val owner=synchronized(gate.monitor){
            if(!active||stopped||(effectBindingAttempted&&effectMember==null))return unavailable()
            try{gate.requireEvidence(context)}catch(_:IllegalStateException){return unavailable()}
            admitted=true
            if(readers.size>=32)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Actual Local reader custody capacity retained"))
            val slot=when(val r=reads.reserve(OwnedIoOperation.READ)){is Outcome.Success->r.value;is Outcome.Failed->return r}
            RegisteredLocalStrict(this,LocalStrictReadOwner(frozen,context,"android-local-v1",reads,slot)).also{readers[it]=Unit}
        }
        return try{owner.actual.open{retain(owner)}}finally{
            // Typed actual closure, NEVER snapshot.CLOSED as settlement authority.
            if(owner.snapshot().state in setOf(StrictReadState.CLOSED,StrictReadState.CLOSE_FAILED))settleRead(owner)
        }
    }
    suspend fun settleRead(actual:OwnedStrictRead):Outcome<Unit>{
        require(actual is RegisteredLocalStrict && actual.issuer===this)
        return actual.closeAndJoin()
    }
    internal suspend fun readPrivate(routes:LocalPrivateReadRouter,request:StrictReadRequest,admission:PrivateReadAdmission,
        retain:(OwnedStrictRead)->Unit):Outcome<Unit>{
        val frozen=request.owned()
        if(frozen.maxObservedBytes==0L||frozen.offsetBytes!=0L||frozen.source.location !is Location.Local)
            return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Native private strict bounds unavailable"))
        synchronized(gate.monitor){
            if(!active||stopped||(effectBindingAttempted&&effectMember==null))return unavailable()
            try{gate.requireEvidence(context)}catch(_:IllegalStateException){return unavailable()}
            admitted=true
            require(routes.gate===gate&&routes.context===context)
        }
        // CLOSED is only a hint to ask the SAME actual issuer for typed settlement.
        for(actual in synchronized(gate.monitor){privateReaders.keys.toList()}){
            if(actual.snapshot().state==StrictReadState.CLOSED && actual.closeAndJoin() is Outcome.Success)
                synchronized(gate.monitor){privateReaders.remove(actual)}
        }
        return routes.read(frozen,admission,reads){actual->
            synchronized(gate.monitor){
                // Atomic with root's stop+snapshot. A late callback refuses BEFORE
                // the actual backend begins metadata/acquisition; issuer still owns it.
                if(stopped)throw CancellationException("Original Local issuer is shutting down")
                check(privateReaders.size<32);privateReaders[actual]=Unit
            }
            retain(actual) // Preserve SAME actual holder for producer settlement.
        }
    }
    private class RegisteredLocalStrict(val issuer:NativeLocalIo,val actual:LocalStrictReadOwner):OwnedStrictRead by actual{
        private var acknowledgement:Outcome<Unit>?=null
        override suspend fun closeAndJoin():Outcome<Unit>{
            // Actual owner checks self/child ancestry BEFORE its own NC/mutex. No
            // wrapper mutex may make that check wait for the very task it joins.
            val closed=actual.closeAndJoin()
            if(closed is Outcome.Success)return synchronized(issuer.gate.monitor){
                acknowledgement?:closed.also{check(issuer.readers.remove(this)!=null);acknowledgement=it}
            }
            return closed
        }
    }
    override fun inspectOwnedIo(limit:Int)=reads.inspectOwnedIo(limit)
    fun inspectStageNamespaces(limit:Int=32):List<NativeLocalStageNamespaceSnapshot> = stages.inspect(limit)
    private fun <T> unavailable():Outcome<T> = Outcome.Failed(Failure(FailureCode.DISCONNECTED,"Original Native Local issuer is unavailable"))
    fun inspectOpenings(limit:Int=32):List<NativeLocalOpeningSnapshot> = synchronized(gate.monitor){
        require(limit in 1..64);Collections.unmodifiableList(operations.keys.take(limit).map{it.snapshot()})
    }
    internal fun onThread():Boolean=synchronized(gate.monitor){operations.keys.any{it.onThread()}}
    suspend fun closeAndJoin():Outcome<Unit>{
        if(currentCoroutineContext().fold(false){v,e->v||e is NegativeRetirementContext}||
            synchronized(gate.monitor){operations.keys.any{it.onThread()}})
            return Outcome.Failed(Failure(FailureCode.IO,"Cannot retire Local issuer from its owned operation"))
        return withContext(NonCancellable+Dispatchers.IO){
            val selected=synchronized(gate.monitor){stopped=true;Triple(operations.keys.toList(),readers.keys.toList(),privateReaders.keys.toList())}
            selected.first.forEach{it.abort()};selected.second.forEach{it.abort()};selected.third.forEach{it.abort()}
            var failed=false
            for(actual in selected.first)if(actual.closeAndJoin() is Outcome.Failed)failed=true
            for(actual in selected.second)if(settleRead(actual) is Outcome.Failed)failed=true
            for(actual in selected.third){if(actual.closeAndJoin() is Outcome.Failed)failed=true else synchronized(gate.monitor){privateReaders.remove(actual)}}
            // Negative consistency guard AFTER actual owners/tasks/resources joined;
            // an empty index is never itself proof of resource/consumer settlement.
            when(val index=reads.inspectOwnedIo(100)){
                is Outcome.Failed->failed=true
                is Outcome.Success->if(index.value.truncated||index.value.entries.isNotEmpty())failed=true
            }
            if(stages.hasRetainedNamespace())failed=true
            synchronized(gate.monitor){
                if(failed && retirementFailure==null)retirementFailure=Failure(FailureCode.IO,"Actual Local work, closure or index publication retained")
                retirementFailure?.let{Outcome.Failed(it)}?:Outcome.Success(Unit)
            }
        }
    }
}

data class NativeLocalOpeningSnapshot(val closed:Boolean,val failed:Boolean,val observed:DirectoryEntry?)
/** Issuer retains actual holder BEFORE task/resource allocation. Every operation
 * uses captured work and private buffers; root retirement joins that SAME work. */
open class NativeLocalOpening internal constructor(internal val issuer:NativeLocalIo,
    protected val slot:OwnedIoRegistry.Slot,location:Location.Local,
    private val closeActual:(Long)->Int=NativePrivateIo::closeSlot0,
    private val retirementGate:suspend()->Outcome<Unit> = {Outcome.Success(Unit)}){
    private val lock=Any();private val calls=Mutex();private val closure=Mutex()
    private val resources=ArrayList<PrivateIoResource>()
    private var scopeJob:CompletableJob?=null;private var scope:CoroutineScope?=null;private var task:Deferred<*>?=null
    @Volatile private var thread:Thread?=null
    @Volatile private var stopped=false
    @Volatile private var closed=false
    @Volatile private var failure:Failure?=null
    @Volatile private var cleanupFailure:Failure?=null
    @Volatile internal var observed:DirectoryEntry?=null
    private class Marker(val owner:NativeLocalOpening):AbstractCoroutineContextElement(Key),NegativeRetirementContext{companion object Key:CoroutineContext.Key<Marker>}
    init{issuer.attach(this,slot,location)}
    fun snapshot()=NativeLocalOpeningSnapshot(closed,failure!=null,observed)
    internal fun custody(slot:OwnedIoRegistry.Slot,location:Location.Local)=OwnedIoCustodyFact(slot.id,"android-local-v1",slot.operation,
        null,null,null,null,location,when{
            cleanupFailure!=null->ObservedReadState.CLOSE_FAILED
            closed->ObservedReadState.CLOSED
            stopped->ObservedReadState.CLOSING
            observed!=null->ObservedReadState.OPEN
            else->ObservedReadState.OPENING
        },cleanupFailure)
    internal fun onThread()=thread===Thread.currentThread()
    internal suspend fun <T> perform(action:()->T):T = calls.withLock{
        val negative=currentCoroutineContext().negativeRetirementContext()
        val actual=synchronized(lock){
            check(!stopped&&failure==null)
            if(scope==null){val job=SupervisorJob();scopeJob=job;scope=CoroutineScope(job+Dispatchers.IO)}
            scope!!.async(negative+Marker(this),start=CoroutineStart.LAZY){
                thread=Thread.currentThread()
                try{currentCoroutineContext().ensureActive();check(!stopped);action()}finally{thread=null}
            }.also{task=it}
        }
        try{actual.start();val value=actual.await();currentCoroutineContext().ensureActive();value}
        catch(primary:Throwable){failure=Failure(FailureCode.IO,"Local operation unconfirmed; no replay");abort();throw primary}
        finally{withContext(NonCancellable){actual.join()};synchronized(lock){if(task===actual)task=null}}
    }
    internal fun resource():PrivateIoResource{
        check(onThread()&&!stopped)
        val r=PrivateIoResource(issuer.gate,closeActual=closeActual)
        synchronized(lock){check(resources.size<3);resources+=r} // BEFORE Native slot allocation
        issuer.gate.reserve(r);return r
    }
    internal fun retire(r:PrivateIoResource){
        if(r.closeNow() is Outcome.Failed){failure=Failure(FailureCode.IO,"Local descriptor closure unconfirmed");error("Local close retained")}
        synchronized(lock){check(resources.remove(r))}
    }
    internal fun current(location:Location.Local,expected:DirectoryEntry,held:PrivateIoResource){
        val r=resource()
        try{nativeResult(NativePrivateIo.userMetadata0(r.token,userPathBytes(location.navigationPath.value)))
            val now=userEntry(location,r,issuer.context)
            nativeResult(NativePrivateIo.userSame0(held.token,r.token))
            if(now.evidence!=expected.evidence || now.metadata.copy(accessed=unknown())!=expected.metadata.copy(accessed=unknown()))
                throw StorageFailure(Failure(FailureCode.CHANGED,"Original Local path observation changed"))
        }finally{retire(r)}
    }
    fun abort(){synchronized(lock){stopped=true;scopeJob?.cancel()}}
    protected open fun physicalRetired(receipt:OwnedIoRegistry.ClosedSlotReceipt){}
    suspend fun closeAndJoin():Outcome<Unit>{
        if(onThread()||currentCoroutineContext().fold(false){v,e->v||e is NegativeRetirementContext})
            return Outcome.Failed(Failure(FailureCode.IO,"Cannot join Local operation from itself"))
        when(val gate=retirementGate()){is Outcome.Failed->return gate;is Outcome.Success->Unit}
        return withContext(NonCancellable+Dispatchers.IO){closure.withLock{
            if(closed)return@withLock Outcome.Success(Unit)
            abort();synchronized(lock){scopeJob}?.join()
            calls.withLock{
                var bad=false
                for(r in synchronized(lock){resources.toList().asReversed()})if(r.closeNow() is Outcome.Failed)bad=true
                if(bad){failure=Failure(FailureCode.IO,"Actual Local descriptor closure retained");cleanupFailure=failure;return@withLock Outcome.Failed(failure!!)}
                cleanupFailure?.let{return@withLock Outcome.Failed(it)}
                try{closed=true;val receipt=issuer.retireSlotWithReceipt(slot);physicalRetired(receipt);issuer.retire(this@NativeLocalOpening);Outcome.Success(Unit)}
                catch(_:Throwable){closed=false;failure=Failure(FailureCode.IO,"Local owner retirement retained");cleanupFailure=failure;synchronized(issuer.gate.monitor){issuer.gate.failedClose()};Outcome.Failed(failure!!)}
            }
        }}
    }
    internal suspend fun <T> failed(primary:Throwable):Outcome<T>{
        withContext(NonCancellable){if(closeAndJoin() is Outcome.Failed)primary.addSuppressed(java.io.IOException("Actual Local owner retained"))}
        if(primary is CancellationException)throw primary
        if(primary !is Exception)throw primary
        return Outcome.Failed(if(primary is StorageFailure)primary.failure.copy(location=null)else Failure(FailureCode.IO,"Native Local operation refused or unavailable"))
    }
}

internal fun exactUserText(bytes:ByteArray,length:Int):String = Charsets.UTF_8.newDecoder()
    .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
    .decode(ByteBuffer.wrap(bytes,0,length)).toString()
internal fun userPathBytes(value:String):ByteArray{
    val bytes=privatePathBytes(value)
    if(value!="/"){val parts=value.substring(1).split('/');require(parts.size<=256);for(part in parts)privateComponentBytes(part)}
    return bytes
}
