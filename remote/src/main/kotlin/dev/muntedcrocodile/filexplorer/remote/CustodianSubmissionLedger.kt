// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.NegativeRetirementContext
import dev.muntedcrocodile.filexplorer.core.negativeRetirementContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import java.io.IOException
import java.util.IdentityHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

private val custodianSubmissionDependency=ThreadLocal<CustodianSubmissionLedger?>()
/** Negative only. Empty/false supplies no join, no-effect or admission proof. */
fun hasCustodianSubmissionRetirementDependencyOnCurrentThread():Boolean=custodianSubmissionDependency.get()!=null
private class CustodianSubmissionDependency(val owner:CustodianSubmissionLedger):
    AbstractCoroutineContextElement(Key),ThreadContextElement<CustodianSubmissionLedger?>,NegativeRetirementContext {
    companion object Key:CoroutineContext.Key<CustodianSubmissionDependency>
    override fun updateThreadContext(context:CoroutineContext)=custodianSubmissionDependency.get().also{custodianSubmissionDependency.set(owner)}
    override fun restoreThreadContext(context:CoroutineContext,oldState:CustodianSubmissionLedger?){custodianSubmissionDependency.set(oldState)}
}
internal enum class CustodianSubmissionPhase { RESERVED, CONSTRUCTING, SENDING, SUBMITTED, UNKNOWN }
internal data class CustodianSubmissionFacts(val type:Int,val payloadBytes:Int,val phase:CustodianSubmissionPhase,
    val serial:Long?,val taskCaptured:Boolean,val workJoined:Boolean,val receiverUnknown:Boolean)
/** Opaque original request identity. No Written/FULL, response, source or App authority. */
internal class CustodianSubmission private constructor(internal val owner:CustodianSubmissionLedger,
    internal val type:Int,internal val payloadBytes:Int) {
    internal companion object {
        fun reserve(owner:CustodianSubmissionLedger,type:Int,size:Int)=CustodianSubmission(owner,type,size)
    }
}

/** Bounded LOCAL transport/task custody. The production opening supplies ONLY its
 * SAME retained work Job, actual fixed IO.send and pure close signal. Scripted
 * instances cannot resolve membership in that opening or mint ingress receipts.
 * There is deliberately no ids/facts lookup, replay, implicit eviction or remote
 * ACK here. The original protocol/journal owner must retain these rows separately.
 */
internal class CustodianSubmissionLedger {
    private class Row(val actual:CustodianSubmission) {
        var phase=CustodianSubmissionPhase.RESERVED
        var payload:ByteArray?=null
        var scope:CompletableJob?=null
        var task:Deferred<CustodianSend>?=null
        var result:CustodianSend?=null
        var primary:Throwable?=null
        var receiverUnknown=false
        var constructionUnknown=false
        var joined=false
    }
    private val lock=Any()
    private val rows=IdentityHashMap<CustodianSubmission,Row>()
    private val constructing=MutableStateFlow(0)
    private var stopped=false
    private fun row(actual:CustodianSubmission)=synchronized(lock){
        if(actual.owner!==this)throw IOException("Foreign custodian submission")
        rows[actual]?:throw IOException("Unknown custodian submission")
    }
    fun inspect(actual:CustodianSubmission):CustodianSubmissionFacts {
        val original=row(actual)
        return synchronized(lock){CustodianSubmissionFacts(actual.type,actual.payloadBytes,original.phase,
            when(val result=original.result){is CustodianSend.Submitted->result.serial;is CustodianSend.Unknown->result.serial;null->null},
            original.task!=null,original.joined,original.receiverUnknown)}
    }
    fun retained():List<CustodianSubmission> = synchronized(lock){rows.keys.toList()}
    fun originalFailure(actual:CustodianSubmission):Throwable? {val original=row(actual);return synchronized(lock){original.primary}}
    /** Nonblocking pure fence; cancellation/native work happens outside monitors. */
    fun stop()=synchronized(lock){stopped=true}
    suspend fun awaitConstruction(){constructing.first{it==0}}
    fun constructionKnown():Boolean=synchronized(lock){constructing.value==0&&rows.values.none{it.constructionUnknown||it.receiverUnknown}}
    private suspend fun dependency()=hasCustodianSubmissionRetirementDependencyOnCurrentThread()||
        currentCoroutineContext()[CustodianSubmissionDependency]!=null
    private fun <T> onThread(action:()->T):T {
        val previous=custodianSubmissionDependency.get();custodianSubmissionDependency.set(this)
        try{return action()}finally{custodianSubmissionDependency.set(previous)}
    }
    /** One fixed request, indexed before copy/retainer/Job/task construction. Retainer
     * and task builders execute outside every ownership/output/stream monitor.
     * No caller Job/dispatcher/positive use is copied into the actual producer.
     */
    suspend fun submit(parent:Job,type:Int,payload:ByteArray,retain:(CustodianSubmission)->Unit,
        signalClose:()->Unit,send:(Int,ByteArray)->CustodianSend):CustodianSend {
        if(dependency())throw IOException("Custodian submission producer reentry refused")
        // Size/direction checks are pure; own bounded bytes BEFORE content parsing.
        require(type!=1&&CustodianS8Wire.validLength(type,payload.size.toLong(),true))
        val negatives=currentCoroutineContext().negativeRetirementContext()
        val actual=CustodianSubmission.reserve(this,type,payload.size)
        val original=Row(actual)
        synchronized(lock){
            if(stopped||rows.size>=64)throw IOException("Custodian submission capacity/admission refused")
            rows[actual]=original;constructing.value=constructing.value+1
        }
        val task:Deferred<CustodianSend>
        try {
            onThread {
                val owned=payload.copyOf()
                // Validate exact owned client values before invoking any effect.
                CustodianS8Wire.encodeClient(type,1,owned)
                synchronized(lock){original.payload=owned;original.phase=CustodianSubmissionPhase.CONSTRUCTING}
                try{retain(actual)}catch(primary:Throwable){synchronized(lock){original.receiverUnknown=true};throw primary}
            }
            task=onThread {
                val scope=SupervisorJob(parent)
                synchronized(lock){original.scope=scope}
                CoroutineScope(scope+Dispatchers.IO).async(negatives+CustodianSubmissionDependency(this),start=CoroutineStart.LAZY){
                    try {
                        currentCoroutineContext().ensureActive()
                        synchronized(lock){if(stopped)throw IOException("Custodian submission stopped");original.phase=CustodianSubmissionPhase.SENDING}
                        val result=send(type,checkNotNull(original.payload))
                        synchronized(lock){original.result=result;original.phase=if(result is CustodianSend.Submitted)CustodianSubmissionPhase.SUBMITTED else CustodianSubmissionPhase.UNKNOWN}
                        if(result is CustodianSend.Unknown)signalClose()
                        result
                    }catch(primary:Throwable){
                        synchronized(lock){if(original.primary==null)original.primary=primary;original.phase=CustodianSubmissionPhase.UNKNOWN}
                        signalClose();throw primary
                    }
                }.also{captured->
                    synchronized(lock){original.task=captured}
                    // Also runs when a LAZY task is cancelled before entering its body.
                    captured.invokeOnCompletion{failure->
                        synchronized(lock){
                            if(original.result==null){
                                original.phase=CustodianSubmissionPhase.UNKNOWN
                                if(original.primary==null)original.primary=failure
                            }
                        }
                        scope.complete()
                    }
                }
            }
        }catch(primary:Throwable){
            synchronized(lock){if(original.primary==null)original.primary=primary;original.phase=CustodianSubmissionPhase.UNKNOWN;original.constructionUnknown=true}
            signalClose();throw primary
        }finally{synchronized(lock){constructing.value=constructing.value-1}}
        task.start()
        try{return task.await()}
        catch(primary:CancellationException){
            // Signal and cancel the SAME captured producer outside all monitors.
            // Awaiter cancellation is never producer/child/task join proof.
            signalClose();task.cancel(primary)
            throw primary
        }
    }
    /** Read-only actual producer+scope settlement, independent of remote outcome.
     * Never requests close, cancels work, changes UNKNOWN or removes a row.
     */
    suspend fun join(actual:CustodianSubmission):Boolean {
        if(dependency())return false // BEFORE waiting/NC/mutex, including naked NC
        val original=row(actual)
        awaitConstruction()
        val task=synchronized(lock){original.task}?:return false
        task.join()
        val scope=synchronized(lock){original.scope}?:return false
        scope.join()
        return synchronized(lock){
            if(original.constructionUnknown||original.receiverUnknown)false
            else {original.joined=true;true}
        }
    }
    fun transportResult(actual:CustodianSubmission):CustodianSend? {
        val original=row(actual);return synchronized(lock){original.result}
    }
}
