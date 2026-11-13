package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.JobAdmissionCapture
import dev.muntedcrocodile.filexplorer.runtime.*
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicBoolean

enum class EditorAdmissionPhase { PREPARED, SUBMITTING, ADMITTED, REJECTED, UNKNOWN }
data class EditorAdmissionFacts(val attempt:String,val phase:EditorAdmissionPhase,val actualJob:JobId?)
data class EditorPreparedSaveFacts(val token:String,val draftRevision:Long,val input:EditorPrivateInputSummary,
    val policy:SavePolicy)

/** Application memory custody over the ORIGINAL runtime lease. Actual invocation capture is
 * inside withServices' engine task, not a caller context that task.await cannot propagate.
 * This is admission correlation ONLY: never single-consumer reservation or disposal proof. */
internal class EditorObservedAdmission(private val custody:ApplicationJobCustody,
    private val lease:JobCustodyLease,private val prepared:PreparedObservedSave,
    private val changed:(EditorAdmissionFacts)->Unit) {
    private val lock=Any()
    private val entered=AtomicBoolean(false)
    private var facts=EditorAdmissionFacts(prepared.token,EditorAdmissionPhase.PREPARED,null)
    fun snapshot()=synchronized(lock){facts}
    private fun update(phase:EditorAdmissionPhase,id:JobId?=null,contradiction:Boolean=false) {
        val value=synchronized(lock){
            if(facts.phase==EditorAdmissionPhase.ADMITTED&&phase==EditorAdmissionPhase.SUBMITTING)return
            if(!contradiction&&facts.phase in setOf(EditorAdmissionPhase.ADMITTED,EditorAdmissionPhase.REJECTED)&&phase==EditorAdmissionPhase.UNKNOWN)return
            facts=facts.copy(phase=phase,actualJob=id ?: facts.actualJob);facts
        }
        changed(value)
    }
    suspend fun submit(services:RuntimeServices,request:OperationRequest.ReplaceContent):Outcome<JobId> {
        fun refuse(code:FailureCode,message:String)=Outcome.Failed(Failure(code,message))
        if(services.jobCustody!==custody||services.custodyLease!==lease||request!=prepared.request)
            return refuse(FailureCode.CHANGED,"Observed admission belongs to another original runtime/preparation")
        if(!entered.compareAndSet(false,true))return refuse(FailureCode.AMBIGUOUS_OUTCOME,"Admission already attempted; never replay")
        update(EditorAdmissionPhase.SUBMITTING)
        var held=false
        try {
            val ready=custody.ready(lease);if(ready is Outcome.Failed){update(EditorAdmissionPhase.UNKNOWN);return ready}
            val hold=custody.hold(lease,prepared.token,request,emptySet(),exactInvocation=true,
                rejected={update(EditorAdmissionPhase.REJECTED)},resolved={update(EditorAdmissionPhase.ADMITTED,it)})
            if(hold is Outcome.Failed){update(EditorAdmissionPhase.UNKNOWN);return hold}
            held=true
            val returned=withContext(JobAdmissionCapture(attempted={custody.captureAttempt(lease,prepared.token,it)},
                rejected={custody.captureRefusal(lease,prepared.token,it)})) { prepared.submitOriginalInput(services.files,request) }
            if(returned is Outcome.Success){
                custody.returned(lease,prepared.token,returned.value)
                update(EditorAdmissionPhase.SUBMITTING,returned.value) // returned is not final saved acknowledgement
            }
            val confirmed=custody.reconcile(lease,prepared.token)
            if(confirmed is Outcome.Success&&returned is Outcome.Success&&confirmed.value!=returned.value){
                update(EditorAdmissionPhase.UNKNOWN,contradiction=true)
                return refuse(FailureCode.AMBIGUOUS_OUTCOME,"Actual invocation and returned IDs differ; input retained")
            }
            if(confirmed is Outcome.Failed)update(EditorAdmissionPhase.UNKNOWN)
            return confirmed
        }catch(cancel:CancellationException){
            withContext(NonCancellable){try{if(held)custody.reconcile(lease,prepared.token)}catch(_:Throwable){/* primary cancellation retained, actual custody still held */}}
            update(EditorAdmissionPhase.UNKNOWN);throw cancel
        }catch(_:Exception){
            withContext(NonCancellable){try{if(held)custody.reconcile(lease,prepared.token)}catch(_:Throwable){/* actual custody remains inspectable */}}
            update(EditorAdmissionPhase.UNKNOWN)
            return refuse(FailureCode.AMBIGUOUS_OUTCOME,"Actual observed admission unavailable; original facts retained, never replay")
        }
    }
    suspend fun reconcile():Outcome<JobId> {
        if(!entered.get())return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Preparation has not attempted admission"))
        return custody.reconcile(lease,prepared.token)
    }
}
