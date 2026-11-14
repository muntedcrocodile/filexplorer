package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.IdentityHashMap
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement

enum class NativeTreeWorkAllocation { NOT_ATTEMPTED, ALLOCATING, CAPTURED, UNKNOWN }
data class NativeTreeSourceWorkSnapshot(val allocation:NativeTreeWorkAllocation,val taskCaptured:Boolean,
    val sourceJoined:Boolean,val manifestAttempted:Boolean,val claimAttempted:Boolean,val readAttempted:Boolean,
    val retainedSeeks:Int,val failed:Boolean)

/** Actual opt-in source task/descendant issuer, never adoption of an external Job.
 * No incomplete-disposition permit or cleanup authority is issued by this owner. */
class NativeTreeSourceWork internal constructor(internal val producer:PrivateArchiveTreeProducer,private val rawRoot:String,private val chargeOriginalWork:((Int)->Unit)?){
    private val lock=Any();private val closure=Mutex()
    private val charging=ThreadLocal<Boolean>()
    private val operations=Mutex()
    @Volatile private var operationThread:Thread?=null
    private var operationTask:Deferred<*>?=null
    private var job:CompletableJob?=null;private var scope:CoroutineScope?=null;private var task:Deferred<*>?=null
    private var allocation=NativeTreeWorkAllocation.NOT_ATTEMPTED
    private var retained=false;private var stopped=false;private var joined=false
    private var primary:Throwable?=null;private var uncertain=false
    private var manifest=false;private var claim=false;private var read=false
    private val seeks=IdentityHashMap<OwnedPrivateSeekable,Boolean>()
    private class Deny:AbstractCoroutineContextElement(Key),NegativeRetirementContext{companion object Key:CoroutineContext.Key<Deny>}
    private var incompleteOpening:NativeIncompleteTreeOpening?=null
    private var disposition:NativeIncompleteTreeDisposition?=null
    internal fun retainIncompleteDisposition(actual:NativeIncompleteTreeDisposition){synchronized(lock){check(disposition==null);disposition=actual}}
    fun incompleteDisposition():NativeIncompleteTreeDisposition?=synchronized(lock){disposition}
    fun verifyIncompleteDisposition(actual:NativeIncompleteTreeDisposition):Outcome<Unit> =
        if(synchronized(lock){disposition===actual})actual.verifyOriginal(this)else failed("Foreign incomplete disposition")

    internal fun chargeMetadata(units:Int):Boolean{
        require(units>=0);producer.cleanupCheckpoint()
        val charge=chargeOriginalWork?:return false
        val previous=charging.get();charging.set(true)
        try{charge(units)}finally{charging.set(previous)}
        return true
    }
    private fun requireIssued(){producer.namespace.member.gate.requireTreeSourceWork(this);check(producer.sourceWork===this)}
    internal fun requireIncompleteEligibility(){
        requireIssued()
        synchronized(lock){
        check(retained&&joined&&stopped&&!uncertain&&allocation==NativeTreeWorkAllocation.CAPTURED)
        check(!manifest&&!claim&&!read&&chargeOriginalWork!=null&&seeks.isEmpty())
    }}
    suspend fun freezeIncompleteForDisposition(retain:(NativeIncompleteTreeOpening)->Unit):Outcome<NativeIncompleteTreePermit> = freezeIncompleteOwned(retain)
    internal suspend fun freezeIncompleteOwned(retain:(NativeIncompleteTreeOpening)->Unit,closeActual:(Long)->Int=NativePrivateIo::closeSlot0):Outcome<NativeIncompleteTreePermit>{
        if(onOperationThread()||currentCoroutineContext().fold(false){v,e->v||e is NegativeRetirementContext})return failed("Cannot prove incomplete tree from itself")
        val closed=closeAndJoin();if(closed is Outcome.Failed)return closed
        val opening=try{requireIncompleteEligibility();synchronized(lock){check(incompleteOpening==null)
            NativeIncompleteTreeOpening(this,closeActual).also{incompleteOpening=it}}}catch(_:Exception){return failed("Incomplete tree eligibility refused")}
        return opening.start(retain)
    }
    fun incompleteOpening():NativeIncompleteTreeOpening?=synchronized(lock){incompleteOpening}
    internal fun captured(){synchronized(lock){check(!retained);retained=true}}
    internal fun captureFailed(t:Throwable){synchronized(lock){if(primary==null)primary=t;uncertain=true}}
    fun snapshot()=synchronized(lock){NativeTreeSourceWorkSnapshot(allocation,task!=null,joined,manifest,claim,read,seeks.size,uncertain||primary!=null)}
    private fun rootThread()=operationThread===Thread.currentThread()
    internal fun checkOperation(){
        requireIssued()
        val actual=synchronized(lock){check(retained&&!stopped&&!uncertain);seeks.keys.toList()}
        check(rootThread()||actual.any{it.onTreeDataThread(this)}){"Native tree source work requires actual issued operation"}
    }
    internal fun onOperationThread()=synchronized(lock){disposition}?.onOperationThread()==true||charging.get()==true||rootThread()||synchronized(lock){incompleteOpening}?.onOperationThread()==true||synchronized(lock){seeks.keys.toList()}.any{it.onOperationThread()}
    internal fun manifestAttempt(){synchronized(lock){manifest=true}}
    internal fun claimAttempt(){synchronized(lock){claim=true}}
    internal fun readAttempt(){synchronized(lock){read=true}}
    /** Called by original seek retention callback BEFORE its opening IO/task. */
    fun attachSeek(actual:OwnedPrivateSeekable){
        requireIssued()
        synchronized(lock){check(task?.isActive==true&&!stopped&&!uncertain)}
        synchronized(lock){check(!stopped&&!uncertain&&seeks.size<32&&!seeks.containsKey(actual));seeks[actual]=false}
        try{actual.bindTreeSource(this)}catch(t:Throwable){synchronized(lock){uncertain=true;if(primary==null)primary=t};throw t}
    }
    suspend fun settleSeek(actual:OwnedPrivateSeekable):Outcome<Unit>{
        synchronized(lock){if(!seeks.containsKey(actual))return if(actual.acknowledgedTreeSettlement(this))Outcome.Success(Unit)else failed("Foreign source seek")}
        val result=actual.settleTreeSource(this)
        synchronized(lock){if(result is Outcome.Success){check(actual.acknowledgedTreeSettlement(this));seeks.remove(actual)}else uncertain=true}
        return result
    }
    suspend fun <T> run(action:suspend(PrivateArchiveTreeProducer)->T):T=runOwned(action)
    internal suspend fun <T> runOwned(action:suspend(PrivateArchiveTreeProducer)->T,afterJobCaptured:()->Unit={}):T{
        currentCoroutineContext().ensureActive();requireIssued()
        val negative=currentCoroutineContext().negativeRetirementContext()
        val actual:Deferred<T>
        synchronized(lock){
            check(retained&&!stopped&&allocation==NativeTreeWorkAllocation.NOT_ATTEMPTED&&!uncertain)
            allocation=NativeTreeWorkAllocation.ALLOCATING
            try{
                val j=SupervisorJob();job=j;afterJobCaptured()
                val s=CoroutineScope(j+Dispatchers.IO);scope=s
                actual=s.async(negative+Deny(),start=CoroutineStart.LAZY){
                    operationThread=Thread.currentThread()
                    try{producer.createRoot(rawRoot)}finally{operationThread=null}
                    action(producer)
                }
                task=actual;allocation=NativeTreeWorkAllocation.CAPTURED
            }catch(t:Throwable){allocation=NativeTreeWorkAllocation.UNKNOWN;uncertain=true;primary=t;throw t}
        }
        try{actual.start();val result=actual.await();currentCoroutineContext().ensureActive();return result}
        catch(t:Throwable){synchronized(lock){if(primary==null)primary=t};abort();throw t}
        finally{withContext(NonCancellable){actual.join();synchronized(lock){job}?.let{it.cancel();it.join()}}}
    }
    /** Synchronous preparation/index/manifest work runs only on this actual
     * captured operation task. No context element or caller Job grants admission. */
    suspend fun <T> io(action:(PrivateArchiveTreeProducer)->T):T {
        requireIssued();check(!onOperationThread()){"Cannot reenter actual source operation"}
        return operations.withLock{
        val negative=currentCoroutineContext().negativeRetirementContext()
        val actual=synchronized(lock){
            check(retained&&!stopped&&!uncertain&&task?.isActive==true)
            try{checkNotNull(scope).async(negative+Deny(),start=CoroutineStart.LAZY){
                operationThread=Thread.currentThread()
                try{action(producer)}finally{operationThread=null}
            }.also{operationTask=it}}catch(t:Throwable){uncertain=true;if(primary==null)primary=t;throw t}
        }
        try{actual.start();actual.await()}
        catch(t:Throwable){synchronized(lock){if(primary==null)primary=t};abort();throw t}
        finally{withContext(NonCancellable){actual.join()};synchronized(lock){if(operationTask===actual)operationTask=null}}
    }
    }
    fun abort(){val actual=synchronized(lock){stopped=true;job};actual?.cancel()}
    suspend fun closeAndJoin():Outcome<Unit>{
        if(onOperationThread()||currentCoroutineContext().fold(false){v,e->v||e is NegativeRetirementContext})return failed("Cannot retire source work from itself")
        val effect=synchronized(lock){disposition}
        if(effect!=null)return effect.closeAndJoin()
        val proof=synchronized(lock){if(joined)incompleteOpening else null}
        if(proof!=null)return proof.closeAndJoin()
        return withContext(NonCancellable+Dispatchers.IO){closure.withLock{
            synchronized(lock){if(joined)return@withLock Outcome.Success(Unit);stopped=true}
            abort()
            val captured=synchronized(lock){Pair(task,job)}
            captured.first?.join();captured.second?.join()
            val state=synchronized(lock){allocation}
            if(state!=NativeTreeWorkAllocation.CAPTURED||synchronized(lock){uncertain})return@withLock failed("Original source allocation or settlement unconfirmed")
            for(actual in synchronized(lock){seeks.keys.toList()})if(settleSeek(actual) is Outcome.Failed)return@withLock failed("Actual source seek retained")
            val writers=producer.joinSourceWriters()
            if(writers is Outcome.Failed){synchronized(lock){uncertain=true};return@withLock writers}
            val resources=producer.joinSourceResources()
            if(resources is Outcome.Failed){synchronized(lock){uncertain=true};return@withLock resources}
            producer.knownIncomplete()
            synchronized(lock){joined=true};Outcome.Success(Unit)
        }}
    }
    internal fun rootMayRetire()=synchronized(lock){joined&&!uncertain}&&producer.state()==PrivateArchiveTreeState.DISPOSED
    private fun failed(message:String)=Outcome.Failed(Failure(FailureCode.IO,message))
}
