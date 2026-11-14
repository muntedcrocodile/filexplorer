package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.editor.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Negative lifetime dependency only, including a synchronous pre-task retainer. */
private class GateInputDependency(val owner:GateInputOpening):ThreadContextElement<GateInputDependency?>,
    AbstractCoroutineContextElement(Key),NegativeRetirementContext {
    companion object Key:CoroutineContext.Key<GateInputDependency>{
        private val local=ThreadLocal<GateInputDependency?>()
        fun current()=local.get()
        fun <T> retain(owner:GateInputOpening,action:()->T):T {val before=local.get();local.set(GateInputDependency(owner));try{return action()}finally{local.set(before)}}
    }
    override fun updateThreadContext(context:CoroutineContext)=local.get().also{local.set(this)}
    override fun restoreThreadContext(context:CoroutineContext,oldState:GateInputDependency?){local.set(oldState)}
}
internal fun hasGateInputRetirementDependencyOnCurrentThread()=GateInputDependency.current()!=null

/** Pure row constructor: NO scope, Job, callback, FS, hash/copy or task allocation.
 * The actual store indexes this object and charges its existing byte budget FIRST.
 * Private issuer identity is never exported through a snapshot or serialization. */
internal class GateInputOpening private constructor(private val issuer:Any,val id:String,val expectedBytes:Long,
    val expectedDigest:Digest,internal val lease:ApplicationResidentJobs.Lease):OwnedEditorInput {
    companion object {fun issue(issuer:Any,id:String,bytes:Long,digest:Digest,lease:ApplicationResidentJobs.Lease)=GateInputOpening(issuer,id,bytes,digest,lease)}
    private val lock=Any()
    private val finishSerial=Mutex()
    private var scope:CoroutineScope?=null
    private var job:CompletableJob?=null
    private var reservation:Deferred<ManagedInputPreparation>?=null
    private var preparing:Deferred<PrivateEditorInput>?=null
    private var settling:Deferred<ManagedInputUnstartedSettlement>?=null
    private var settlingScopeJob:CompletableJob?=null
    private var negative:CoroutineContext?=null
    private var core:ManagedInputPreparation?=null
    private var coreSettlement:ManagedInputUnstartedSettlement?=null
    private var cap:PreparedManagedInput?=null
    private var input:PrivateEditorInput?=null
    private var frozen:ByteArray?=null
    private var invoked=false
    private var retiring=false
    private var allocationUnknown=false
    private var publicationFailed=false
    private var originalFailure:Throwable?=null
    private var secondaryFailure:Throwable?=null
    private var failure:Failure?=null
    private var resourcesClosed=false
    private class Receipt(val owner:GateInputOpening):OwnedEditorInputUnstartedSettlement {var core:ManagedInputUnstartedSettlement?=null;var receiverAcknowledged=false;var acknowledged=false}
    private var receipt:Receipt?=null
    private var acknowledger:(()->Unit)?=null
    fun issuedBy(actual:Any)=issuer===actual
    fun sourceResourcesClosed()=synchronized(lock){resourcesClosed}
    fun originalCore()=synchronized(lock){core}
    fun originalCap()=synchronized(lock){cap}
    override fun snapshot()=synchronized(lock){EditorInputSnapshot(id,when{failure!=null->EditorInputPhase.ATTENTION;input!=null->EditorInputPhase.SEALED;else->EditorInputPhase.PREPARING},expectedBytes,input,false,failure)}
    private fun held(primary:Throwable){synchronized(lock){if(originalFailure==null)originalFailure=primary;failure=Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original Gate preparation remains held")}}
    fun deliveryFailed(primary:Throwable)=held(primary)
    fun <T> retaining(action:()->T):T=GateInputDependency.retain(this,action)
    fun initialize(context:CoroutineContext,capture:(ManagedInputPreparation)->Unit){
        try{
            val copied=context.negativeRetirementContext();synchronized(lock){check(job==null);negative=copied}
            val original=SupervisorJob();synchronized(lock){job=original}
            val actualScope=CoroutineScope(original+Dispatchers.IO);synchronized(lock){scope=actualScope}
            val task=actualScope.async(copied+GateInputDependency(this),start=CoroutineStart.LAZY){
                val result=lease.files.reserveManagedInputPreparation(expectedBytes){actual->
                    synchronized(lock){check(core==null);core=actual}
                    capture(actual) // actual pointer already retained; no row/issuer monitors
                }
                val actual=when(result){is Outcome.Success->result.value;is Outcome.Failed->throw ContentCloseException(result.failure)}
                check(synchronized(lock){core===actual}){"Original reservation capture unavailable"};actual
            }
            synchronized(lock){reservation=task}
        }catch(primary:Throwable){synchronized(lock){allocationUnknown=true};held(primary);throw primary}
    }
    fun startReservation(){
        val task=synchronized(lock){check(!allocationUnknown);checkNotNull(reservation)}
        try{task.start()}catch(primary:Throwable){synchronized(lock){allocationUnknown=true};held(primary);throw primary}
    }
    private suspend fun reservationAndJoin():ManagedInputPreparation {
        val task=synchronized(lock){check(!allocationUnknown);checkNotNull(reservation)}
        val actual=task.await();task.join();check(synchronized(lock){core===actual});return actual
    }
    suspend fun prepare(bytes:ByteArray,before:suspend()->Unit,capture:(PreparedManagedInput)->Unit,
        publish:suspend(PreparedManagedInput)->PrivateEditorInput,settled:()->Unit):PrivateEditorInput {
        if(hasGateInputRetirementDependencyOnCurrentThread()||currentCoroutineContext()[GateInputDependency]!=null)
            throw IOException("Cannot prepare from a Gate producer or retainer") // BEFORE latch/copy/task/await, including naked NC
        synchronized(lock){check(!invoked&&!retiring&&!allocationUnknown);invoked=true} // BEFORE first copy/hash/await/compaction
        var task:Deferred<PrivateEditorInput>?=null
        var original:Throwable?=null
        try{
            require(bytes.size.toLong()==expectedBytes)
            val owned=bytes.copyOf();synchronized(lock){frozen=owned}
            val digest=MessageDigest.getInstance("SHA-256").digest(owned).joinToString(""){"%02x".format(it)}
            require(digest==expectedDigest.hex){"Original encoded bytes changed"}
            val originalScope=synchronized(lock){checkNotNull(scope)}
            val actual=originalScope.async(checkNotNull(negative)+GateInputDependency(this),start=CoroutineStart.LAZY){
                val prepared=reservationAndJoin();before()
                val result=lease.files.prepareReservedManagedInput(prepared,owned)
                val actual=when(result){is Outcome.Success->result.value;is Outcome.Failed->throw ContentCloseException(result.failure)}
                synchronized(lock){cap=actual};capture(actual) // BEFORE getters/validation/cancellable delivery
                publish(actual).also{synchronized(lock){input=it;failure=null}}
            }
            synchronized(lock){preparing=actual};task=actual;actual.start()
            return actual.await()
        }catch(primary:Throwable){
            original=primary
            if(task==null)synchronized(lock){allocationUnknown=true}
            held(primary)
            if(primary is CancellationException){
                try{originalCore()?.abort()}catch(secondary:Throwable){synchronized(lock){if(secondaryFailure==null)secondaryFailure=secondary};primary.addSuppressed(IOException("Original Core abort remains held"))}
                task?.cancel(primary) // SAME captured preparing Task, outside every row/store/issuer monitor; join remains authority.
            }
            throw primary
        }finally{
            val actual=task
            if(actual!=null)try{withContext(NonCancellable){
                actual.join();val parent=synchronized(lock){checkNotNull(job)};parent.complete();parent.join()
                synchronized(lock){frozen?.fill(0);frozen=null;resourcesClosed=true}
                settled() // exact Task+scope/wipe known, independently of delivery/Native outcome
            }}catch(secondary:Throwable){
                synchronized(lock){if(secondaryFailure==null)secondaryFailure=secondary};held(secondary)
                if(original==null)throw secondary else original.addSuppressed(IOException("Original Gate resource settlement remains held"))
            }
        }
    }
    suspend fun settleUnstarted(retain:(OwnedEditorInputUnstartedSettlement)->Unit,acknowledged:()->Unit):Outcome<Unit> {
        if(onOwnDependency())return refused(FailureCode.CONFLICT)
        var actual:Deferred<ManagedInputUnstartedSettlement>?=null
        val candidate=synchronized(lock){
            if(invoked||allocationUnknown||publicationFailed)return refused(FailureCode.CHANGED)
            if(retiring||receipt!=null)return refused(FailureCode.CONFLICT)
            retiring=true;Receipt(this).also{receipt=it;acknowledger=acknowledged}
        }
        try{
            val parent=SupervisorJob();synchronized(lock){settlingScopeJob=parent}
            val ownScope=CoroutineScope(parent+Dispatchers.IO) // NEVER contains old producer negatives.
            val task=ownScope.async(currentCoroutineContext().negativeRetirementContext()+GateInputDependency(this),start=CoroutineStart.LAZY){
                val prepared=reservationAndJoin()
                val source=synchronized(lock){checkNotNull(job)};source.complete();source.join()
                when(val result=lease.files.settleUnstartedManagedInput(prepared){token->
                    synchronized(lock){check(coreSettlement==null&&receipt===candidate);coreSettlement=token;candidate.core=token}
                }){is Outcome.Failed->throw ContentCloseException(result.failure);is Outcome.Success->Unit}
                val token=synchronized(lock){checkNotNull(candidate.core)}
                when(val verified=lease.files.verifyUnstartedManagedInputSettlement(prepared,token)){
                    is Outcome.Failed->throw ContentCloseException(verified.failure);is Outcome.Success->Unit}
                token
            }
            synchronized(lock){check(settling==null);settling=task};actual=task // retained BEFORE any receiver/await/start
            try{
                GateInputDependency.retain(this){retain(candidate)} // exact pending candidate, not a later recreated receipt
                synchronized(lock){candidate.receiverAcknowledged=true}
            }catch(primary:Throwable){
                synchronized(lock){publicationFailed=true};task.cancel()
                withContext(NonCancellable){task.join();parent.complete();parent.join()}
                held(primary);throw primary
            }
            task.start()
            return finishCandidate(candidate)
        }catch(primary:CancellationException){held(primary);throw primary}
        catch(primary:Throwable){
            if(actual==null)synchronized(lock){allocationUnknown=true};held(primary);return refused(FailureCode.AMBIGUOUS_OUTCOME)
        }
    }
    private fun onOwnDependency()=hasGateInputRetirementDependencyOnCurrentThread()
    private suspend fun finishCandidate(candidate:Receipt):Outcome<Unit> {
        if(onOwnDependency()||currentCoroutineContext()[GateInputDependency]?.owner===this)return refused(FailureCode.CONFLICT)
        return withContext(NonCancellable){finishSerial.withLock {
            try{
                val (task,parent)=synchronized(lock){
                    check(receipt===candidate&&candidate.owner===this@GateInputOpening&&candidate.receiverAcknowledged&&!publicationFailed&&!allocationUnknown&&!invoked)
                    checkNotNull(settling) to checkNotNull(settlingScopeJob)
                }
                val token=task.await();task.join();parent.complete();parent.join()
                val prepared=synchronized(lock){check(coreSettlement===token&&candidate.core===token);checkNotNull(core)}
                when(val verified=lease.files.verifyUnstartedManagedInputSettlement(prepared,token)){
                    is Outcome.Failed->throw ContentCloseException(verified.failure);is Outcome.Success->Unit}
                val notify=synchronized(lock){if(candidate.acknowledged)null else checkNotNull(acknowledger)}
                try{notify?.invoke()}catch(primary:Throwable){synchronized(lock){publicationFailed=true};throw primary}
                synchronized(lock){candidate.acknowledged=true;resourcesClosed=true;failure=null}
                Outcome.Success(Unit)
            }catch(primary:CancellationException){held(primary);throw primary}
            catch(primary:Throwable){held(primary);refused(FailureCode.AMBIGUOUS_OUTCOME)}
        }}
    }
    fun recovered(preparation:ManagedInputPreparation,actual:PreparedManagedInput,original:PrivateEditorInput){
        synchronized(lock){check(invoked&&resourcesClosed&&!allocationUnknown&&core===preparation&&(cap==null||cap===actual)&&(input==null||input===original));cap=actual;input=original;failure=null}
    }
    suspend fun verifyUnstarted(actual:OwnedEditorInputUnstartedSettlement):Outcome<Unit> {
        val candidate=actual as? Receipt?:return refused(FailureCode.INVALID_INPUT)
        if(synchronized(lock){receipt!==candidate||candidate.owner!==this@GateInputOpening||publicationFailed||invoked||!candidate.receiverAcknowledged})return refused(FailureCode.CHANGED)
        return finishCandidate(candidate) // SAME candidate/task/core receipt; never a new settlement or receiver call.
    }
    private fun refused(code:FailureCode)=Outcome.Failed(Failure(code,"Original Gate unstarted proof unavailable"))
}
