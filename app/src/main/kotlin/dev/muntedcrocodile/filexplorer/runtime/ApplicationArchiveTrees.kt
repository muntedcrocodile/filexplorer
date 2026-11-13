package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import java.util.IdentityHashMap

data class ArchiveTreeRuntimeFacts(val id:String,val status:ManagedTreeStatus?,val job:JobId?,
    val sourceReturned:Boolean,val nativeManifestCaptured:Boolean,val retired:Boolean,val uncertain:Boolean,val attachedToFileGeneration:Boolean=true)
/** Powerless outcome knowledge, distinct from original review/control authority. */
data class ArchiveTreeDispositionKnowledge(val nativeAndDurable:ManagedTreeDiscardReceipt?,val metadataRetired:Boolean)
class ArchiveTreeDiscardReview private constructor(private val issuer:Any,private val original:ManagedTreeDiscardReview){
    val facts:ManagedTreeStatus get()=original.facts
    private var receipt:ManagedTreeDiscardReceipt?=null;private var metadata=false
    @Synchronized fun dispositionKnowledge()=ArchiveTreeDispositionKnowledge(receipt,metadata)
    @Synchronized internal fun observedRetirement(actual:Any,value:ManagedTreeDiscardReceipt){check(issuer===actual&&receipt==null);receipt=value}
    @Synchronized internal fun metadataRetired(actual:Any){check(issuer===actual&&receipt!=null&&!metadata);metadata=true}
    internal fun resolve(actual:Any):ManagedTreeDiscardReview{check(issuer===actual);return original}
    internal companion object{fun issue(issuer:Any,original:ManagedTreeDiscardReview)=ArchiveTreeDiscardReview(issuer,original)}
}

/** ONE original namespace/stage. No Path, decoded ref, source facts or public
 * disposition actor may enter this registry as a live preparation/retirement. */
internal class ApplicationArchiveTrees(private val infrastructure:ApplicationInfrastructure,private val resident:ApplicationResidentJobs){
    private class Row(actor:RuntimeArchives,val id:String,lease:ApplicationResidentJobs.Lease,store:ArchiveAdmissionStore,val source:ArchiveSession){
        val originalActor=actor;val originalLease=lease
        var actor:RuntimeArchives?=actor;var lease=lease;var store=store
        var sourceSettlement:ArchivePreparedTreeSourceSettlement?=null;var sourceDetachStarted=false;var sourceDetached=false
        var recovery:ApplicationArchiveStore.RecoveryView?=null;var storeBeforeRecovery:ArchiveAdmissionStore?=null
        var recoveryHadEffect=false;var discarding:ArchiveTreeDiscardReview?=null
        var stage:ArchivePrivateTreeStage?=null;var producer:PrivateArchiveTreeProducer?=null
        var manifest:PrivateArchiveTreeManifest?=null;var targets:List<ManagedTreeTargetMetadata>?=null
        var prepared:PreparedManagedTree?=null;var returned=false;var attempted=false;var job:JobId?=null
        var record:ArchiveAdmission?=null;var removal:ArchiveAdmissionRemoval?=null;var retirement:ManagedTreeRetirement?=null;var disposed=false;var uncertain=false
        val reviews=IdentityHashMap<ArchiveTreeDiscardReview,Boolean>()
    }
    private val monitor=Any();private val reviewIssuer=Any()
    private val recoverySerial=kotlinx.coroutines.sync.Mutex()
    private var row:Row?=null
    private fun actual(actor:RuntimeArchives,id:String):Row=synchronized(monitor){checkNotNull(row).also{check(it.actor===actor&&it.id==id)}}
    private fun verify(actor:RuntimeArchives,lease:ApplicationResidentJobs.Lease,store:ArchiveAdmissionStore)=infrastructure.residentArchives.verifyActor(actor,lease,store)
    fun report(actor:RuntimeArchives,id:String):Outcome<ArchiveNativeTreeReport> {
        val held=synchronized(monitor){row?.takeIf{it.actor===actor&&it.id==id}}?:return failed(FailureCode.NOT_FOUND,"Original retained tree report unavailable")
        return held.stage?.extractionReport()?:failed(FailureCode.CONFLICT,"Original tree report not yet captured")
    }
    fun hasAnyRows()=synchronized(monitor){row!=null}
    fun ownsRecoveryStore(actual:ArchiveAdmissionStore)=synchronized(monitor){row?.store===actual}
    fun hasRows(actor:RuntimeArchives)=synchronized(monitor){row?.actor===actor}
    fun facts(actor:RuntimeArchives?=null):List<ArchiveTreeRuntimeFacts>{
        val held=synchronized(monitor){row?.takeIf{actor==null||it.actor===actor}}?:return emptyList()
        val status=held.prepared?.snapshot()
        return synchronized(monitor){listOf(ArchiveTreeRuntimeFacts(held.id,status,held.job,held.returned,held.manifest!=null,held.disposed,held.uncertain,held.actor!=null))}
    }
    fun producerCaptured(stage:ArchivePrivateTreeStage,producer:PrivateArchiveTreeProducer)=synchronized(monitor){
        val actual=checkNotNull(row);check(actual.stage===stage&&actual.producer==null);actual.producer=producer
    }
    fun manifestCaptured(stage:ArchivePrivateTreeStage,producer:PrivateArchiveTreeProducer,manifest:PrivateArchiveTreeManifest,metadata:List<ArchiveTreeTargetMetadata>){
        val actual=synchronized(monitor){checkNotNull(row).also{check(it.stage===stage&&it.producer===producer&&it.manifest==null);it.manifest=manifest}}
        // Opaque original result retained FIRST. Values are bounded/powerless intent.
        val owned=ArrayList<ManagedTreeTargetMetadata>();val iterator=metadata.iterator()
        while(iterator.hasNext()){
            check(owned.size<10001);val item=iterator.next();check(item.nativeIndex==owned.size)
            val losses=ArrayList<ManagedTreeMetadataLoss>();val sourceLosses=item.knownSourceLosses.iterator()
            while(sourceLosses.hasNext()){
                check(losses.size<2);val loss=sourceLosses.next()
                losses+=ManagedTreeMetadataLoss(when(loss.field){ExtractionMetadataField.POSIX_MODE->ManagedTreeMetadataField.POSIX_MODE;ExtractionMetadataField.MODIFIED_TIME->ManagedTreeMetadataField.MODIFIED_TIME},
                    when(loss.reason){ExtractionLossReason.NOT_REPORTED->ManagedTreeSourceLoss.NOT_REPORTED;ExtractionLossReason.SYNTHETIC_TIME->ManagedTreeSourceLoss.SYNTHETIC_TIME;else->throw ArchiveException(ArchiveCode.UNSUPPORTED)})
            }
            owned+=ManagedTreeTargetMetadata(item.nativeIndex,item.archiveLocation,item.syntheticDirectory,item.archiveMetadata,
                item.options.preservePosixMode,item.options.preserveModificationTime,
                when(item.options.metadata){ExtractionMetadataPolicy.REPORT_LOSSES->ManagedTreeMetadataPolicy.REPORT_LOSSES;ExtractionMetadataPolicy.REQUIRE_EXACT->ManagedTreeMetadataPolicy.REQUIRE_EXACT},java.util.Collections.unmodifiableList(losses))
        }
        synchronized(monitor){check(row===actual);actual.targets=java.util.Collections.unmodifiableList(owned)}
    }
    suspend fun stage(actor:RuntimeArchives,id:String,lease:ApplicationResidentJobs.Lease,store:ArchiveAdmissionStore,session:ArchiveSession,
        selection:ArchiveSelection,name:String,options:ExtractionOptions):String{
        verify(actor,lease,store)
        val actual=synchronized(monitor){check(row==null){"Original tree remains held; no namespace replacement"};Row(actor,id,lease,store,session).also{row=it}}
        try{
            val original=session.stageNativeTree(selection,name,options,resident.treePoolFor(lease)){stage->
                synchronized(monitor){check(actual.stage==null);actual.stage=stage}
            }
            synchronized(monitor){check(actual.stage===original);actual.returned=true}
            // Normal stage return ALREADY joined original worker/loans/writers. Do
            // not call quiesce/freeze here: a future genuine Native claim needs OPEN.
            prepare(actual).value()
            settleSource(actual).value()
            return id
        }catch(primary:Throwable){synchronized(monitor){actual.uncertain=true};throw primary}
    }
    private suspend fun settleSource(actual:Row):Outcome<Unit>{
        val stage=checkNotNull(actual.stage)
        val known=synchronized(monitor){actual.sourceSettlement}
        if(known!=null)return when(val verified=actual.source.verifiesPreparedTreeSourceSettlement(stage,known)){
            is Outcome.Failed->verified
            is Outcome.Success->{synchronized(monitor){actual.sourceDetached=true};Outcome.Success(Unit)}
        }
        synchronized(monitor){
            if(actual.sourceDetachStarted)return failed(FailureCode.AMBIGUOUS_OUTCOME,"Original source detach was started; never retry an unconfirmed call")
            actual.sourceDetachStarted=true // Local first invocation BEFORE source method effects, not absent-reference inference.
        }
        val result=actual.source.detachPreparedTreeSource(stage){token->synchronized(monitor){check(actual.sourceSettlement==null);actual.sourceSettlement=token}}
        if(result is Outcome.Failed)return result
        val token=synchronized(monitor){checkNotNull(actual.sourceSettlement).also{check(it==((result as Outcome.Success).value))}}
        return when(val verified=actual.source.verifiesPreparedTreeSourceSettlement(stage,token)){
            is Outcome.Failed->verified
            is Outcome.Success->{synchronized(monitor){actual.sourceDetached=true};Outcome.Success(Unit)}
        }
    }
    private fun healthyForBorrow(actual:Row,store:ArchiveAdmissionStore=actual.store):Boolean {
        val token=synchronized(monitor){
            if(!actual.sourceDetached||!actual.returned||actual.uncertain||actual.prepared==null||actual.reviews.isNotEmpty()||actual.removal!=null||actual.recovery!=null)return false
            actual.sourceSettlement
        }?:return false
        // These actual-owner states only add refusal; no phase is a source-index receipt.
        if(actual.prepared!!.snapshot().phase !in setOf(ManagedTreePhase.SEALED,ManagedTreePhase.SETTLED))return false
        return !store.poisoned&&actual.source.verifiesPreparedTreeSourceSettlement(checkNotNull(actual.stage),token) is Outcome.Success
    }
    fun canDetach(actor:RuntimeArchives):Boolean {
        val actual=synchronized(monitor){row?.takeIf{it.actor===actor}}?:return true
        return healthyForBorrow(actual)
    }
    fun detach(actor:RuntimeArchives){
        check(actor.locallyReleased()&&canDetach(actor))
        synchronized(monitor){row?.takeIf{it.actor===actor}?.actor=null}
    }
    fun attach(actor:RuntimeArchives,lease:ApplicationResidentJobs.Lease,store:ArchiveAdmissionStore){
        verify(actor,lease,store)
        val actual=synchronized(monitor){row?.takeIf{it.actor==null}}?:return
        check(actual.originalLease.resident===resident&&healthyForBorrow(actual,store))
        actual.record?.let{original->check(store.records.singleOrNull{it.id==actual.id}==original)} // Negative stale-metadata check only.
        synchronized(monitor){check(row===actual&&actual.actor==null);actual.actor=actor;actual.lease=lease;actual.store=store}
    }
    fun sourceMayClose(actor:RuntimeArchives,source:ArchiveSession):Boolean {
        val actual=synchronized(monitor){row?.takeIf{it.actor===actor&&it.source===source}}?:return true
        return actual.sourceDetached&&actual.sourceSettlement?.let{source.verifiesPreparedTreeSourceSettlement(checkNotNull(actual.stage),it) is Outcome.Success}==true
    }
    suspend fun recover(actor:RuntimeArchives,id:String):Outcome<ManagedTreeStatus>{
        val actual=actual(actor,id);verify(actor,actual.lease,actual.store)
        if(actual.attempted)return failed(FailureCode.CONFLICT,"Original submit already attempted; never replay")
        val cap=synchronized(monitor){actual.prepared}?:return failed(FailureCode.AMBIGUOUS_OUTCOME,"No actual original preparation captured")
        val status=actual.lease.inspectArchiveTree(cap)
        if(status is Outcome.Failed)return status
        when(val settled=settleSource(actual)){is Outcome.Failed->return settled;is Outcome.Success->Unit}
        synchronized(monitor){actual.uncertain=false}
        return status // Recovery does not create, claim or submit another source.
    }
    private suspend fun prepare(actual:Row):Outcome<PreparedManagedTree>{
        synchronized(monitor){actual.prepared}?.let{known->
            return when(val inspected=actual.lease.inspectArchiveTree(known)){is Outcome.Failed->inspected;is Outcome.Success->Outcome.Success(known)}
        }
        val producer=synchronized(monitor){actual.producer}?:return failed(FailureCode.AMBIGUOUS_OUTCOME,"Original Native producer unavailable")
        val manifest=synchronized(monitor){actual.manifest}?:return failed(FailureCode.AMBIGUOUS_OUTCOME,"Original Native manifest unavailable")
        val targets=synchronized(monitor){actual.targets}?:return failed(FailureCode.AMBIGUOUS_OUTCOME,"Original target intent unavailable")
        return actual.lease.prepareArchiveTree(producer,manifest,targets){cap->synchronized(monitor){check(actual.prepared==null);actual.prepared=cap}}
    }
    private fun publish(actual:Row,record:ArchiveAdmission):ArchiveAdmission{
        synchronized(monitor){actual.record=record};return actual.store.upsert(record)
    }
    suspend fun submit(actor:RuntimeArchives,id:String,destination:Location,binding:DirectoryBinding):Outcome<JobId>{
        val actual=actual(actor,id);verify(actor,actual.lease,actual.store)
        synchronized(monitor){if(actual.attempted||!actual.returned||actual.uncertain)return failed(FailureCode.CONFLICT,"Original tree not known ready, or already attempted; never replay")}
        val cap=when(val prepared=prepare(actual)){is Outcome.Failed->return prepared;is Outcome.Success->prepared.value}
        val status=when(val inspected=actual.lease.inspectArchiveTree(cap)){is Outcome.Failed->return inspected;is Outcome.Success->inspected.value}
        val source=checkNotNull(status.root);val targets=checkNotNull(actual.targets);val options=targets.first()
        val request=ownedApplicationRequest(OperationRequest.Copy(listOf(source),destination,
            TransferOptions(CopyVerification.SHA256_READ_BACK,options.preserveModificationTime,options.preservePosixMode),binding)) as OperationRequest.Copy
        val manifest=checkNotNull(actual.manifest)
        val record=ArchiveAdmission(id,request,AdmissionPhase.SUBMITTING,attemptPolicy=actual.lease.policy.mutationGuarantee,
            tree=ArchiveManagedTreeFacts(cap.ref,manifest.entries.first().rawName,manifest.sha256,status.nodeCount,status.regularBytes))
        synchronized(monitor){check(!actual.attempted);actual.attempted=true}
        publish(actual,record)
        try{
            val result=actual.lease.submitArchiveTree(request,cap,id){job->synchronized(monitor){check(actual.job==null||actual.job==job);actual.job=job}}
            withContext(NonCancellable){withContext(Dispatchers.IO){publish(actual,record.copy(phase=if(actual.job!=null)AdmissionPhase.TRACKING else AdmissionPhase.UNKNOWN,job=actual.job))}}
            return result
        }catch(primary:Throwable){
            synchronized(monitor){actual.uncertain=true}
            withContext(NonCancellable){withContext(Dispatchers.IO){if(!actual.store.poisoned)try{publish(actual,record.copy(phase=AdmissionPhase.UNKNOWN,job=actual.job))}catch(secondary:Throwable){primary.addSuppressed(secondary)}}}
            throw primary
        }
    }
    suspend fun reconcile(actor:RuntimeArchives,id:String):Outcome<ArchiveAdmission>{
        val actual=actual(actor,id);verify(actor,actual.lease,actual.store)
        if(!actual.attempted)return failed(FailureCode.CONFLICT,"Original tree has no submitted invocation")
        val known=actual.lease.reconcileArchiveInput(id)
        if(known is Outcome.Success)synchronized(monitor){check(actual.job==null||actual.job==known.value);actual.job=known.value}
        val record=checkNotNull(actual.record)
        return Outcome.Success(publish(actual,record.copy(phase=if(actual.disposed)AdmissionPhase.INPUT_DISPOSED else if(actual.job!=null)AdmissionPhase.TRACKING else AdmissionPhase.UNKNOWN,job=actual.job)))
    }
    suspend fun review(actor:RuntimeArchives,id:String):Outcome<ArchiveTreeDiscardReview>{
        val actual=actual(actor,id);verify(actor,actual.lease,actual.store);return reviewActual(actual,false)
    }
    private suspend fun reviewActual(actual:Row,recovery:Boolean):Outcome<ArchiveTreeDiscardReview>{
        synchronized(monitor){if(actual.discarding!=null)return failed(FailureCode.CONFLICT,"Original disposition invocation remains retained; never replay")
            actual.reviews.entries.firstOrNull{!it.value}?.let{return Outcome.Success(it.key)};if(actual.reviews.size>=16)return failed(FailureCode.CONFLICT,"Original tree review custody full")}
        val cap=if(recovery)synchronized(monitor){actual.prepared}?:return failed(FailureCode.AMBIGUOUS_OUTCOME,"No original retained preparation")
            else when(val prepared=prepare(actual)){is Outcome.Failed->return prepared;is Outcome.Success->prepared.value}
        var retained:ArchiveTreeDiscardReview?=null
        val capture:(ManagedTreeDiscardReview)->Unit={review->
            val wrapper=ArchiveTreeDiscardReview.issue(reviewIssuer,review)
            synchronized(monitor){check(actual.reviews.size<16);actual.reviews[wrapper]=false;retained=wrapper}
        }
        val result=if(recovery)resident.reviewOriginalTree(cap,capture)else actual.lease.reviewArchiveTree(cap,capture)
        return when(result){is Outcome.Failed->result;is Outcome.Success->Outcome.Success(checkNotNull(retained))}
    }
    suspend fun closeReview(actor:RuntimeArchives,id:String,review:ArchiveTreeDiscardReview):Outcome<Unit>{
        val actual=actual(actor,id);verify(actor,actual.lease,actual.store);return closeReviewActual(actual,review,false)
    }
    private suspend fun closeReviewActual(actual:Row,review:ArchiveTreeDiscardReview,recovery:Boolean):Outcome<Unit>{
        synchronized(monitor){if(actual.reviews[review]!=false)return failed(FailureCode.CHANGED,"Original unused tree review required")}
        val captured:()->Unit={synchronized(monitor){check(actual.reviews.remove(review)==false)};Unit}
        return if(recovery)resident.closeOriginalTreeReview(review.resolve(reviewIssuer),captured)else actual.lease.closeArchiveTreeReview(review.resolve(reviewIssuer),captured)
    }
    suspend fun discard(actor:RuntimeArchives,id:String,review:ArchiveTreeDiscardReview,choice:ManagedTreeDiscardChoice):Outcome<ManagedTreeDiscardReceipt>{
        val actual=actual(actor,id);verify(actor,actual.lease,actual.store);return discardActual(actual,review,choice,false)
    }
    private suspend fun discardActual(actual:Row,review:ArchiveTreeDiscardReview,choice:ManagedTreeDiscardChoice,recovery:Boolean):Outcome<ManagedTreeDiscardReceipt>{
        if(!choice.acceptLossOfRecoveryTree)return failed(FailureCode.INVALID_INPUT,"Explicit recovery-tree loss choice required")
        synchronized(monitor){if(actual.reviews[review]!=false||actual.discarding!=null)return failed(FailureCode.CHANGED,"Original unused tree review required");actual.reviews[review]=true;actual.discarding=review;if(recovery)actual.recoveryHadEffect=true}
        actual.record?.let{publish(actual,it.copy(phase=AdmissionPhase.INPUT_DISPOSING))}
        var primary:Throwable?=null
        try{return if(recovery)resident.discardOriginalTree(review.resolve(reviewIssuer),choice)else actual.lease.discardArchiveTree(review.resolve(reviewIssuer),choice)}
        catch(error:Throwable){synchronized(monitor){actual.uncertain=true};primary=error;throw error}
        finally{withContext(NonCancellable){withContext(Dispatchers.IO){
            if(actual.disposed)try{finish(actual)}catch(error:Throwable){synchronized(monitor){actual.uncertain=true};if(primary==null)throw error else primary!!.addSuppressed(error)}
        }}}
    }
    /** Only a genuinely detached original actor has completed its actual source/task
     * handoff. An attached/unknown old generation is never silently resurrected. */
    private suspend fun <T> originalRecovery(id:String,action:suspend(Row)->Outcome<T>):Outcome<T> {
        if(runtimeRetirementDependency())return failed(FailureCode.CONFLICT,"Owned operation cannot enter original outer recovery")
        return recoverySerial.withLock{
            val actual=synchronized(monitor){row?.takeIf{it.id==id}}?:return@withLock failed(FailureCode.NOT_FOUND,"Original retained tree unavailable")
            if(actual.actor!=null)return@withLock failed(FailureCode.CONFLICT,"Original source/generation handoff must complete before outer recovery")
            if(actual.originalLease.resident!==resident||!resident.retiredGeneration(actual.lease)||actual.prepared==null)
                return@withLock failed(FailureCode.CHANGED,"Original resident preparation and retired generation required")
            val stage=actual.stage?:return@withLock failed(FailureCode.AMBIGUOUS_OUTCOME,"Original stage unavailable")
            val token=actual.sourceSettlement?:return@withLock failed(FailureCode.AMBIGUOUS_OUTCOME,"Original source settlement unavailable")
            if(!actual.sourceDetached)return@withLock failed(FailureCode.AMBIGUOUS_OUTCOME,"Original source handoff unconfirmed")
            when(val verified=actual.source.verifiesPreparedTreeSourceSettlement(stage,token)){is Outcome.Failed->return@withLock verified;is Outcome.Success->Unit}
            if(actual.recovery==null){
                val original=actual.store
                infrastructure.residentArchives.reserveRecovery(this,original){view->synchronized(monitor){
                    check(row===actual&&actual.recovery==null);actual.storeBeforeRecovery=original;actual.recovery=view;actual.store=view
                }}
            }
            action(actual)
        }
    }
    suspend fun reviewOriginal(id:String):Outcome<ArchiveTreeDiscardReview> = originalRecovery(id){reviewActual(it,true)}
    suspend fun closeOriginalReview(id:String,review:ArchiveTreeDiscardReview):Outcome<Unit> = originalRecovery(id){actual->
        val result=closeReviewActual(actual,review,true)
        if(result is Outcome.Success&&synchronized(monitor){actual.reviews.isEmpty()&&!actual.recoveryHadEffect}){
            val view=checkNotNull(actual.recovery);view.close()
            synchronized(monitor){actual.store=checkNotNull(actual.storeBeforeRecovery);actual.storeBeforeRecovery=null;actual.recovery=null}
        }
        result
    }
    suspend fun discardOriginal(id:String,review:ArchiveTreeDiscardReview,choice:ManagedTreeDiscardChoice):Outcome<ManagedTreeDiscardReceipt> =
        originalRecovery(id){discardActual(it,review,choice,true)}
    suspend fun retired(engine:DurableJobEngine,event:ManagedTreeRetirement){
        check(engine.recognizesManagedTreeRetirement(event,event.admission))
        val actual=synchronized(monitor){checkNotNull(row).also{check(it.prepared===event.admission&&it.retirement==null);it.retirement=event}}
        val actualReview=synchronized(monitor){checkNotNull(actual.discarding).also{check(actual.reviews[it]==true)}}
        actualReview.observedRetirement(reviewIssuer,event.receipt) // Original private call/event, before cancellable delivery.
        val stage=checkNotNull(actual.stage)
        when(val ack=stage.acknowledgeDisposition(event.disposition)){
            is Outcome.Failed->{synchronized(monitor){actual.uncertain=true};throw ContentCloseException(ack.failure)}
            is Outcome.Success->synchronized(monitor){actual.disposed=true}
        }
    }
    private fun finish(actual:Row){
        check(actual.retirement!=null&&actual.disposed)
        actual.record?.let{record->
            val confirmed=publish(actual,record.copy(phase=AdmissionPhase.INPUT_DISPOSED,job=actual.job))
            val ack=actual.store.removeExact(confirmed).also{issued->synchronized(monitor){check(actual.removal==null);actual.removal=issued}}
            when(val retired=actual.store.retireRemoval(ack)){is Outcome.Failed->throw ContentCloseException(retired.failure);is Outcome.Success->Unit}
        }
        actual.recovery?.close() // Only after same event, Native stage ACK and exact metadata retirement.
        checkNotNull(actual.discarding).metadataRetired(reviewIssuer)
        synchronized(monitor){check(row===actual);row=null}
    }
    private fun <T> Outcome<T>.value():T=when(this){is Outcome.Success->value;is Outcome.Failed->throw ContentCloseException(failure)}
    private fun failed(code:FailureCode,message:String)=Outcome.Failed(Failure(code,message))
}
