package dev.muntedcrocodile.filexplorer.storage
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
/** Actual once-only reverse-tree mutation owner. Catalog durability/job-scope proof
 * remains at the private caller. No caller path, manifest copy or null-consumer grant. */
class ManagedTreeDisposition internal constructor(private val session:ManagedTreeCatalogSession,
    private val producer:PrivateArchiveTreeProducer,private val manifest:PrivateArchiveTreeManifest,
    private val dispositionTicket:Any,private val consumer:Long,
    private val closeActual:(Long)->Int=NativePrivateIo::closeSlot0) {
    private val closure=Mutex()
    private var retirementAttempted=false
    @Volatile private var fullAcknowledgement:Outcome<Unit>?=null
    private val lock=Any();private var state=PrivateDispositionState.OPENING
    private var result:Outcome<Unit>?=null;private var primary:Throwable?=null
    @Volatile private var actualThread:Thread?=null
    internal fun onOperationThread()=actualThread===Thread.currentThread()
    private var scopeJob:CompletableJob?=null;private var task:Deferred<Unit>?=null;private var stopped=false
    internal val resources=ArrayList<PrivateIoResource>()
    private class Marker(val owner:ManagedTreeDisposition):AbstractCoroutineContextElement(Key),NegativeRetirementContext{companion object Key:CoroutineContext.Key<Marker>}
    init{session.namespace.member.gate.retainTreeDisposition(this)}
    internal fun verifyOriginal(p:PrivateArchiveTreeProducer,m:PrivateArchiveTreeManifest):Outcome<Unit>{
        if(producer!==p||manifest!==m)return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Foreign TREE disposition owner"))
        return fullAcknowledgement?:Outcome.Failed(Failure(FailureCode.IO,"Original TREE task/retirement acknowledgement pending"))
    }
    fun snapshot()=synchronized(lock){PrivateDispositionSnapshot(state,(result as? Outcome.Failed)?.failure)}
    internal suspend fun start(retain:(ManagedTreeDisposition)->Unit):Outcome<Unit>{
        val negative=currentCoroutineContext().negativeRetirementContext()
        try{
            retain(this);synchronized(lock){check(!stopped&&task==null)}
            val job=SupervisorJob();synchronized(lock){scopeJob=job};val scope=CoroutineScope(job+Dispatchers.IO)
            val actual=scope.async(negative+Marker(this),start=CoroutineStart.LAZY){
                actualThread=Thread.currentThread()
                try{
                    for(e in manifest.entries.asReversed()){
                        val r=PrivateIoResource(session.namespace.member.gate,closeActual=closeActual)
                        synchronized(session.namespace.member.gate.monitor){
                            session.validateOriginal();producer.requireDisposableManifest(manifest)
                            synchronized(lock){check(!stopped);state=PrivateDispositionState.DISPOSING}
                            resources+=r;session.namespace.member.gate.reserve(r)
                            nativeResult(NativePrivateIo.treeRemove0(session.native,consumer,r.token,e.index))
                        }
                        if(r.closeNow() is Outcome.Failed)error("Actual TREE disposition close unconfirmed")
                    }
                    synchronized(session.namespace.member.gate.monitor){
                        nativeResult(NativePrivateIo.treeRetire0(session.native,consumer))
                        synchronized(lock){state=PrivateDispositionState.DISPOSED;result=Outcome.Success(Unit)}
                    }
                }catch(t:Throwable){for(r in resources)r.closeNow();unknown(t);if(t is CancellationException)throw t}
                finally{actualThread=null}
            }
            synchronized(lock){task=actual};actual.start();actual.await();closeAndJoin()
            return synchronized(lock){result?:Outcome.Failed(Failure(FailureCode.IO,"Original TREE disposition result unavailable"))}
        }catch(t:Throwable){
            if(synchronized(lock){task==null})unknown(t)
            withContext(NonCancellable){if(closeAndJoin() is Outcome.Failed)t.addSuppressed(java.io.IOException("Original TREE disposition retained"))}
            throw t
        }
    }
    private fun unknown(t:Throwable)=synchronized(lock){if(primary==null)primary=t;state=PrivateDispositionState.UNKNOWN;result=Outcome.Failed(Failure(FailureCode.IO,"Original TREE disposition unconfirmed; no retry"))}
    suspend fun closeAndJoin():Outcome<Unit>{
        if(onOperationThread()||currentCoroutineContext()[Marker]?.owner===this)return Outcome.Failed(Failure(FailureCode.IO,"Cannot join TREE disposition from itself"))
        return withContext(NonCancellable+Dispatchers.IO){closure.withLock{
            val actual=synchronized(lock){stopped=true;task};actual?.join();synchronized(lock){scopeJob}?.let{it.cancel();it.join()}
            val known=synchronized(lock){result?:Outcome.Failed(Failure(FailureCode.IO,"TREE disposition acquisition unconfirmed"))}
            if(known is Outcome.Success && !retirementAttempted){
                retirementAttempted=true
                try{synchronized(session.namespace.member.gate.monitor){try{session.confirmDisposition(this@ManagedTreeDisposition,producer);session.namespace.member.gate.retireTreeDisposition(this@ManagedTreeDisposition)}catch(t:Throwable){session.namespace.member.gate.failedClose();throw t}}}catch(t:Throwable){
                    unknown(t);synchronized(session.namespace.member.gate.monitor){session.namespace.member.gate.failedClose()}
                    return@withLock synchronized(lock){result!!}
                }
            }
            if(known is Outcome.Success)fullAcknowledgement=known
            known
        }}
    }
}
