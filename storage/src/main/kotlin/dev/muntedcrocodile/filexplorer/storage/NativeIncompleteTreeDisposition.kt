package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Physical acknowledgement ONLY. Original Engine owns durable intent/completion;
 * neither ticket facts nor this actor can grant data, admission or archive release. */
class NativeIncompleteTreeDisposition internal constructor(private val session:ManagedTreeCatalogSession,
    private val work:NativeTreeSourceWork,private val permit:NativeIncompleteTreePermit,
    private val privateTicket:Any,private val closeActual:(Long)->Int){
    private val lock=Any();private val closure=Mutex()
    private var state=PrivateDispositionState.OPENING
    private var job:CompletableJob?=null;private var task:Deferred<Unit>?=null
    private val resources=ArrayList<PrivateIoResource>()
    private var stopped=false;private var primary:Throwable?=null
    private var outcome:Outcome<Unit>?=null;private var acknowledgement:Outcome<Unit>?=null
    private var publicationAttempted=false
    @Volatile private var thread:Thread?=null
    private class Deny:AbstractCoroutineContextElement(Key),NegativeRetirementContext{companion object Key:CoroutineContext.Key<Deny>}
    init{session.namespace.member.gate.retainIncompleteDisposition(this)}
    internal fun onOperationThread()=thread===Thread.currentThread()
    fun snapshot()=synchronized(lock){PrivateDispositionSnapshot(state,(outcome as? Outcome.Failed)?.failure)}
    internal fun verifyOriginal(actual:NativeTreeSourceWork):Outcome<Unit> = synchronized(lock){
        if(actual!==work)failed("Foreign incomplete disposition")else acknowledgement?:failed("Incomplete physical acknowledgement pending")}
    private fun failed(message:String)=Outcome.Failed(Failure(FailureCode.IO,message))
    private fun unknown(t:Throwable){synchronized(lock){if(primary==null)primary=t;state=PrivateDispositionState.UNKNOWN;outcome=failed("Original incomplete disposition unconfirmed; no replay")};work.producer.unknown()}
    private fun checkpoint(units:Int){checkNotNull(task).ensureActive();check(work.chargeMetadata(units));checkNotNull(task).ensureActive()}
    private fun resource():PrivateIoResource{
        val r=PrivateIoResource(session.namespace.member.gate,closeActual=closeActual)
        synchronized(lock){check(resources.isEmpty());resources+=r} // BEFORE Native allocation.
        session.namespace.member.gate.reserve(r);return r
    }
    private fun settle(r:PrivateIoResource){
        if(r.closeNow() is Outcome.Failed)error("Actual incomplete disposition close retained")
        synchronized(lock){check(resources.remove(r))}
    }
    private fun dispose(){
        synchronized(session.namespace.member.gate.monitor){session.validateIncomplete(work,permit)}
        val native=permit.opening.nativePermit(permit)
        val nodes=work.producer.incompleteNodes() // Original issuer index, not caller facts.
        checkpoint(256);nativeResult(NativePrivateIo.treeIncompleteDisposeBegin0(session.native,native))
        // Revalidate all original metadata/child sets before the first unlink.
        // No regular-file data FD or hash/read is acquired by this path.
        for(node in nodes){
            val cost=NativePrivateIo.treeWork0(node);check(cost>0);checkpoint(Math.addExact(cost,256))
            val r=resource()
            synchronized(session.namespace.member.gate.monitor){session.validateIncomplete(work,permit)}
            nativeResult(NativePrivateIo.treeIncompleteValidate0(session.native,native,r.token,node));settle(r)
        }
        synchronized(lock){state=PrivateDispositionState.DISPOSING}
        for(node in nodes){
            val cost=NativePrivateIo.treeWork0(node);check(cost>0);checkpoint(Math.addExact(cost,256))
            val r=resource()
            synchronized(session.namespace.member.gate.monitor){session.validateIncomplete(work,permit)}
            nativeResult(NativePrivateIo.treeIncompleteRemove0(session.native,native,r.token,node));settle(r)
        }
        checkpoint(256)
        synchronized(session.namespace.member.gate.monitor){session.validateIncomplete(work,permit)}
        nativeResult(NativePrivateIo.treeIncompleteRetire0(session.native,native))
        synchronized(lock){state=PrivateDispositionState.DISPOSED;outcome=Outcome.Success(Unit)}
    }
    internal suspend fun start(retain:(NativeIncompleteTreeDisposition)->Unit):Outcome<Unit>{
        val negative=currentCoroutineContext().negativeRetirementContext()
        try{
            retain(this);currentCoroutineContext().ensureActive()
            val actual=synchronized(lock){
                check(!stopped&&task==null)
                val j=SupervisorJob();job=j
                val scope=CoroutineScope(j+Dispatchers.IO)
                scope.async(negative+Deny(),start=CoroutineStart.LAZY){
                    thread=Thread.currentThread()
                    try{dispose()}catch(t:Throwable){unknown(t);throw t}finally{thread=null}
                }.also{task=it}
            }
            actual.start();actual.await()
            return closeAndJoin()
        }catch(t:Throwable){
            if(synchronized(lock){task==null})unknown(t)
            withContext(NonCancellable+Dispatchers.IO){if(closeAndJoin() is Outcome.Failed){if(synchronized(lock){outcome==null})unknown(t);t.addSuppressed(java.io.IOException("Original incomplete disposition held"))}}
            if(t is CancellationException||t !is Exception)throw t
            return failed("Original incomplete disposition held; no replay")
        }
    }
    fun abort(){val actual=synchronized(lock){stopped=true;job};actual?.cancel()}
    suspend fun closeAndJoin():Outcome<Unit>{
        if(onOperationThread()||work.onOperationThread()||currentCoroutineContext().fold(false){v,e->v||e is NegativeRetirementContext})
            return failed("Cannot retire incomplete disposition from owned work")
        return withContext(NonCancellable+Dispatchers.IO){closure.withLock{
            acknowledgement?.let{return@withLock it}
            abort();synchronized(lock){task}?.join();synchronized(lock){job}?.let{it.cancel();it.join()}
            var good=true
            for(r in synchronized(lock){resources.toList()})if(r.closeNow() is Outcome.Failed)good=false
            val result=synchronized(lock){outcome}
            if(!good||result !is Outcome.Success)return@withLock failed("Incomplete task/resources/effect remains unconfirmed")
            if(publicationAttempted)return@withLock failed("Incomplete retirement publication retained")
            publicationAttempted=true
            try{
                synchronized(session.namespace.member.gate.monitor){session.confirmIncomplete(this@NativeIncompleteTreeDisposition,work);session.namespace.member.gate.retireIncompleteDisposition(this@NativeIncompleteTreeDisposition)}
                Outcome.Success(Unit).also{synchronized(lock){acknowledgement=it}}
            }catch(t:Throwable){unknown(t);synchronized(session.namespace.member.gate.monitor){session.namespace.member.gate.failedClose()};failed("Incomplete retirement publication retained")}
        }}
    }
}
