package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import kotlinx.coroutines.*
import java.util.IdentityHashMap

/** Inspection contains no prepared capability, Native grant, debit or cleanup permission. */
data class ArchiveRecoveryInputFacts(val id:String,val preparation:ManagedInputStatus?,val sourceScope:ArchiveManagedSourceState?,
    val job:JobId?,val recoveryBytesCharged:Boolean,val retired:Boolean,val sourceDisposed:Boolean,val uncertain:Boolean,val attachedToFileGeneration:Boolean=true)

/** App-private issuer wrapper. Its public facts cannot be passed directly to the
 * Engine as a discard capability, bypassing this archive metadata ordering. */
class ArchiveInputDiscardReview private constructor(private val issuer:Any,private val original:ManagedInputDiscardReview){
    val facts:ManagedInputDiscardFacts get()=original.facts
    fun snapshot():ManagedInputDiscardSnapshot=original.snapshot()
    internal fun resolve(actual:Any):ManagedInputDiscardReview{check(issuer===actual);return original}
    internal companion object{fun issue(actual:Any,original:ManagedInputDiscardReview)=ArchiveInputDiscardReview(actual,original)}
}

/** Original Application registry, never a reconstructed store view. Rows own exact objects
 * before each asynchronous delivery. The only quota release path is the original Engine's
 * opaque post-Native/post-durable retirement event. Unknown rows are never evicted. */
internal class ApplicationArchiveInputs(private val infrastructure:ApplicationInfrastructure,
    private val resident:ApplicationResidentJobs) {
    private class Row(actor:RuntimeArchives,val id:String,val output:PrivateArchiveOutput,
        lease:ApplicationResidentJobs.Lease,val pool:ArchivePrivateContents,store:ArchiveAdmissionStore) {
        val originalActor=actor
        val originalLease=lease
        var actor:RuntimeArchives?=actor
        var lease:ApplicationResidentJobs.Lease?=lease
        var store:ArchiveAdmissionStore?=store
        var sourceSettled=false
        var settlement:ArchiveManagedSourceSettlement?=null
        var debit:ArchiveExternalCacheDebit?=null
        var borrow:ArchiveManagedCopySource?=null
        var preparation:ManagedInputPreparation?=null
        var prepared:PreparedManagedInput?=null
        var attemptedRecord:ArchiveAdmission?=null
        var job:JobId?=null
        var retired:ManagedInputRetirement?=null
        var debitReleased=false
        var sourceDisposed=false
        var sourceDispositionAttempted=false
        var removal:ArchiveAdmissionRemoval?=null
        var uncertain=false
        var attempted=false
        val reviews=IdentityHashMap<ArchiveInputDiscardReview,Boolean>()
        var reviewOpenings=0
    }
    private val monitor=Any();private val reviewIssuer=Any()
    private val rows=ArrayList<Row>()
    private fun verify(actor:RuntimeArchives,lease:ApplicationResidentJobs.Lease,store:ArchiveAdmissionStore)=
        infrastructure.residentArchives.verifyActor(actor,lease,store)
    private fun row(actor:RuntimeArchives,id:String)=synchronized(monitor){rows.singleOrNull{it.actor===actor&&it.id==id}}
    private fun current(row:Row,lease:ApplicationResidentJobs.Lease,store:ArchiveAdmissionStore)=synchronized(monitor){
        check(row.lease===lease&&row.store===store)
    }
    internal fun hasRows(actor:RuntimeArchives)=synchronized(monitor){rows.any{it.actor===actor}}
    /** A healthy recovery-only row can lend control to a later actual generation.
     * Its original Engine/capability/Native producer/debit stay in THIS registry. */
    internal fun canDetach(actor:RuntimeArchives):Boolean {
        val actual=synchronized(monitor){rows.filter{it.actor===actor}}
        return actual.all{row->
            val healthy=synchronized(monitor){row.sourceDisposed&&row.sourceSettled&&row.prepared!=null&&row.job!=null&&
                !row.uncertain&&row.reviews.isEmpty()&&row.reviewOpenings==0&&row.removal==null}
            healthy&&row.store?.poisoned==false
        }
    }
    internal fun detach(actor:RuntimeArchives){
        check(actor.locallyReleased()&&canDetach(actor))
        synchronized(monitor){for(row in rows)if(row.actor===actor){row.actor=null;row.lease=null;row.store=null}}
    }
    internal fun attach(actor:RuntimeArchives,lease:ApplicationResidentJobs.Lease,store:ArchiveAdmissionStore){
        verify(actor,lease,store)
        val pool=resident.archivePoolFor(lease)
        synchronized(monitor){for(row in rows)if(row.actor==null){
            check(row.originalLease.resident===resident&&row.pool===pool&&row.lease==null&&row.store==null)
            check(row.sourceDisposed&&row.sourceSettled&&row.prepared!=null&&row.job!=null&&!row.uncertain&&row.reviews.isEmpty()&&row.reviewOpenings==0)
            row.actor=actor;row.lease=lease;row.store=store
        }}
    }
    internal fun facts(actor:RuntimeArchives):List<ArchiveRecoveryInputFacts> = describe(synchronized(monitor){rows.filter{it.actor===actor}})
    internal fun inspect(limit:Int):Outcome<List<ArchiveRecoveryInputFacts>> {
        if(limit !in 1..64)return failed(FailureCode.INVALID_INPUT,"Archive recovery inspection limit must be 1..64")
        val actual=synchronized(monitor){
            if(rows.size>limit)return failed(FailureCode.UNSUPPORTED,"Inspection bound would omit original archive recovery owners")
            rows.toList()
        }
        return Outcome.Success(java.util.Collections.unmodifiableList(describe(actual)))
    }
    private fun describe(actual:List<Row>):List<ArchiveRecoveryInputFacts> {
        return actual.map{row->
            val captured=synchronized(monitor){Triple(row.preparation,row.borrow,row.job)}
            val preparation=captured.first?.snapshot();val borrow=captured.second?.snapshot()?.state
            synchronized(monitor){ArchiveRecoveryInputFacts(row.id,preparation,borrow,captured.third,
                row.debit!=null&&!row.debitReleased,row.retired!=null,row.sourceDisposed,row.uncertain,row.actor!=null)}
        }
    }
    private fun publish(row:Row,record:ArchiveAdmission):ArchiveAdmission {
        synchronized(monitor){row.attemptedRecord=record} // Retained even if durable publication fails.
        return checkNotNull(row.store).upsert(record)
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
                    infrastructure.archiveInputPrepared(id) // Fixed default-absent diagnostic, never under a registry monitor.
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
            val settlement=when(val result=checkNotNull(actual.borrow).settlement()){
                is Outcome.Failed->return result;is Outcome.Success->result.value
            }
            check(checkNotNull(actual.borrow).verifiesSettlement(settlement) is Outcome.Success)
            synchronized(monitor){actual.sourceSettled=true;actual.settlement=settlement}
            check(actual.prepared===checkNotNull(sealed))
            publish(actual,checkNotNull(actual.attemptedRecord).copy(phase=AdmissionPhase.MANAGED_READY))
            return queue(actual)
        }catch(primary:Throwable){
            synchronized(monitor){actual.uncertain=true}
            withContext(NonCancellable){withContext(Dispatchers.IO){
                if(!store.poisoned)try{actual.attemptedRecord?.let{publish(actual,it.copy(phase=AdmissionPhase.UNKNOWN,job=synchronized(monitor){actual.job}))}}
                catch(secondary:Throwable){primary.addSuppressed(secondary)}
            }}
            throw primary
        }
    }
    private suspend fun queue(actual:Row):Outcome<JobId>{
        val lease=checkNotNull(actual.lease)
        val record=checkNotNull(actual.attemptedRecord)
        val cap=checkNotNull(actual.prepared)
        synchronized(monitor){check(!actual.attempted&&actual.sourceSettled&&!actual.uncertain);actual.attempted=true}
        publish(actual,record.copy(phase=AdmissionPhase.SUBMITTING))
        val result=lease.submitArchiveInput(record.request,cap,actual.id){job->synchronized(monitor){
            check(actual.job==null||actual.job==job);actual.job=job
        }}
        withContext(NonCancellable){withContext(Dispatchers.IO){
            val job=synchronized(monitor){actual.job}
            publish(actual,checkNotNull(actual.attemptedRecord).copy(phase=if(job!=null)AdmissionPhase.TRACKING else AdmissionPhase.UNKNOWN,job=job))
        }}
        return result
    }
    /** Resolve only SAME private preparation/capability through SAME actual Engine.
     * No input read, new production, queue invocation or target mutation is performed. */
    internal suspend fun recoverPreparation(actor:RuntimeArchives,id:String,lease:ApplicationResidentJobs.Lease,store:ArchiveAdmissionStore):Outcome<ArchiveAdmission>{
        verify(actor,lease,store);val actual=row(actor,id)?:return failed(FailureCode.UNSUPPORTED,"No original live preparation to recover")
        current(actual,lease,store)
        synchronized(monitor){if(actual.attempted||actual.sourceDispositionAttempted||actual.retired!=null)
            return failed(FailureCode.CONFLICT,"Original input already attempted; reconcile its actual outcome")}
        val borrow=synchronized(monitor){actual.borrow}?:return failed(FailureCode.AMBIGUOUS_OUTCOME,"Original source scope unavailable")
        val settled=when(val result=borrow.settlement()){is Outcome.Failed->return result;is Outcome.Success->result.value}
        when(val result=borrow.verifiesSettlement(settled)){is Outcome.Failed->return result;is Outcome.Success->Unit}
        synchronized(monitor){actual.settlement=settled}
        val cap=synchronized(monitor){actual.prepared?:actual.preparation as? PreparedManagedInput}
            ?:return failed(FailureCode.AMBIGUOUS_OUTCOME,"Original issuer preparation has no prepared capability yet")
        var seal:ManagedInputSeal?=null
        val inspected=lease.inspectArchivePreparation(cap){original->synchronized(monitor){actual.prepared=cap;seal=original}}
        if(inspected is Outcome.Failed)return inspected
        val original=checkNotNull(seal)
        val before=checkNotNull(actual.attemptedRecord);val facts=checkNotNull(before.managed)
        if(original.sha256!=borrow.sha256||original.sizeBytes!=borrow.sizeBytes||original.ref!=checkNotNull(actual.preparation).ref||
            original.source.location==facts.originalSource.location)
            return failed(FailureCode.CHANGED,"Actual recovered preparation differs; both copies remain held")
        val record=before.copy(request=before.request.copy(sources=listOf(original.source)),phase=AdmissionPhase.MANAGED_READY,
            managed=facts.copy(inputRef=original.ref,preparedSha256=original.sha256,preparedSizeBytes=original.sizeBytes))
        val committed=publish(actual,record)
        synchronized(monitor){actual.sourceSettled=true;actual.uncertain=false}
        return Outcome.Success(committed)
    }
    /** Explicit first submission only. Recovery never invokes this automatically. */
    internal suspend fun submitRecovered(actor:RuntimeArchives,id:String,lease:ApplicationResidentJobs.Lease,store:ArchiveAdmissionStore):Outcome<JobId>{
        verify(actor,lease,store);val actual=row(actor,id)?:return failed(FailureCode.UNSUPPORTED,"Original live recovered preparation unavailable")
        current(actual,lease,store)
        synchronized(monitor){if(actual.attempted||actual.uncertain||!actual.sourceSettled||actual.prepared==null||actual.attemptedRecord?.phase!=AdmissionPhase.MANAGED_READY)
            return failed(FailureCode.CONFLICT,"Original input is not a known unsubmitted preparation; never replay")}
        val borrow=checkNotNull(actual.borrow);val settlement=checkNotNull(actual.settlement)
        when(val verified=borrow.verifiesSettlement(settlement)){is Outcome.Failed->return verified;is Outcome.Success->Unit}
        try{return queue(actual)}catch(primary:Throwable){
            synchronized(monitor){actual.uncertain=true}
            withContext(NonCancellable){withContext(Dispatchers.IO){if(!store.poisoned)try{
                publish(actual,checkNotNull(actual.attemptedRecord).copy(phase=AdmissionPhase.UNKNOWN,job=synchronized(monitor){actual.job}))
            }catch(secondary:Throwable){primary.addSuppressed(secondary)}}}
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
        current(actual,lease,store)
        if(!synchronized(monitor){actual.attempted})return failed(FailureCode.AMBIGUOUS_OUTCOME,"Original preparation has no submitted invocation; never replay")
        if(synchronized(monitor){actual.sourceDispositionAttempted&&!actual.sourceDisposed})
            return failed(FailureCode.AMBIGUOUS_OUTCOME,"Original source disposition remains unknown; never repeat it")
        val result=lease.reconcileArchiveInput(id)
        if(result is Outcome.Success)synchronized(monitor){check(actual.job==null||actual.job==result.value);actual.job=result.value}
        val job=synchronized(monitor){actual.job}
        return Outcome.Success(publish(actual,checkNotNull(actual.attemptedRecord).copy(phase=if(synchronized(monitor){actual.retired!=null})AdmissionPhase.INPUT_DISPOSED else if(synchronized(monitor){actual.sourceDisposed})AdmissionPhase.RELEASING else if(job!=null)AdmissionPhase.TRACKING else AdmissionPhase.UNKNOWN,job=job)))
    }
    internal suspend fun review(actor:RuntimeArchives,id:String,lease:ApplicationResidentJobs.Lease,store:ArchiveAdmissionStore):Outcome<ArchiveInputDiscardReview>{
        verify(actor,lease,store);val actual=row(actor,id)?:return failed(FailureCode.UNSUPPORTED,"Original archive recovery input unavailable")
        current(actual,lease,store)
        val cap=synchronized(monitor){actual.prepared}?:return failed(FailureCode.AMBIGUOUS_OUTCOME,"Original managed preparation outcome remains unknown")
        synchronized(monitor){
            actual.reviews.entries.firstOrNull{!it.value}?.let{return Outcome.Success(it.key)}
            if(actual.reviews.size+actual.reviewOpenings>=16)return failed(FailureCode.CONFLICT,"Original archive review custody is full")
            actual.reviewOpenings++ // Actual reservation BEFORE Engine review allocation.
        }
        var captured:ArchiveInputDiscardReview?=null;var completed=false
        try{
            val result=lease.reviewArchiveInput(cap){outcome->
                if(outcome is Outcome.Success){
                    val issued=ArchiveInputDiscardReview.issue(reviewIssuer,outcome.value)
                    synchronized(monitor){actual.reviews[issued]=false;captured=issued}
                }
                // This specific Engine review has no external allocations: a returned
                // refusal is pre-review, a success was captured above. Throws remain held.
                completed=true
            }
            if(result is Outcome.Failed)return result
            return Outcome.Success(checkNotNull(captured))
        }finally{if(completed)synchronized(monitor){check(actual.reviewOpenings>0);actual.reviewOpenings--}}
    }
    internal suspend fun closeReview(actor:RuntimeArchives,id:String,review:ArchiveInputDiscardReview,lease:ApplicationResidentJobs.Lease,store:ArchiveAdmissionStore):Outcome<Boolean>{
        verify(actor,lease,store);val actual=row(actor,id)?:return failed(FailureCode.UNSUPPORTED,"Original recovery input unavailable")
        current(actual,lease,store)
        synchronized(monitor){if(actual.reviews[review]!=false)return failed(FailureCode.CHANGED,"Original unused archive review required")}
        return lease.closeArchiveReview(review.resolve(reviewIssuer)){closed->
            if(closed)synchronized(monitor){check(actual.reviews.remove(review)==false)}
        }
    }
    internal suspend fun discard(actor:RuntimeArchives,id:String,review:ArchiveInputDiscardReview,choice:ManagedInputDiscardChoice,
        lease:ApplicationResidentJobs.Lease,store:ArchiveAdmissionStore):Outcome<ManagedInputDiscardReceipt>{
        verify(actor,lease,store);val actual=row(actor,id)?:return failed(FailureCode.UNSUPPORTED,"Original archive recovery input unavailable")
        current(actual,lease,store)
        if(!choice.acceptLossOfRecoveryCopy)return failed(FailureCode.INVALID_INPUT,"Explicit recovery-copy loss choice required")
        synchronized(monitor){if(actual.reviews[review]!=false)return failed(FailureCode.CHANGED,"Original unused archive review required");actual.reviews[review]=true}
        publish(actual,checkNotNull(actual.attemptedRecord).copy(phase=AdmissionPhase.INPUT_DISPOSING))
        var primary:Throwable?=null
        try{return lease.discardManagedInput(review.resolve(reviewIssuer),choice)}catch(error:Throwable){primary=error;throw error}
        finally{withContext(NonCancellable){withContext(Dispatchers.IO){
            val retired=synchronized(monitor){actual.retired}
            if(retired!=null&&!store.poisoned)try{publish(actual,checkNotNull(actual.attemptedRecord).copy(phase=AdmissionPhase.INPUT_DISPOSED))}
            catch(error:Throwable){if(primary==null)throw error else primary!!.addSuppressed(error)}
        }}}
    }
    /** No-job release is authorized by the SAME original Engine's actual retirement
     * event, never by missing job facts, a failed submit or public receipt lookup. */
    internal fun permitsUnsubmittedRelease(actor:RuntimeArchives,id:String,output:PrivateArchiveOutput):Boolean{
        val actual=row(actor,id)?:return false
        return synchronized(monitor){actual.output===output&&actual.sourceSettled&&!actual.sourceDispositionAttempted&&
            actual.retired?.receipt?.actualJob==null&&actual.retired!=null&&actual.debitReleased&&actual.job==null}
    }
    internal fun beginSourceDisposition(actor:RuntimeArchives,id:String,output:PrivateArchiveOutput){
        val actual=checkNotNull(row(actor,id))
        synchronized(monitor){
            check(actual.output===output&&actual.sourceSettled&&!actual.sourceDispositionAttempted&&
                (actual.job!=null||(actual.retired!=null&&actual.retired!!.receipt.actualJob==null&&actual.debitReleased)))
            actual.sourceDispositionAttempted=true // Original attempt retained BEFORE metadata/Native dispatch.
        }
        publish(actual,checkNotNull(actual.attemptedRecord).copy(phase=AdmissionPhase.RELEASING))
    }
    internal fun sourceDisposed(actor:RuntimeArchives,id:String,output:PrivateArchiveOutput){
        val actual=checkNotNull(row(actor,id));synchronized(monitor){check(actual.output===output&&actual.sourceDispositionAttempted&&!actual.sourceDisposed);actual.sourceDisposed=true}
    }
    internal fun finishMetadata(actor:RuntimeArchives,id:String):Boolean{
        val actual=row(actor,id)?:return false
        synchronized(monitor){if(actual.retired==null||!actual.debitReleased||!actual.sourceDisposed)return false}
        val store=checkNotNull(actual.store)
        val record=checkNotNull(store.records.singleOrNull{it.id==id})
        val ack=store.removeExact(record)
        synchronized(monitor){check(actual.removal==null);actual.removal=ack}
        val retired=store.retireRemoval(ack)
        if(retired is Outcome.Failed){synchronized(monitor){actual.uncertain=true};throw ContentCloseException(retired.failure)}
        synchronized(monitor){check(rows.remove(actual))}
        return true
    }
    private fun failed(code:FailureCode,message:String)=Outcome.Failed(Failure(code,message))
}
