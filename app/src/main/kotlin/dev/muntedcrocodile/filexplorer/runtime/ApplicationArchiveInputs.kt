package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import kotlinx.coroutines.*
import java.util.IdentityHashMap

/** Inspection contains no prepared capability, Native grant, debit or cleanup permission. */
data class ArchiveRecoveryInputFacts(val id:String,val preparation:ManagedInputStatus?,val sourceScope:ArchiveManagedSourceState?,
    val job:JobId?,val recoveryBytesCharged:Boolean,val retired:Boolean,val sourceDisposed:Boolean,val uncertain:Boolean)

/** Original Application registry, never a reconstructed store view. Rows own exact objects
 * before each asynchronous delivery. The only quota release path is the original Engine's
 * opaque post-Native/post-durable retirement event. Unknown rows are never evicted. */
internal class ApplicationArchiveInputs(private val infrastructure:ApplicationInfrastructure,
    private val resident:ApplicationResidentJobs) {
    private class Row(val actor:RuntimeArchives,val id:String,val output:PrivateArchiveOutput,
        val lease:ApplicationResidentJobs.Lease,val pool:ArchivePrivateContents,val store:ArchiveAdmissionStore) {
        var debit:ArchiveExternalCacheDebit?=null
        var borrow:ArchiveManagedCopySource?=null
        var preparation:ManagedInputPreparation?=null
        var prepared:PreparedManagedInput?=null
        var attemptedRecord:ArchiveAdmission?=null
        var job:JobId?=null
        var retired:ManagedInputRetirement?=null
        var debitReleased=false
        var sourceDisposed=false
        var removal:ArchiveAdmissionRemoval?=null
        var uncertain=false
        var attempted=false
        val reviews=IdentityHashMap<ManagedInputDiscardReview,Boolean>()
    }
    private val monitor=Any()
    private val rows=ArrayList<Row>()
    private fun verify(actor:RuntimeArchives,lease:ApplicationResidentJobs.Lease,store:ArchiveAdmissionStore)=
        infrastructure.residentArchives.verifyActor(actor,lease,store)
    private fun row(actor:RuntimeArchives,id:String)=synchronized(monitor){rows.singleOrNull{it.actor===actor&&it.id==id}}
    internal fun hasRows(actor:RuntimeArchives)=synchronized(monitor){rows.any{it.actor===actor}}
    internal fun facts(actor:RuntimeArchives):List<ArchiveRecoveryInputFacts> {
        val actual=synchronized(monitor){rows.filter{it.actor===actor}}
        return actual.map{row->
            val captured=synchronized(monitor){Triple(row.preparation,row.borrow,row.job)}
            val preparation=captured.first?.snapshot();val borrow=captured.second?.snapshot()?.state
            synchronized(monitor){ArchiveRecoveryInputFacts(row.id,preparation,borrow,captured.third,
                row.debit!=null&&!row.debitReleased,row.retired!=null,row.sourceDisposed,row.uncertain)}
        }
    }
    private fun publish(row:Row,record:ArchiveAdmission):ArchiveAdmission {
        synchronized(monitor){row.attemptedRecord=record} // Retained even if durable publication fails.
        return row.store.upsert(record)
    }
    internal suspend fun submit(actor:RuntimeArchives,id:String,output:PrivateArchiveOutput,
        lease:ApplicationResidentJobs.Lease,store:ArchiveAdmissionStore,destination:Location,
        binding:DirectoryBinding?,observed:ObservedPathConsent?):Outcome<JobId> {
        verify(actor,lease,store)
        check(actor.ownsNativeOutput(id,output))
        // A preflight is only an early refusal. The actual Engine still validates the full
        // original target facts and admission at its own effect position.
        when(val inspected=lease.files.inspect(destination)) { is Outcome.Failed->return inspected;is Outcome.Success->Unit }
        val pool=resident.archivePoolFor(lease)
        val source=output.source().let{StrictReadRequest(it,1).owned().source}
        val size=(source.expected.sizeBytes as? Metadata.Reported)?.value
            ?:return failed(FailureCode.UNSUPPORTED,"Original archive seal count unavailable")
        if(size !in 0..4L*1024*1024*1024)return failed(FailureCode.UNSUPPORTED,"Archive recovery copy exceeds bound")
        val target=ownedApplicationRequest(OperationRequest.Copy(listOf(source),destination,
            TransferOptions(CopyVerification.SHA256_READ_BACK,false,false),expectedDestinationDirectory=binding,
            observedPath=observed,destinationRawName="pending")) as OperationRequest.Copy
        val actual=synchronized(monitor){
            if(rows.size>=64||rows.any{it.actor===actor&&it.id==id})return failed(FailureCode.CONFLICT,"Original archive recovery custody full or already reserved")
            Row(actor,id,output,lease,pool,store).also{rows+=it}
        }
        try {
            pool.reserveManagedCopyBytes(size){debit->synchronized(monitor){check(actual.debit==null);actual.debit=debit}}
            var sealed:PreparedManagedInput?=null
            val copied=output.withManagedCopySource({borrow->
                synchronized(monitor){check(actual.borrow==null);actual.borrow=borrow}
                check(borrow.request.source==source&&borrow.sizeBytes==size)
                val request=target.copy(destinationRawName=borrow.rawName)
                val record=ArchiveAdmission(id,ownedApplicationRequest(request) as OperationRequest.Copy,AdmissionPhase.PREPARING_MANAGED,
                    attemptPolicy=lease.policy.mutationGuarantee,managed=ArchiveManagedCopyFacts(source,borrow.rawName,size,borrow.sha256,
                        observedOrigin=output.sourceOrigins.any{it is ArchiveSourceOrigin.Observed}))
                publish(actual,record) // Original full target intent durable BEFORE distinct production.
            }){borrow->
                val prepared=lease.prepareArchiveInput(borrow.request,borrow.admission,{preparation->
                    synchronized(monitor){check(actual.preparation==null);actual.preparation=preparation}
                    val record=checkNotNull(actual.attemptedRecord)
                    publish(actual,record.copy(managed=checkNotNull(record.managed).copy(inputRef=preparation.ref)))
                }){prepared->
                    // SAME actual Engine result captured INSIDE its lease action, before
                    // a caller cancellation can discard successful withContext delivery.
                    synchronized(monitor){check(actual.prepared==null);actual.prepared=prepared}
                }
                if(prepared is Outcome.Failed)return@withManagedCopySource prepared
                val cap=(prepared as Outcome.Success).value
                val seal=cap.seal
                val before=checkNotNull(actual.attemptedRecord)
                val facts=checkNotNull(before.managed).copy(inputRef=seal.ref,preparedSha256=seal.sha256,preparedSizeBytes=seal.sizeBytes)
                if(seal.sha256!=borrow.sha256||seal.sizeBytes!=borrow.sizeBytes||seal.source.location==source.location){
                    synchronized(monitor){actual.uncertain=true}
                    publish(actual,before.copy(phase=AdmissionPhase.UNKNOWN,managed=facts))
                    return@withManagedCopySource failed(FailureCode.CHANGED,"Actual managed seal differs from original archive seal; both copies retained")
                }
                publish(actual,before.copy(request=before.request.copy(sources=listOf(seal.source)),managed=facts))
                sealed=cap
                Outcome.Success(Unit)
            }
            if(copied is Outcome.Failed){
                synchronized(monitor){actual.uncertain=true}
                actual.attemptedRecord?.let{publish(actual,it.copy(phase=AdmissionPhase.UNKNOWN))}
                return copied
            }
            check(actual.borrow?.snapshot()?.state==ArchiveManagedSourceState.CLOSED)
            val cap=checkNotNull(sealed)
            val ready=publish(actual,checkNotNull(actual.attemptedRecord).copy(phase=AdmissionPhase.MANAGED_READY))
            publish(actual,ready.copy(phase=AdmissionPhase.SUBMITTING))
            synchronized(monitor){check(!actual.attempted);actual.attempted=true}
            val result=lease.submitArchiveInput(ready.request,cap,id){job->synchronized(monitor){
                check(actual.job==null||actual.job==job);actual.job=job
            }}
            withContext(NonCancellable){withContext(Dispatchers.IO){
                val job=synchronized(monitor){actual.job}
                publish(actual,checkNotNull(actual.attemptedRecord).copy(phase=if(job!=null)AdmissionPhase.TRACKING else AdmissionPhase.UNKNOWN,job=job))
            }}
            return result
        }catch(primary:Throwable){
            synchronized(monitor){actual.uncertain=true}
            withContext(NonCancellable){withContext(Dispatchers.IO){
                if(!store.poisoned)try{actual.attemptedRecord?.let{publish(actual,it.copy(phase=AdmissionPhase.UNKNOWN,job=synchronized(monitor){actual.job}))}}
                catch(secondary:Throwable){primary.addSuppressed(secondary)}
            }}
            throw primary
        }
    }
    /** Called only by the actual original Engine factory hook, outside all Engine locks.
     * This method performs pure capture/quota bookkeeping, never metadata IO or Native work. */
    internal fun inputRetired(engine:DurableJobEngine,event:ManagedInputRetirement){
        check(engine.recognizesManagedInputRetirement(event,event.admission))
        val actual=synchronized(monitor){rows.singleOrNull{it.prepared===event.admission}}?:return
        val debit=synchronized(monitor){check(actual.retired==null);actual.retired=event;checkNotNull(actual.debit)}
        val released=actual.pool.releaseManagedCopyBytes(debit)
        if(released is Outcome.Failed){synchronized(monitor){actual.uncertain=true};throw ContentCloseException(released.failure)}
        synchronized(monitor){actual.debitReleased=true}
    }
    internal suspend fun reconcile(actor:RuntimeArchives,id:String,lease:ApplicationResidentJobs.Lease,store:ArchiveAdmissionStore):Outcome<ArchiveAdmission>{
        verify(actor,lease,store);val actual=row(actor,id)?:return failed(FailureCode.UNSUPPORTED,"No original live archive input authority; decoded facts cannot recreate it")
        if(!synchronized(monitor){actual.attempted})return failed(FailureCode.AMBIGUOUS_OUTCOME,"Original preparation has no submitted invocation; never replay")
        val result=lease.reconcileArchiveInput(id)
        if(result is Outcome.Success)synchronized(monitor){check(actual.job==null||actual.job==result.value);actual.job=result.value}
        val job=synchronized(monitor){actual.job}
        return Outcome.Success(publish(actual,checkNotNull(actual.attemptedRecord).copy(phase=if(synchronized(monitor){actual.retired!=null})AdmissionPhase.INPUT_DISPOSED else if(job!=null)AdmissionPhase.TRACKING else AdmissionPhase.UNKNOWN,job=job)))
    }
    internal suspend fun review(actor:RuntimeArchives,id:String,lease:ApplicationResidentJobs.Lease,store:ArchiveAdmissionStore):Outcome<ManagedInputDiscardReview>{
        verify(actor,lease,store);val actual=row(actor,id)?:return failed(FailureCode.UNSUPPORTED,"Original archive recovery input unavailable")
        val cap=synchronized(monitor){actual.prepared}?:return failed(FailureCode.AMBIGUOUS_OUTCOME,"Original managed preparation outcome remains unknown")
        return lease.reviewArchiveInput(cap){review->synchronized(monitor){check(actual.reviews.size<16);actual.reviews[review]=false}}
    }
    internal suspend fun closeReview(actor:RuntimeArchives,id:String,review:ManagedInputDiscardReview,lease:ApplicationResidentJobs.Lease,store:ArchiveAdmissionStore):Outcome<Boolean>{
        verify(actor,lease,store);val actual=row(actor,id)?:return failed(FailureCode.UNSUPPORTED,"Original recovery input unavailable")
        synchronized(monitor){if(actual.reviews[review]!=false)return failed(FailureCode.CHANGED,"Original unused archive review required")}
        val result=lease.closeManagedInputDiscardReview(review)
        if(result is Outcome.Success&&result.value)synchronized(monitor){actual.reviews.remove(review)}
        return result
    }
    internal suspend fun discard(actor:RuntimeArchives,id:String,review:ManagedInputDiscardReview,choice:ManagedInputDiscardChoice,
        lease:ApplicationResidentJobs.Lease,store:ArchiveAdmissionStore):Outcome<ManagedInputDiscardReceipt>{
        verify(actor,lease,store);val actual=row(actor,id)?:return failed(FailureCode.UNSUPPORTED,"Original archive recovery input unavailable")
        if(!choice.acceptLossOfRecoveryCopy)return failed(FailureCode.INVALID_INPUT,"Explicit recovery-copy loss choice required")
        synchronized(monitor){if(actual.reviews[review]!=false)return failed(FailureCode.CHANGED,"Original unused archive review required");actual.reviews[review]=true}
        publish(actual,checkNotNull(actual.attemptedRecord).copy(phase=AdmissionPhase.INPUT_DISPOSING))
        var primary:Throwable?=null
        try{return lease.discardManagedInput(review,choice)}catch(error:Throwable){primary=error;throw error}
        finally{withContext(NonCancellable){withContext(Dispatchers.IO){
            val retired=synchronized(monitor){actual.retired}
            if(retired!=null&&!store.poisoned)try{publish(actual,checkNotNull(actual.attemptedRecord).copy(phase=AdmissionPhase.INPUT_DISPOSED))}
            catch(error:Throwable){if(primary==null)throw error else primary!!.addSuppressed(error)}
        }}}
    }
    internal fun sourceDisposed(actor:RuntimeArchives,id:String,output:PrivateArchiveOutput){
        val actual=checkNotNull(row(actor,id));synchronized(monitor){check(actual.output===output&&!actual.sourceDisposed);actual.sourceDisposed=true}
    }
    internal fun finishMetadata(actor:RuntimeArchives,id:String):Boolean{
        val actual=row(actor,id)?:return false
        synchronized(monitor){if(actual.retired==null||!actual.debitReleased||!actual.sourceDisposed)return false}
        val record=checkNotNull(actual.store.records.singleOrNull{it.id==id})
        val ack=actual.store.removeExact(record)
        synchronized(monitor){check(actual.removal==null);actual.removal=ack}
        val retired=actual.store.retireRemoval(ack)
        if(retired is Outcome.Failed){synchronized(monitor){actual.uncertain=true};throw ContentCloseException(retired.failure)}
        synchronized(monitor){check(rows.remove(actual))}
        return true
    }
    private fun failed(code:FailureCode,message:String)=Outcome.Failed(Failure(code,message))
}
