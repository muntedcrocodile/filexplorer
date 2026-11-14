package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import java.time.Instant
import java.util.IdentityHashMap
import java.util.UUID
import kotlinx.coroutines.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Negative only, for outer pre-NC retirement guards. False supplies no closure proof. */
fun hasIncompleteTreeRetirementDependencyOnCurrentThread():Boolean=ManagedIncompleteTreeController.retirementDependency()

@JvmInline value class ManagedIncompleteTreeRef(val value:String) {
    init { require(value.length in 1..128 && value.isNotBlank()) }
}
enum class ManagedIncompleteTreePhase { RESERVED, PROVEN, INCOMPLETE_DISPOSING, INCOMPLETE_DISPOSED, UNKNOWN }
data class ManagedIncompleteTreeStatus(val ref:ManagedIncompleteTreeRef,val phase:ManagedIncompleteTreePhase,
    val rawRootName:String?,val entriesIncludingRoot:Int?,val proofSerial:String?,val failure:Failure?)
/** Current-process original references only. No SourceObject, read or job admission. */
class PreparedIncompleteTree private constructor(val ref:ManagedIncompleteTreeRef,private val status:()->ManagedIncompleteTreeStatus) {
    fun snapshot()=status()
    internal companion object {fun issue(ref:ManagedIncompleteTreeRef,status:()->ManagedIncompleteTreeStatus)=PreparedIncompleteTree(ref,status)}
}
data class ManagedIncompleteTreeDiscardChoice(val acceptedAt:Instant,val acceptLossOfPrivatePartialTree:Boolean)
/** Original durable-intent reference, NOT a Native effect/retirement acknowledgement. */
class ManagedIncompleteTreeDispositionIntent private constructor(val admission:PreparedIncompleteTree) {
    internal companion object {fun issue(actual:PreparedIncompleteTree)=ManagedIncompleteTreeDispositionIntent(actual)}
}
data class ManagedIncompleteTreeDiscardReceipt(val ref:ManagedIncompleteTreeRef,val acceptedAt:Instant,val completedAt:Instant)
/** Actual post-Native/full-task and durable completion handoff, never reconstructed from facts. */
class ManagedIncompleteTreeRetirement private constructor(private val issuer:Any,
    val admission:PreparedIncompleteTree,val disposition:NativeIncompleteTreeDisposition,
    val receipt:ManagedIncompleteTreeDiscardReceipt) {
    internal fun belongsTo(actual:Any,cap:PreparedIncompleteTree)=issuer===actual&&admission===cap
    internal companion object {
        fun issue(issuer:Any,cap:PreparedIncompleteTree,actor:NativeIncompleteTreeDisposition,receipt:ManagedIncompleteTreeDiscardReceipt)=
            ManagedIncompleteTreeRetirement(issuer,cap,actor,receipt)
    }
}
internal data class ManagedIncompleteTreeRecord(val ref:ManagedIncompleteTreeRef,val phase:ManagedIncompleteTreePhase,
    val rawRootName:String,val entriesIncludingRoot:Int,val proofSerial:String,
    val acceptedAt:Instant?=null,val completedAt:Instant?=null) {
    fun validate(){
        require(phase!=ManagedIncompleteTreePhase.RESERVED)
        require(rawRootName.isNotEmpty()&&rawRootName.length<=255&&rawRootName !in setOf(".","..")&&rawRootName.none{it=='/'||it=='\\'||it=='\u0000'})
        require(Charsets.UTF_8.newEncoder().encode(java.nio.CharBuffer.wrap(rawRootName)).remaining()<=255)
        require(entriesIncludingRoot in 1..10001)
        require(proofSerial.length in 1..128&&proofSerial.all{it.code in 33..126})
        when(phase){
            ManagedIncompleteTreePhase.PROVEN->require(acceptedAt==null&&completedAt==null)
            ManagedIncompleteTreePhase.INCOMPLETE_DISPOSING->require(acceptedAt!=null&&completedAt==null)
            ManagedIncompleteTreePhase.INCOMPLETE_DISPOSED->require(acceptedAt!=null&&completedAt!=null)
            ManagedIncompleteTreePhase.UNKNOWN->require(completedAt==null||acceptedAt!=null)
            ManagedIncompleteTreePhase.RESERVED->error("Transient reservation cannot be persisted")
        }
    }
    fun afterRestart()=if(phase==ManagedIncompleteTreePhase.INCOMPLETE_DISPOSED)this else copy(phase=ManagedIncompleteTreePhase.UNKNOWN)
}

/** Original session/catalog binder and journal intent ONLY. Native effects remain
 * absent until a separate exact postcommit implementation is installed. */
internal class ManagedIncompleteTreeController(private val rows:MutableMap<ManagedIncompleteTreeRef,ManagedIncompleteTreeRecord>,
    private val inspectNative:(NativeTreeSourceWork,NativeIncompleteTreePermit)->Outcome<NativeIncompleteTreeFacts>,
    private val capture:suspend(()->Unit)->Unit,private val scope:CoroutineScope,private val retirementIssuer:Any,
    private val disposeNative:suspend(NativeTreeSourceWork,NativeIncompleteTreePermit,Any,(NativeIncompleteTreeDisposition)->Unit)->Outcome<Unit>,
    private val retired:suspend(ManagedIncompleteTreeRetirement)->Unit) {
    companion object {internal fun retirementDependency()=Disposing.onThread()!=null}
    private val lock=Any()
    private inner class Entry(val work:NativeTreeSourceWork,val permit:NativeIncompleteTreePermit,val facts:NativeIncompleteTreeFacts){
        val ref=ManagedIncompleteTreeRef(UUID.randomUUID().toString())
        var phase=ManagedIncompleteTreePhase.RESERVED;var failure:Failure?=null
        var intent:ManagedIncompleteTreeDispositionIntent?=null;var intentAcknowledged=false
        var effectAttempted=false;var allocationUnknown=false;var retirementAttempted=false
        val effectTicket=Any()
        var actor:NativeIncompleteTreeDisposition?=null
        var task:Deferred<ManagedIncompleteTreeDiscardReceipt>?=null
        val cap=PreparedIncompleteTree.issue(ref){synchronized(lock){ManagedIncompleteTreeStatus(ref,phase,facts.rawRootName,facts.entriesIncludingRoot,facts.proofSerial,failure)}}
    }
    private class Disposing(val owner:ManagedIncompleteTreeController):ThreadContextElement<Disposing?>,
        AbstractCoroutineContextElement(Key) {
        companion object Key:CoroutineContext.Key<Disposing>{
            private val active=ThreadLocal<Disposing?>();fun onThread()=active.get()
        }
        override fun updateThreadContext(context:CoroutineContext)=active.get().also{active.set(this)}
        override fun restoreThreadContext(context:CoroutineContext,oldState:Disposing?){active.set(oldState)}
    }
    suspend fun retirementRefusal():Failure? =
        if((currentCoroutineContext()[Disposing]?:Disposing.onThread())?.owner===this)
            Failure(FailureCode.CONFLICT,"Incomplete disposition cannot retire its own Engine/task")else null
    private val entries=IdentityHashMap<PreparedIncompleteTree,Entry>()
    private fun reject(code:FailureCode,message:String):Nothing=throw ManagedInputFailure(Failure(code,message))
    private fun <T> Outcome<T>.value():T=when(this){is Outcome.Success->value;is Outcome.Failed->throw ManagedInputFailure(failure)}
    private fun original(cap:PreparedIncompleteTree)=entries[cap]?:reject(FailureCode.INVALID_INPUT,"Foreign original incomplete-tree capability")
    suspend fun prepare(work:NativeTreeSourceWork,permit:NativeIncompleteTreePermit,retain:(PreparedIncompleteTree)->Unit):PreparedIncompleteTree {
        // Pure original Native issuer/latch validation; no descriptor/path/task IO.
        val facts=inspectNative(work,permit).value()
        val actual=synchronized(lock){
            if(entries.size>=64||rows.size>=4096)reject(FailureCode.UNSUPPORTED,"Original incomplete-tree custody capacity reached")
            if(entries.values.any{it.work===work})reject(FailureCode.CONFLICT,"Original incomplete tree already retained")
            Entry(work,permit,facts).also{entries[it.cap]=it}
        }
        try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable){
                retain(actual.cap) // Actual refs indexed BEFORE foreign callback or durable publication.
                require(inspectNative(work,permit).value()==facts)
                capture{check(!rows.containsKey(actual.ref));rows[actual.ref]=ManagedIncompleteTreeRecord(actual.ref,ManagedIncompleteTreePhase.PROVEN,
                    facts.rawRootName,facts.entriesIncludingRoot,facts.proofSerial)}
                synchronized(lock){actual.phase=ManagedIncompleteTreePhase.PROVEN}
            }
            return actual.cap
        }catch(primary:Throwable){synchronized(lock){actual.phase=ManagedIncompleteTreePhase.UNKNOWN;actual.failure=Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original incomplete-tree binding remains held")};throw primary}
    }
    fun inspect(cap:PreparedIncompleteTree)=synchronized(lock){original(cap);cap.snapshot()}
    suspend fun begin(cap:PreparedIncompleteTree,choice:ManagedIncompleteTreeDiscardChoice,
        retain:(ManagedIncompleteTreeDispositionIntent)->Unit):ManagedIncompleteTreeDispositionIntent {
        require(choice.acceptLossOfPrivatePartialTree)
        val actual=synchronized(lock){original(cap).also{
            if(it.phase!=ManagedIncompleteTreePhase.PROVEN||it.failure!=null||it.intent!=null||rows[it.ref]?.phase!=ManagedIncompleteTreePhase.PROVEN)
                reject(FailureCode.CHANGED,"Original incomplete disposition is unavailable or already attempted")
            it.intent=ManagedIncompleteTreeDispositionIntent.issue(cap) // One private attempt BEFORE callback/save.
        }}
        val intent=checkNotNull(actual.intent)
        try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable){
                retain(intent)
                require(inspectNative(actual.work,actual.permit).value()==actual.facts)
                capture{val original=rows.getValue(actual.ref);check(original.phase==ManagedIncompleteTreePhase.PROVEN)
                    rows[actual.ref]=original.copy(phase=ManagedIncompleteTreePhase.INCOMPLETE_DISPOSING,acceptedAt=choice.acceptedAt)}
                synchronized(lock){actual.phase=ManagedIncompleteTreePhase.INCOMPLETE_DISPOSING;actual.intentAcknowledged=true}
            }
            return intent
        }catch(primary:Throwable){synchronized(lock){actual.phase=ManagedIncompleteTreePhase.UNKNOWN;actual.failure=Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original incomplete disposition intent remains held")};throw primary}
    }
    fun intent(cap:PreparedIncompleteTree):ManagedIncompleteTreeDispositionIntent?=synchronized(lock){original(cap).intent}
    fun verifyIntent(cap:PreparedIncompleteTree,intent:ManagedIncompleteTreeDispositionIntent){synchronized(lock){
        val actual=original(cap)
        if(actual.intent!==intent||intent.admission!==cap||!actual.intentAcknowledged||actual.failure!=null||
            actual.phase!=ManagedIncompleteTreePhase.INCOMPLETE_DISPOSING||rows[actual.ref]?.phase!=ManagedIncompleteTreePhase.INCOMPLETE_DISPOSING)
            reject(FailureCode.CHANGED,"Original durable incomplete disposition intent is unconfirmed")
    }}
    suspend fun discard(cap:PreparedIncompleteTree,intent:ManagedIncompleteTreeDispositionIntent):ManagedIncompleteTreeDiscardReceipt {
        currentCoroutineContext().ensureActive()
        verifyIntent(cap,intent)
        val actual=synchronized(lock){original(cap).also{
            if(it.effectAttempted)reject(FailureCode.CHANGED,"Original incomplete effect already attempted; no replay")
            it.effectAttempted=true // Private acknowledged intent checked before task construction or Native entry.
        }}
        val negatives=currentCoroutineContext().negativeRetirementContext()
        try {
            val task=try{scope.async(negatives+Disposing(this),start=CoroutineStart.LAZY){
                withContext(NonCancellable){
                    verifyIntent(cap,intent)
                    disposeNative(actual.work,actual.permit,actual.effectTicket){actor->
                        synchronized(lock){check(actual.actor==null);actual.actor=actor}
                    }.value()
                    val actor=synchronized(lock){checkNotNull(actual.actor)}
                    actor.closeAndJoin().value();actual.work.verifyIncompleteDisposition(actor).value()
                    val completed=Instant.now()
                    capture{val row=rows.getValue(actual.ref);check(row.phase==ManagedIncompleteTreePhase.INCOMPLETE_DISPOSING)
                        rows[actual.ref]=row.copy(phase=ManagedIncompleteTreePhase.INCOMPLETE_DISPOSED,completedAt=completed)}
                    ManagedIncompleteTreeDiscardReceipt(actual.ref,checkNotNull(rows.getValue(actual.ref).acceptedAt),completed)
                }
            }}catch(primary:Throwable){synchronized(lock){actual.allocationUnknown=true};throw primary}
            synchronized(lock){check(actual.task==null);actual.task=task};task.start()
            return withContext(NonCancellable){
                val receipt=task.await();task.join()
                val event=synchronized(lock){check(!actual.retirementAttempted);actual.retirementAttempted=true
                    ManagedIncompleteTreeRetirement.issue(retirementIssuer,cap,checkNotNull(actual.actor),receipt)}
                withContext(Disposing(this@ManagedIncompleteTreeController)){retired(event)}
                synchronized(lock){actual.phase=ManagedIncompleteTreePhase.INCOMPLETE_DISPOSED;check(entries.remove(cap)===actual)}
                receipt
            }
        }catch(primary:Throwable){
            synchronized(lock){actual.phase=ManagedIncompleteTreePhase.UNKNOWN
                actual.failure=Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original incomplete effect/completion/handoff remains held; no replay")}
            throw primary
        }
    }
    fun closeRefusal():Failure?=synchronized(lock){
        when {
            entries.values.any{it.failure!=null||it.allocationUnknown}->Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original incomplete effect/publication uncertainty remains held")
            entries.isNotEmpty()->Failure(FailureCode.CONFLICT,"Original incomplete references require explicit disposition")
            else->null
        }
    }
}
