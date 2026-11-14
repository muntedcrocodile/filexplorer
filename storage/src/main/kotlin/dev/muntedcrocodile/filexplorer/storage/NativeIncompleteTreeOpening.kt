package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

enum class NativeIncompleteProofState { OPENING, ALLOCATING, PROVING, CONFIRMED, UNKNOWN }
data class NativeIncompleteProofSnapshot(val state:NativeIncompleteProofState,val resources:Int,val taskCaptured:Boolean)
/** Process-local correlation only. No data hash, object identity or commit proof. */
data class NativeIncompleteTreeFacts(val rawRootName:String,val entriesIncludingRoot:Int,val proofSerial:String)
/** No source, location, read, claim, unlink or durable-intent API. */
class NativeIncompleteTreePermit private constructor(internal val opening:NativeIncompleteTreeOpening){
    internal companion object{fun issue(original:NativeIncompleteTreeOpening)=NativeIncompleteTreePermit(original)}
    override fun toString()="NativeIncompleteTreePermit(opaque)"
}
/** Work retains this concrete opening before callback, Job, scope, task or metadata.
 * Unknown construction/close/delivery never becomes confirmed on retry. */
class NativeIncompleteTreeOpening internal constructor(private val work:NativeTreeSourceWork,private val closeActual:(Long)->Int){
    private val lock=Any();private var state=NativeIncompleteProofState.OPENING
    private var job:CompletableJob?=null;private var scope:CoroutineScope?=null;private var task:Deferred<Long>?=null
    private val resources=ArrayList<PrivateIoResource>()
    @Volatile private var thread:Thread?=null
    private var permit:NativeIncompleteTreePermit?=null
    private var nativePermit=0L
    private var nodeCount=0
    private var facts:NativeIncompleteTreeFacts?=null
    private var primary:Throwable?=null
    private var stopped=false
    internal fun onOperationThread()=thread===Thread.currentThread()
    private class Deny:AbstractCoroutineContextElement(Key),NegativeRetirementContext{companion object Key:CoroutineContext.Key<Deny>}
    fun snapshot()=synchronized(lock){NativeIncompleteProofSnapshot(state,resources.size,task!=null)}
    fun confirmedPermit():NativeIncompleteTreePermit?=synchronized(lock){if(state==NativeIncompleteProofState.CONFIRMED)permit else null}
    internal fun matches(actualWork:NativeTreeSourceWork)=work===actualWork
    internal fun inspectFacts(actual:NativeIncompleteTreePermit):NativeIncompleteTreeFacts? =
        if(verifies(actual))synchronized(lock){facts}else null
    fun verifies(actual:NativeIncompleteTreePermit):Boolean = synchronized(lock){
        if(state!=NativeIncompleteProofState.CONFIRMED||permit!==actual||actual.opening!==this||nativePermit<=0)return false
        try{work.requireIncompleteEligibility();NativePrivateIo.treeIncompletePermitValid0(nativePermit)==0}catch(_:Exception){false}
    }
    internal fun nativePermit(actual:NativeIncompleteTreePermit):Long {check(verifies(actual));return synchronized(lock){nativePermit}}
    private fun checkpoint(units:Int){checkNotNull(task).ensureActive();check(work.chargeMetadata(units))}
    private fun prove():Long{
        val p=work.producer;val ns=p.namespace
        work.requireIncompleteEligibility()
        checkpoint(16)
        val nodes=synchronized(ns.member.gate.monitor){ns.validate();ns.requireProducer(p);p.proofNodes()}
        nodeCount=nodes.size
        checkpoint(p.proofIndexWork());nativeResult(NativePrivateIo.treeIncompleteFreeze0(ns.member.resource.token))
        for(node in nodes){
            checkpoint(1);val cost=NativePrivateIo.treeWork0(node);check(cost>0);checkpoint(Math.addExact(cost,16))
            val resource=PrivateIoResource(ns.member.gate,closeActual=closeActual)
            synchronized(lock){resources+=resource} // BEFORE reservation/metadata FD.
            ns.member.gate.reserve(resource)
            nativeResult(NativePrivateIo.treeIncompleteInspect0(resource.token,ns.member.resource.token,node))
            if(resource.closeNow() is Outcome.Failed)error("Actual incomplete metadata close retained")
            synchronized(lock){check(resources.remove(resource))}
        }
        checkpoint(Math.addExact(nodes.size,16))
        return NativePrivateIo.treeIncompleteFinish0().also{if(it<=0)nativeResult((-it).toInt())}
    }
    fun abort(){val actual=synchronized(lock){stopped=true;job};actual?.cancel()}
    suspend fun closeAndJoin():Outcome<Unit>{
        if(thread===Thread.currentThread()||currentCoroutineContext().fold(false){v,e->v||e is NegativeRetirementContext})return Outcome.Failed(Failure(FailureCode.IO,"Cannot retire incomplete proof from itself"))
        return withContext(NonCancellable+Dispatchers.IO){
            abort();task?.join();job?.join()
            var good=true;for(r in synchronized(lock){resources.toList()})if(r.closeNow() is Outcome.Failed)good=false
            if(good&&synchronized(lock){state==NativeIncompleteProofState.CONFIRMED})Outcome.Success(Unit)
            else Outcome.Failed(Failure(FailureCode.IO,"Original incomplete proof remains unconfirmed"))
        }
    }
    internal suspend fun start(retain:(NativeIncompleteTreeOpening)->Unit):Outcome<NativeIncompleteTreePermit>{
        val negative=currentCoroutineContext().negativeRetirementContext()
        try{
            retain(this);currentCoroutineContext().ensureActive()
            val actual=synchronized(lock){
                check(state==NativeIncompleteProofState.OPENING&&!stopped);state=NativeIncompleteProofState.ALLOCATING
                val j=SupervisorJob();job=j
                val s=CoroutineScope(j+Dispatchers.IO);scope=s
                s.async(negative+Deny(),start=CoroutineStart.LAZY){thread=Thread.currentThread();try{prove()}finally{thread=null}}
                    .also{task=it;state=NativeIncompleteProofState.PROVING}
            }
            actual.start();val original=actual.await()
            withContext(NonCancellable){actual.join();job!!.cancel();job!!.join()}
            currentCoroutineContext().ensureActive()
            val result=synchronized(lock){check(resources.isEmpty()&&!stopped);nativePermit=original
                work.producer.proofConfirmed()
                facts=NativeIncompleteTreeFacts(work.producer.root.rawName,nodeCount,"native-incomplete-v1:$original")
                NativeIncompleteTreePermit.issue(this).also{permit=it;state=NativeIncompleteProofState.CONFIRMED}}
            return Outcome.Success(result)
        }catch(t:Throwable){
            synchronized(lock){primary=t;state=NativeIncompleteProofState.UNKNOWN};work.producer.unknown()
            withContext(NonCancellable+Dispatchers.IO){
                abort();task?.join();job?.join()
                for(resource in synchronized(lock){resources.toList()})resource.closeNow()
            }
            if(t is CancellationException||t !is Exception)throw t
            return Outcome.Failed(Failure(FailureCode.IO,"Incomplete tree proof unconfirmed; actual owner retained"))
        }
    }
}
