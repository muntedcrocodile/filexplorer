package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.archives.ArchivePrivateContents
import dev.muntedcrocodile.filexplorer.archives.ArchivePrivateTrees
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import java.util.IdentityHashMap

/** One actual Application journal/controller/session/engine, never a file-generation
 * resource. Construction performs no IO. All partial openings stay reachable here. */
internal class ApplicationResidentJobs(private val owner:ApplicationInfrastructure) {
    internal class Lease private constructor(internal val resident:ApplicationResidentJobs,
        internal val generation:ApplicationInfrastructure.Generation,internal val policy:JobPolicy):JobControlPort {
        private class Call(val lease:Lease):ThreadContextElement<Call?>,AbstractCoroutineContextElement(Key) {
            companion object Key:CoroutineContext.Key<Call>{private val current=ThreadLocal<Call?>();fun onThread()=current.get()}
            override fun updateThreadContext(context:CoroutineContext)=current.get().also{current.set(this)}
            override fun restoreThreadContext(context:CoroutineContext,oldState:Call?){current.set(oldState)}
        }
        internal val files=BackendFileWorkspace(resident.registry(),this)
        internal var closing=false
        internal var calls=0
        internal var settled=CompletableDeferred<Unit>().also{it.complete(Unit)}
        private val policies=java.util.concurrent.ConcurrentHashMap<JobId,JobPolicy>()
        internal companion object {fun issue(owner:ApplicationResidentJobs,generation:ApplicationInfrastructure.Generation,policy:JobPolicy)=Lease(owner,generation,policy)}
        private suspend fun <T> call(action:suspend(DurableJobEngine)->Outcome<T>):Outcome<T> {
            val engine=resident.admit(this)?:return Outcome.Failed(Failure(FailureCode.CHANGED,"Original job generation is not admitted"))
            try{return withContext(Call(this)){action(engine)}}finally{resident.settled(this)}
        }
        override suspend fun submit(request:OperationRequest):Outcome<JobId> = call{actual->
            actual.submitWithPolicy(request,policy).also{if(it is Outcome.Success)policies[it.value]=policy}
        }
        override suspend fun submitManagedInput(request:OperationRequest,admission:ManagedInputAdmission):Outcome<JobId> = call{actual->
            actual.submitManagedInputWithPolicy(request,admission,policy).also{if(it is Outcome.Success)policies[it.value]=policy}
        }
        override suspend fun reserveManagedInputPreparation(expectedBytes:Long,retain:(ManagedInputPreparation)->Unit)=call{it.reserveManagedInputPreparation(expectedBytes,retain)}
        override suspend fun prepareReservedManagedInput(original:ManagedInputPreparation,bytes:ByteArray)=call{it.prepareReservedManagedInput(original,bytes)}
        override suspend fun settleUnstartedManagedInput(original:ManagedInputPreparation,retain:(ManagedInputUnstartedSettlement)->Unit)=call{it.settleUnstartedManagedInput(original,retain)}
        override suspend fun verifyUnstartedManagedInputSettlement(original:ManagedInputPreparation,settlement:ManagedInputUnstartedSettlement)=call{it.verifyUnstartedManagedInputSettlement(original,settlement)}
        override suspend fun prepareManagedInput(bytes:ByteArray,retain:(ManagedInputPreparation)->Unit)=call{it.prepareManagedInput(bytes,retain)}
        override suspend fun recoverPreparedManagedInput(original:ManagedInputPreparation,retain:(PreparedManagedInput)->Unit)=call{it.recoverPreparedManagedInput(original,retain)}
        override suspend fun prepareManagedInputFrom(request:StrictReadRequest,admission:PrivateReadAdmission,retain:(ManagedInputPreparation)->Unit)=
            call{it.prepareManagedInputFrom(request,admission,retain)}
        internal suspend fun prepareArchiveInput(request:StrictReadRequest,admission:PrivateReadAdmission,
            retain:(ManagedInputPreparation)->Unit,captured:(PreparedManagedInput)->Unit):Outcome<PreparedManagedInput> = call{engine->
            engine.prepareManagedInputFrom(request,admission,retain).also{if(it is Outcome.Success)captured(it.value)}
        }
        internal suspend fun inspectArchivePreparation(actual:PreparedManagedInput,captured:(ManagedInputSeal)->Unit)=call{engine->
            engine.inspectManagedInput(actual).also{if(it is Outcome.Success)captured(it.value)}
        }
        internal suspend fun reviewArchiveInput(admission:ManagedInputAdmission,captured:(Outcome<ManagedInputDiscardReview>)->Unit)=call{engine->
            withContext(NonCancellable){engine.reviewManagedInputDiscard(admission).also(captured)}
        }
        internal suspend fun closeArchiveReview(review:ManagedInputDiscardReview,captured:(Boolean)->Unit)=call{engine->
            withContext(NonCancellable){engine.closeManagedInputDiscardReview(review).also{if(it is Outcome.Success)captured(it.value)}}
        }
        internal suspend fun submitArchiveInput(request:OperationRequest.Copy,admission:ManagedInputAdmission,attempt:String,
            captured:(JobId)->Unit):Outcome<JobId> = call{engine->
            val custody=checkNotNull(resident.custody);val primary=resident.primaryLease()
            val held=custody.hold(primary,attempt,request,emptySet(),exactInvocation=true,resolved=captured)
            if(held is Outcome.Failed)return@call held
            try{
                val returned=withContext(JobAdmissionCapture(attempted={custody.captureAttempt(primary,attempt,it)},
                    rejected={custody.captureRefusal(primary,attempt,it)})){
                    engine.submitManagedInputWithPolicy(request,admission,policy)
                }
                if(returned is Outcome.Success){policies[returned.value]=policy;custody.returned(primary,attempt,returned.value)}
                custody.reconcile(primary,attempt)
            }catch(primaryFailure:Throwable){
                withContext(NonCancellable){try{custody.reconcile(primary,attempt)}catch(secondary:Throwable){primaryFailure.addSuppressed(secondary)}}
                throw primaryFailure
            }
        }
        internal suspend fun reconcileArchiveInput(attempt:String)=call{
            checkNotNull(resident.custody).reconcile(resident.primaryLease(),attempt)
        }
        internal suspend fun prepareArchiveTree(producer:PrivateArchiveTreeProducer,manifest:PrivateArchiveTreeManifest,
            metadata:List<ManagedTreeTargetMetadata>,retain:(PreparedManagedTree)->Unit)=call{it.prepareManagedTree(producer,manifest,metadata,retain)}
        internal suspend fun inspectArchiveTree(actual:PreparedManagedTree)=call{it.inspectManagedTree(actual)}
        internal suspend fun reviewArchiveTree(actual:PreparedManagedTree,captured:(ManagedTreeDiscardReview)->Unit)=call{engine->
            withContext(NonCancellable){engine.reviewManagedTreeDiscard(actual).also{if(it is Outcome.Success)captured(it.value)}}
        }
        internal suspend fun closeArchiveTreeReview(actual:ManagedTreeDiscardReview,captured:()->Unit)=call{engine->
            withContext(NonCancellable){engine.closeManagedTreeDiscardReview(actual).also{if(it is Outcome.Success)captured()}}
        }
        internal suspend fun discardArchiveTree(actual:ManagedTreeDiscardReview,choice:ManagedTreeDiscardChoice)=call{it.discardManagedTree(actual,choice)}
        internal suspend fun submitArchiveTree(request:OperationRequest.Copy,admission:PreparedManagedTree,attempt:String,captured:(JobId)->Unit):Outcome<JobId> = call{engine->
            val custody=checkNotNull(resident.custody);val primary=resident.primaryLease()
            val held=custody.hold(primary,attempt,request,emptySet(),exactInvocation=true,resolved=captured)
            if(held is Outcome.Failed)return@call held
            try{
                val returned=withContext(JobAdmissionCapture(attempted={custody.captureAttempt(primary,attempt,it)},rejected={custody.captureRefusal(primary,attempt,it)})){
                    engine.submitManagedTree(request,admission,policy)
                }
                if(returned is Outcome.Success){policies[returned.value]=policy;custody.returned(primary,attempt,returned.value)}
                custody.reconcile(primary,attempt)
            }catch(primaryFailure:Throwable){withContext(NonCancellable){try{custody.reconcile(primary,attempt)}catch(secondary:Throwable){primaryFailure.addSuppressed(secondary)}};throw primaryFailure}
        }
        override suspend fun managedInputs()=call{it.managedInputs()}
        override suspend fun inspectManagedInput(admission:ManagedInputAdmission)=call{it.inspectManagedInput(admission)}
        override suspend fun inspectManagedInputClaim(admission:ManagedInputAdmission)=call{it.inspectManagedInputClaim(admission)}
        override suspend fun inspectManagedInputDiscard(ref:ManagedInputRef)=call{it.inspectManagedInputDiscard(ref)}
        override suspend fun reviewManagedInputDiscard(admission:ManagedInputAdmission)=call{it.reviewManagedInputDiscard(admission)}
        override suspend fun closeManagedInputDiscardReview(review:ManagedInputDiscardReview)=call{it.closeManagedInputDiscardReview(review)}
        override suspend fun discardManagedInput(review:ManagedInputDiscardReview,choice:ManagedInputDiscardChoice)=call{it.discardManagedInput(review,choice)}
        override suspend fun observe(id:JobId,emit:suspend(JobSnapshot)->Unit)=call{it.observe(id,emit)}
        override suspend fun jobs()=call{it.jobs()}
        override suspend fun control(id:JobId,control:JobControl)=call{it.control(id,control)}
        fun policy(id:JobId):Outcome<JobPolicy> = policies[id]?.let{Outcome.Success(it)}?:Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original admission policy is not observed by this generation"))
        internal suspend fun calledFromSelf()=currentCoroutineContext()[Call]?.lease===this||Call.onThread()?.lease===this
    }
    /** Four actual owner/member/namespace slots, before router freeze; content remains lazy.
     * The root owns these references. Neither pathname equality nor a snapshot reuses one. */
    internal class ArchiveSlot {
        var member:PrivateIoMember?=null;private set
        var opening:PrivateIoFileOpening?=null;private set
        var lock:PrivateIoFile?=null;private set
        var namespace:PrivateContentNamespace?=null;private set
        private var directoryOpening:PrivateIoDirectoryOpening?=null
        fun initialize(parent:PrivateIoMember,index:Int,context:LocalStrictEvidenceContext){
            check(member==null)
            val selected=parent.child("owned-slot-$index",true){member=it}
            val names=selected.listNames(4096){directoryOpening=it}
            check(names.all{it==".filexplorer:owner"}){"Original archive slot content/layout requires explicit recovery; no adoption"}
            val owned=selected.claimFile(".filexplorer:owner",PrivateIoFilePurpose.OWNER_LOCK){opening=it};lock=owned
            val binding=selected.bindStore(owned,this)
            PrivateContentNamespace.openArchive(selected,binding,this,context){namespace=it}
        }
    }
    /** ONE native tree table per original gate. Namespace is a distinct role from
     * the regular four-file pool, captured before Local cohort registration freezes. */
    internal class TreeSlot {
        var member:PrivateIoMember?=null;private set
        var opening:PrivateIoFileOpening?=null;private set
        var lock:PrivateIoFile?=null;private set
        var namespace:PrivateArchiveTreeNamespace?=null;private set
        private var enumeration:PrivateIoDirectoryOpening?=null
        fun initialize(parent:PrivateIoMember,context:LocalStrictEvidenceContext){
            check(member==null)
            val selected=parent.child("owned-tree",true){member=it}
            val names=selected.listNames(4096){enumeration=it}
            check(names.all{it==".filexplorer:owner"}){"Original tree content requires explicit recovery; no adoption"}
            val primary=selected.claimFile(".filexplorer:owner",PrivateIoFilePurpose.OWNER_LOCK){opening=it};lock=primary
            val binding=selected.bindStore(primary,this)
            PrivateArchiveTreeNamespace.open(selected,binding,this,context){namespace=it}
        }
    }
    private val serial=Mutex();private val monitor=Any()
    internal val archiveInputs=ApplicationArchiveInputs(owner,this)
    internal val archiveTreeInputs=ApplicationArchiveTrees(owner,this)
    private val inputRetirements=IdentityHashMap<ManagedInputAdmission,ManagedInputRetirement>()
    private fun inputRetired(event:ManagedInputRetirement){
        val engine=checkNotNull(actualEngine)
        check(engine.recognizesManagedInputRetirement(event,event.admission))
        synchronized(monitor){check(inputRetirements.size<4096&&inputRetirements[event.admission]==null);inputRetirements[event.admission]=event}
        archiveInputs.inputRetired(engine,event) // pure capture/quota only; no metadata IO.
        owner.residentDrafts.inputRetired(engine,event) // Same actual store/input membership; no facts adoption.
    }
    private suspend fun treeRetired(event:ManagedTreeRetirement){
        val engine=checkNotNull(actualEngine)
        check(engine.recognizesManagedTreeRetirement(event,event.admission))
        archiveTreeInputs.retired(engine,event)
    }
    internal fun treePoolFor(actual:Lease):ArchivePrivateTrees{verifyLease(actual,actual.generation);return checkNotNull(archiveTrees)}
    internal fun bindDraftRetirementIssuer(lease:Lease,actual:GateDraftStore){
        verifyLease(lease,lease.generation)
        actual.bindRetirementIssuer(checkNotNull(actualEngine)) // Original concrete issuer, no callback/IO under owner monitor.
    }
    internal fun archivePoolFor(actual:Lease):ArchivePrivateContents {
        verifyLease(actual,actual.generation);return checkNotNull(archiveContents)
    }
    private val leases=IdentityHashMap<Lease,Lease>()
    private val slots=ArrayList<ArchiveSlot>(4)
    private var tree:TreeSlot?=null
    internal fun archiveTreeNamespace(actual:ApplicationInfrastructure.Borrow):PrivateArchiveTreeNamespace {
        owner.verifyBorrow(actual);check(phase=="READY")
        return checkNotNull(tree?.namespace)
    }
    @Volatile private var archiveTrees:ArchivePrivateTrees?=null
    internal fun archiveTrees(actual:ApplicationInfrastructure.Borrow):ArchivePrivateTrees {
        owner.verifyBorrow(actual);check(phase=="READY");return checkNotNull(archiveTrees)
    }
    internal fun treeSnapshot()=archiveTrees?.inspect()
    @Volatile private var archiveContents:ArchivePrivateContents?=null
    internal fun archiveContents(actual:ApplicationInfrastructure.Borrow):ArchivePrivateContents {
        owner.verifyBorrow(actual);check(phase=="READY")
        return checkNotNull(archiveContents)
    }
    /** Audited concrete abort paths stop NEW production and signal only original
     * archive worker/codec tasks. They do not call Native producer/consumer freeze. */
    internal fun stopArchiveAdmission(){archiveTrees?.abort();archiveContents?.abort()}
    internal suspend fun closeArchiveContents():Outcome<Unit> {
        if(phase !in setOf("NEW","QUIESCED","CLOSED"))return Outcome.Failed(Failure(FailureCode.CONFLICT,"Original Engine work must join before physical archive quiescence"))
        val tree=archiveTrees?.closeAndJoin()
        if(tree is Outcome.Failed)return tree
        return archiveContents?.closeAndJoin()?:Outcome.Success(Unit)
    }
    @Volatile private var phase="NEW"
    private var custody:ApplicationJobCustody?=null
    private var primary:JobCustodyLease?=null
    private var journalOpening:OwnedFileJobJournalOpening?=null
    private var journal:OwnedFileJobJournal?=null
    private var wrapped:OwnedJobJournal?=null
    private var nativeSession:ManagedContentCatalogSession?=null
    private var effectSession:JobEffectSession?=null
    private var treeSession:ManagedTreeCatalogSession?=null
    private var actualEngine:DurableJobEngine?=null
    private var registry:BackendRegistry?=null
    private var originalBackends:List<StorageBackend>?=null
    private var probe:PrivateIoProbeOpening?=null
    internal fun ownsCustody(actual:ApplicationJobCustody)=custody===actual&&phase=="READY"
    internal fun reopenReady(actual:ApplicationJobCustody)=ownsCustody(actual)&&synchronized(monitor){leases.isEmpty()}
    fun openingSnapshot()=journalOpening?.snapshot()
    internal fun backends():List<StorageBackend> = checkNotNull(originalBackends)
    internal fun registry():BackendRegistry=checkNotNull(registry)
    internal fun primaryLease():JobCustodyLease=checkNotNull(primary)
    internal fun verifyLease(actual:Lease,generation:ApplicationInfrastructure.Generation){
        owner.verifyGeneration(generation)
        synchronized(monitor){check(actual.resident===this&&actual.generation===generation&&leases[actual]===actual&&!actual.closing&&phase=="READY")}
    }
    internal fun requireGenerationReleased(generation:ApplicationInfrastructure.Generation)=synchronized(monitor){
        check(leases.keys.none{it.generation===generation}){"Original job generation lease remains registered"}
    }
    internal fun permitsGenerationBorrow()=phase=="READY"&&synchronized(monitor){leases.isEmpty()}
    internal suspend fun borrow(actual:ApplicationInfrastructure.Borrow,policy:JobPolicy,actualCustody:ApplicationJobCustody,
        suppliedBackends:()->List<StorageBackend>,retain:(Lease)->Unit):Lease=serial.withLock {
        owner.verifyBorrow(actual)
        if(phase=="NEW"){
            phase="OPENING";custody=actualCustody
            try{
                primary=actualCustody.reserve().value()
                val port=owner.localPort(actual.generation)
                val proof=owner.reservePrivateBootstrap(actual.generation)
                val context=owner.issuedContext(actual.generation)
                // Store the actual slot BEFORE child/lock/namespace operations.
                val archiveParent=actual.privateDirectories.getValue("archives")
                repeat(4){index->ArchiveSlot().also{slots+=it}.initialize(archiveParent,index,context)}
                val namespaces=slots.map{checkNotNull(it.namespace)}
                ArchivePrivateContents.open(namespaces,{actual->check(archiveContents==null);archiveContents=actual})
                port.archiveNamespaces(namespaces,proof)
                val treeSlot=TreeSlot().also{tree=it};treeSlot.initialize(archiveParent,context)
                port.archiveTreeNamespace(checkNotNull(treeSlot.namespace),proof)
                ArchivePrivateTrees.open(checkNotNull(treeSlot.namespace),checkNotNull(archiveContents),{actual->
                    check(archiveTrees==null);archiveTrees=actual
                },onProducerCaptured=archiveTreeInputs::producerCaptured,onManifestCaptured=archiveTreeInputs::manifestCaptured)
                // SAME original namespace/cache, captured before any producer/Native begin.
                val external=ArrayList<StorageBackend>()
                val iterator=suppliedBackends().iterator()
                while(iterator.hasNext()){
                    check(external.size<16);val backend=iterator.next()
                    check(backend !is LocalStorageBackend && backend.id!=port.id){"Original Local member cannot be replaced"};external+=backend
                }
                originalBackends=java.util.Collections.unmodifiableList(listOf(port)+external+actual.remotes.backends)
                registry=BackendRegistry(checkNotNull(originalBackends))
                val member=actual.privateDirectories.getValue("jobs")
                for(name in listOf("jobs.sqlite","jobs.sqlite.owner","jobs.sqlite-wal","jobs.sqlite-shm","jobs.sqlite-journal")){
                    val result=member.probe(name){probe=it};probe=null
                    check(result is PrivateIoProbe.Missing){"Original SQLite journal requires explicit maintenance"}
                }
                journal=OwnedFileJobJournal.open(member){journalOpening=it}
                val original=checkNotNull(journal)
                owner.verifyStore(actual.generation,original.binding,original)
                wrapped=OwnedJobJournal(original)
                val factory=original.managedInputsWithRetirement(context,retainSession={session->
                    check(nativeSession==null);nativeSession=session;port.retainSession(session,proof)
                },onSessionReady={session->check(nativeSession===session);port.sessionReady(session,proof)},onInputRetired=::inputRetired).withTrees(checkNotNull(treeSlot.namespace),retainSession={session->
                    check(treeSession==null);treeSession=session
                },onTreeRetired=::treeRetired)
                val effects=original.jobEffects(retainSession={session->
                    check(effectSession==null);effectSession=session
                },onSessionReady={session->
                    check(effectSession===session)
                    // The actual original Root receives its issuer BEFORE start/worker wake.
                    actual.remotes.installJobEffectIssuer(session.reserveBackendIssuer(actual.remotes))
                })
                val opened=DurableJobEngine.openManagedWithEffects(checkNotNull(registry),checkNotNull(wrapped),factory,effects,policy){engine->
                    check(actualEngine==null);actualEngine=engine;actualCustody.capture(checkNotNull(primary),engine)
                }
                check(actualEngine===opened)
                actualCustody.activate(checkNotNull(primary));actualCustody.ready(checkNotNull(primary)).value()
                phase="READY"
            }catch(original:Throwable){phase="HELD";throw original}
        }
        check(phase=="READY"&&custody===actualCustody)
        val lease=synchronized(monitor){check(leases.size<16);Lease.issue(this,actual.generation,policy).also{leases[it]=it}}
        retain(lease) // Before cancellable return; cleanup can release SAME actual lease.
        lease
    }
    internal fun retiredGeneration(actual:Lease):Boolean=synchronized(monitor){
        actual.resident===this&&actual.calls==0&&(leases[actual]!==actual||actual.closing)
    }
    /** Original custody only; serialized against actual final Engine/journal close.
     * No preparation, submission, connection or generation resurrection is exposed. */
    private suspend fun <T> recovery(action:suspend(DurableJobEngine)->Outcome<T>):Outcome<T> {
        if(runtimeRetirementDependency())return Outcome.Failed(Failure(FailureCode.CONFLICT,"Owned operation cannot enter outer resident recovery"))
        return withContext(ResidentRecoveryOperation()){serial.withLock{
            if(phase !in setOf("READY","QUIESCED"))return@withLock held()
            action(checkNotNull(actualEngine))
        }}
    }
    internal suspend fun reviewOriginalTree(actual:PreparedManagedTree,captured:(ManagedTreeDiscardReview)->Unit)=recovery{engine->
        withContext(NonCancellable){engine.reviewManagedTreeDiscard(actual).also{if(it is Outcome.Success)captured(it.value)}}
    }
    internal suspend fun closeOriginalTreeReview(actual:ManagedTreeDiscardReview,captured:()->Unit)=recovery{engine->
        withContext(NonCancellable){engine.closeManagedTreeDiscardReview(actual).also{if(it is Outcome.Success)captured()}}
    }
    internal suspend fun discardOriginalTree(actual:ManagedTreeDiscardReview,choice:ManagedTreeDiscardChoice)=recovery{it.discardManagedTree(actual,choice)}
    private fun admit(actual:Lease):DurableJobEngine? {
        try{owner.verifyGeneration(actual.generation)}catch(_:IllegalStateException){return null}
        return synchronized(monitor){
            if(phase!="READY"||leases[actual]!==actual||actual.closing||actual.calls>=64)null
            else{if(actual.calls++==0)actual.settled=CompletableDeferred();actualEngine}
        }
    }
    private fun settled(actual:Lease)=synchronized(monitor){
        check(leases[actual]===actual&&actual.calls>0)
        if(--actual.calls==0)actual.settled.complete(Unit)
    }
    internal suspend fun release(actual:Lease){
        check(!actual.calledFromSelf()){"Job call cannot join its own generation"}
        withContext(NonCancellable+Dispatchers.IO){
            val settled=synchronized(monitor){check(leases[actual]===actual);actual.closing=true;actual.settled}
            settled.await()
            synchronized(monitor){check(actual.calls==0&&leases.remove(actual)===actual)}
        }
    }
    /** Stop and join actual work while the SAME journal/controllers stay available
     * for typed late closure and durable effect acknowledgement. */
    internal suspend fun quiesceWorkAndJoin():Outcome<Unit> {
        if(runtimeRetirementDependency())return Outcome.Failed(Failure(FailureCode.CONFLICT,"Active operation cannot join resident work"))
        return withContext(NonCancellable+Dispatchers.IO){serial.withLock{
            if(phase in setOf("NEW","CLOSED","QUIESCED"))return@withLock Outcome.Success(Unit)
            if(phase!="READY"||synchronized(monitor){leases.isNotEmpty()})return@withLock held()
            val result=checkNotNull(custody).quiesceWork(checkNotNull(primary))
            if(result is Outcome.Success)phase="QUIESCED"
            else if((result as Outcome.Failed).failure.code!=FailureCode.CONFLICT)phase="HELD"
            result
        }}
    }
    internal suspend fun reconcileEffects():Outcome<Unit> {
        if(runtimeRetirementDependency())return Outcome.Failed(Failure(FailureCode.CONFLICT,"Active operation cannot publish its outer effect custody"))
        return withContext(NonCancellable+Dispatchers.IO){serial.withLock{
            if(phase in setOf("NEW","CLOSED"))return@withLock Outcome.Success(Unit)
            if(phase!="QUIESCED")return@withLock held()
            val result=checkNotNull(actualEngine).reconcileJobEffects()
            if(result is Outcome.Failed&&result.failure.code!=FailureCode.CONFLICT)phase="HELD"
            result
        }}
    }
    /** Final engine/journal retirement AFTER actual backend IO and metadata ACKs;
     * never file-policy release. Known references stay drainable. */
    internal suspend fun closeAndJoin():Outcome<Unit> {
        if(runtimeRetirementDependency())return Outcome.Failed(Failure(FailureCode.CONFLICT,"Active operation cannot close resident jobs"))
        return withContext(NonCancellable+Dispatchers.IO){serial.withLock{
            if(phase=="CLOSED"||phase=="NEW"){phase="CLOSED";return@withLock Outcome.Success(Unit)}
            if(phase!="QUIESCED"||synchronized(monitor){leases.isNotEmpty()})return@withLock held()
            val result=checkNotNull(custody).quiesce(checkNotNull(primary))
            if(result is Outcome.Success)phase="CLOSED"
            else if((result as Outcome.Failed).failure.code!=FailureCode.CONFLICT)phase="HELD"
            result
        }}
    }
    private fun held()=Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original resident job resources remain held"))
    private fun <T> Outcome<T>.value():T=when(this){is Outcome.Success->value;is Outcome.Failed->throw RuntimeUnavailable()}
}
