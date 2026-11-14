// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.NegativeRetirementContext
import dev.muntedcrocodile.filexplorer.core.negativeRetirementContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

private val custodianOpeningDependency=ThreadLocal<CustodianSshjOpening?>()
/** Negative only; false never proves independent work or positive retirement. */
fun hasCustodianOpeningRetirementDependencyOnCurrentThread():Boolean=custodianOpeningDependency.get()!=null

private class CustodianOpeningDependency(val owner:CustodianSshjOpening):
    AbstractCoroutineContextElement(Key),ThreadContextElement<CustodianSshjOpening?>,NegativeRetirementContext {
    companion object Key:CoroutineContext.Key<CustodianOpeningDependency>
    override fun updateThreadContext(context:CoroutineContext):CustodianSshjOpening?=
        custodianOpeningDependency.get().also{custodianOpeningDependency.set(owner)}
    override fun restoreThreadContext(context:CoroutineContext,oldState:CustodianSshjOpening?){custodianOpeningDependency.set(oldState)}
}
internal enum class CustodianOpeningSettlement { LOCAL_WORK_AND_IO_CONFIRMED, HELD }
internal data class CustodianOpeningFacts(val producerCaptured:Boolean,val retirementCaptured:Boolean,val workJoined:Boolean,val stopped:Boolean,val unknown:Boolean,val io:CustodianIoFacts?)

/** NEW actual coroutine opening above the IO/thread facets. Pure construction and
 * original retention precede every Scope/Job/task/IO allocation. No caller Job,
 * dispatcher or positive use is inherited; original producer negatives are copied
 * only into its task, never installed permanently in the base scope.
 *
 * Local joined work/IO is not original route publication ACK, remote source death,
 * authenticated FXC3/controller ingress or namespace/mapped authority. Unselected. */
internal class CustodianSshjOpening private constructor(private val profile:SftpProfile,private val hooks:Hooks) {
    internal class Hooks(val io:CustodianSshjIo.Hooks?=null,val beforeProducerTask:()->Unit={})
    companion object {
        fun capture(profile:SftpProfile,retain:(CustodianSshjOpening)->Unit)=capture(profile,Hooks(),retain)
        internal fun captureForHostProof(profile:SftpProfile,hooks:Hooks,retain:(CustodianSshjOpening)->Unit)=capture(profile,hooks,retain)
        private fun capture(profile:SftpProfile,hooks:Hooks,retain:(CustodianSshjOpening)->Unit):CustodianSshjOpening {
            val actual=CustodianSshjOpening(profile,hooks)
            val previous=custodianOpeningDependency.get();custodianOpeningDependency.set(actual)
            try{retain(actual)}catch(primary:Throwable){actual.unknown.set(true);actual.firstFailure.compareAndSet(null,primary);actual.requestClose();throw primary}
            finally{custodianOpeningDependency.set(previous)}
            return actual
        }
    }
    private val lock=Any();private val retirement=Mutex()
    private val stopped=AtomicBoolean();private val unknown=AtomicBoolean();private val firstFailure=AtomicReference<Throwable?>()
    private val producerFailure=AtomicReference<Throwable?>()
    private var workJob:CompletableJob?=null
    private var openTask:Deferred<Unit>?=null
    private var openAttempted=false
    private var producerConstructionUnknown=false
    private val constructing=MutableStateFlow(false)
    private var ioProductionEntered=false
    @Volatile private var io:CustodianSshjIo?=null
    private var closeJob:CompletableJob?=null
    private var closeTask:Deferred<CustodianOpeningSettlement>?=null
    private var retirementConstructionUnknown=false
    private var workJoined=false
    fun inspect()=synchronized(lock){CustodianOpeningFacts(openTask!=null,closeTask!=null,workJoined,stopped.get(),unknown.get()||producerConstructionUnknown||retirementConstructionUnknown,io?.inspect())}
    fun originalFailure():Throwable?=firstFailure.get()
    /** Pure nonblocking signal, including when invoked inside an IO monitor.
     * Starting/cancelling/joining the actual retirement task happens outside it. */
    fun requestClose(){stopped.set(true);io?.requestClose()}
    private suspend fun dependency()=hasCustodianOpeningRetirementDependencyOnCurrentThread()||
        hasCustodianIoRetirementDependencyOnCurrentThread()||currentCoroutineContext()[CustodianOpeningDependency]!=null

    suspend fun open(before:(CustodianIoStage)->Unit={}) {
        if(dependency())throw IOException("Custodian opening producer reentry refused")
        val negatives=currentCoroutineContext().negativeRetirementContext()
        val producerContext=negatives+CustodianOpeningDependency(this)
        synchronized(lock){
            if(stopped.get()||openAttempted||unknown.get())throw IOException("Custodian opening admission refused")
            openAttempted=true;constructing.value=true
        }
        // Job/task constructors (including possible negative context-element copy
        // hooks) run OUTSIDE the ownership monitor. Closing waits this actual
        // producer-construction stage; missing task is never an empty-work proof.
        val previous=custodianOpeningDependency.get();custodianOpeningDependency.set(this)
        val task=try{
                val job=SupervisorJob();synchronized(lock){workJob=job}
                hooks.beforeProducerTask()
                CoroutineScope(job+Dispatchers.IO).async(producerContext,start=CoroutineStart.LAZY){
                    try{
                        if(stopped.get())throw IOException("Custodian opening stopped before IO producer")
                        synchronized(lock){ioProductionEntered=true}
                        val actual=if(hooks.io==null)CustodianSshjIo.capture(profile){io=it}
                            else CustodianSshjIo.captureForHostProof(profile,hooks.io){io=it}
                        if(stopped.get())throw IOException("Custodian opening stopped before IO")
                        actual.open(before)
                    }catch(primary:Throwable){
                        producerFailure.compareAndSet(null,primary)
                        firstFailure.compareAndSet(null,primary);requestClose()
                        // No source IO/stream/registry monitor is held here.
                        startRetirement();throw primary
                    }
                }.also{synchronized(lock){openTask=it}}
            }catch(primary:Throwable){synchronized(lock){producerConstructionUnknown=true};firstFailure.compareAndSet(null,primary);requestClose();startRetirement();throw primary}
            finally{constructing.value=false;custodianOpeningDependency.set(previous)}
        task.start()
        try{task.await()}
        catch(primary:CancellationException){
            // Preserve caller cancellation; signal the SAME independent producer.
            // Its actual joins, not the cancelled waiter, establish retirement.
            requestClose();task.cancel(primary);startRetirement()
            // Closing the original scope can race Deferred's exceptional
            // publication. Preserve its captured original producer Throwable for
            // an active waiter; never replace a cancelled caller's primary.
            if(currentCoroutineContext().isActive)producerFailure.get()?.let{throw it}
            throw primary
        }
    }
    /** Captures an independent cleanup Job+LAZY task before start. No historical
     * Editor/producer negatives are replayed into unrelated later cleanup. Its own
     * negative marker guards callback/self retirement, including naked NC. */
    private fun startRetirement():Deferred<CustodianOpeningSettlement>? {
        requestClose()
        val pair=synchronized(lock){
            closeTask?.let{return it}
            if(retirementConstructionUnknown)return null
            try{
                val job=SupervisorJob();closeJob=job
                val task=CoroutineScope(job+Dispatchers.IO).async(CustodianOpeningDependency(this),start=CoroutineStart.LAZY){
                    constructing.first{!it}
                    val original=synchronized(lock){workJob}
                    original?.cancel(producerFailure.get() as? CancellationException) // handlers outside ownership monitor
                    val actual=io
                    // Raw-first close unblocks real blocking producer IO before
                    // joining the actual work scope. Closing has its OWN scope.
                    val ioKnown=try{actual?.settleIo()}catch(primary:Throwable){unknown.set(true);firstFailure.compareAndSet(null,primary);null}
                    original?.join()
                    synchronized(lock){workJoined=true}
                    // IO may have been captured by the old producer after the
                    // first snapshot. Stop admission before capture, then resolve
                    // that SAME late component only after actual producer join.
                    val returned=io
                    val known=if(returned!==actual)try{returned?.settleIo()}catch(primary:Throwable){unknown.set(true);firstFailure.compareAndSet(null,primary);null} else ioKnown
                    val noIo=synchronized(lock){!ioProductionEntered}
                    if(!unknown.get()&&!producerConstructionUnknown&&
                        ((returned==null&&noIo)||known==CustodianIoSettlement.IO_AND_SSHJ_THREADS_CONFIRMED))
                        CustodianOpeningSettlement.LOCAL_WORK_AND_IO_CONFIRMED else CustodianOpeningSettlement.HELD
                }
                closeTask=task
                task to job
            }catch(primary:Throwable){retirementConstructionUnknown=true;firstFailure.compareAndSet(null,primary);return null}
        }
        pair.first.start()
        return pair.first
    }
    /** Complete original work scope + actual cleanup task AND cleanup scope joins.
     * A cancelled awaiter cannot cancel/discard that actual retirement task. A
     * completed HELD observation can be drained later without retrying raw/native
     * closes: the SAME IO ledger retains all sticky uncertain close attempts. */
    suspend fun closeAndJoin():CustodianOpeningSettlement {
        if(dependency())return CustodianOpeningSettlement.HELD // BEFORE NC/mutex/dispatch/signalling
        return retirement.withLock {
            val actual=startRetirement()?:return@withLock CustodianOpeningSettlement.HELD
            val result=actual.await()
            actual.join()
            val scope=synchronized(lock){closeJob}
            scope?.complete();scope?.join()
            synchronized(lock){
                if(closeTask===actual&&result==CustodianOpeningSettlement.HELD){closeTask=null;closeJob=null}
            }
            result
        }
    }
}
