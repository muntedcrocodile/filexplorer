package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.io.IOException

/** Opting into CHECKED accepts the documented check-to-syscall race. This choice is persisted
 * at submit and is never changed on reconstruction. It does not supply missing backend evidence. */
data class JobPolicy(val mutationGuarantee: MutationGuarantee = MutationGuarantee.CONDITIONAL, val recursiveLimits: RecursiveJobLimits = RecursiveJobLimits())

/** Single-owner serial queue. Use open/shutdown from an IO context; FileWorkspace dispatches
 * port calls. User-content IO ONLY uses StorageBackend. No Android background-service promises. */
class DurableJobEngine private constructor(
    private val registry: BackendRegistry, private val journal: JobJournal, private val policy: JobPolicy,
    initial: List<WorkJob>, initialInputs: List<ManagedInputRecord> = emptyList(),
    managedFactory: ManagedInputFactory? = null, initialDisposed: List<ManagedDisposedHistory> = emptyList(),
    private val effectFactory:JobEffectFactory?=null, initialEffects:List<JobIoEffectRecord> = emptyList(),
    initialTrees:List<ManagedTreeRecord> = emptyList(),initialIncomplete:List<ManagedIncompleteTreeRecord> = emptyList(),
) : JobControlPort {
    private val mutex = Mutex()
    private val records = initial.map { it.copy(request = canonicalOperationRequest(it.request)) }.associateByTo(linkedMapOf()) { it.id }
    private val managedInputs = initialInputs.associateByTo(java.util.concurrent.ConcurrentHashMap()) { it.ref }
    private val disposedInputs = initialDisposed.toMutableList() // Durable facts only, never reopened native ownership.
    private val managedTrees=initialTrees.associateByTo(java.util.concurrent.ConcurrentHashMap()){it.ref}
    private val incompleteTrees=initialIncomplete.associateByTo(java.util.concurrent.ConcurrentHashMap()){it.ref}
    private val effectIssuer=Any()
    private var effectSession:JobEffectSession?=null // Captured before native binding/App callbacks.
    private val effectRecords=initialEffects.associateByTo(linkedMapOf()){it.entry}
    private var confirmedEffects=effectRecords.values.toList()
    private val pendingEffectUnits=java.util.IdentityHashMap<JobEffectUse,Job>()
    private val effectState=Any()
    private val effectPublication=Mutex()
    private val workStopping=Mutex()
    private val custodyCalls=Mutex()
    private class CustodyExecution(val owner:Any):ThreadContextElement<CustodyExecution?>,
        kotlin.coroutines.AbstractCoroutineContextElement(Key) {
        companion object Key:kotlin.coroutines.CoroutineContext.Key<CustodyExecution>{
            private val thread=ThreadLocal<CustodyExecution?>();fun onThread()=thread.get()
        }
        override fun updateThreadContext(context:kotlin.coroutines.CoroutineContext)=thread.get().also{thread.set(this)}
        override fun restoreThreadContext(context:kotlin.coroutines.CoroutineContext,oldState:CustodyExecution?){thread.set(oldState)}
    }
    private class EngineExecution(val owner:Any):ThreadContextElement<EngineExecution?>,
        kotlin.coroutines.AbstractCoroutineContextElement(Key),NegativeRetirementContext{
        companion object Key:kotlin.coroutines.CoroutineContext.Key<EngineExecution>{
            private val thread=ThreadLocal<EngineExecution?>()
            fun onThread()=thread.get()
        }
        override fun updateThreadContext(context:kotlin.coroutines.CoroutineContext)=thread.get().also{thread.set(this)}
        override fun restoreThreadContext(context:kotlin.coroutines.CoroutineContext,oldState:EngineExecution?){thread.set(oldState)}
    }
    private val managedAdmitting = HashSet<JobId>() // Engine mutex; actual native consumer before worker admission.
    private val snapshots = MutableStateFlow(records.mapValues { it.value.snapshot() })
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val managedRetirementIssuer=Any()
    private val managedController = managedFactory?.let {
        ManagedInputController(it, journal, managedInputs, disposedInputs, scope, managedRetirementIssuer, ::change, ::captureObserved) { id -> records[id] }
    }
    private val managedTreeController=managedFactory?.treeNamespace?.let{
        ManagedTreeController(checkNotNull(managedController),managedTrees,scope,checkNotNull(managedFactory),managedRetirementIssuer,::captureObserved){id->records[id]}
    }
    private val incompleteTreeController=managedTreeController?.let{actual->
        ManagedIncompleteTreeController(incompleteTrees,actual::inspectIncomplete,::captureObserved,scope,managedRetirementIssuer,actual::disposeIncomplete,checkNotNull(managedFactory)::incompleteTreeRetired)
    }
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val active = MutableStateFlow<JobId?>(null)
    private val closing = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var unusable = false
    @Volatile private var workerFailure: Throwable? = null
    /** Actual retained primary for module-owned diagnostics/tests; never an IO/cleanup capability. */
    internal fun actualWorkerFailure(): Throwable? = workerFailure
    private val observedStreams = ObservedStreamOwnership { unusable = true }
    @Volatile private var admissionEnabled = false
    @Volatile private var journalCloseConfirmed = false
    @Volatile private var workQuiesced = false
    private val shutdownMutex = Mutex()
    private var shutdownFailure: Throwable? = null
    private data class AddressKey(val job: JobId, val item: ItemId, val backend: String, val operation: String, val location: Location, val interpretation: ObservedPathInterpretation)
    private fun addressKeys() = buildSet {
        for (job in records.values) for (item in job.items) item.observedOutput?.let {
            add(AddressKey(job.id, item.snapshot.id, it.backendId, it.operationId, it.location, it.interpretation))
        }
    }
    private var confirmedAddresses = addressKeys()
    private var committedRequests = records.mapValues { canonicalOperationRequest(it.value.request) }
    private var confirmedDispositions = dispositionReceipts(initialInputs,initialDisposed)
    private val admissionRefusals = java.util.IdentityHashMap<JobAdmissionRefusal, JobAdmissionRefusalFacts>()
    private data class CapturedAdmission(val request: OperationRequest, val id: JobId)
    private val admissionAttempts = java.util.IdentityHashMap<JobAdmissionAttempt, CapturedAdmission>()
    fun recognizesAdmissionAttempt(token: JobAdmissionAttempt, request: OperationRequest): Boolean = synchronized(admissionRefusals) {
        admissionAttempts[token]?.request == request
    }
    /** A reserved ID is never exposed as a confirmed admission after a failed save. */
    suspend fun inspectAdmissionAttempt(token: JobAdmissionAttempt): Outcome<JobAdmissionAttemptFacts> {
        val actual = synchronized(admissionRefusals) { admissionAttempts[token] }
            ?: return Outcome.Failed(Failure(FailureCode.CHANGED, "Admission attempt is foreign or retired"))
        return mutex.withLock { Outcome.Success(JobAdmissionAttemptFacts(actual.request,
            actual.id.takeIf { committedRequests[it] == actual.request })) }
    }
    fun retireAdmissionAttempt(token: JobAdmissionAttempt) { synchronized(admissionRefusals) { admissionAttempts.remove(token) } }
    /** Actual issuer membership only; no journal IO, admission or file-operation authority. */
    fun inspectAdmissionRefusal(token: JobAdmissionRefusal): Outcome<JobAdmissionRefusalFacts> = synchronized(admissionRefusals) {
        admissionRefusals[token]?.let { Outcome.Success(it) }
            ?: Outcome.Failed(Failure(FailureCode.CHANGED, "Admission refusal is foreign or retired"))
    }
    fun retireAdmissionRefusal(token: JobAdmissionRefusal) { synchronized(admissionRefusals) { admissionRefusals.remove(token) } }

    private val worker = scope.launch {
        try {
            for (signal in wake) {
                while (true) {
                    val job = mutex.withLock {
                        records.values.firstOrNull { it.id !in managedAdmitting && (it.state == JobState.QUEUED || it.state == JobState.CANCELLING) }?.also {
                            if (it.state == JobState.QUEUED) it.state = JobState.RUNNING
                            active.value = it.id
                            commit()
                        }
                    } ?: break
                    try {
                        var actualScope: Job? = null
                        var primary:Throwable?=null
                        try {
                            coroutineScope {
                                actualScope = currentCoroutineContext()[Job]
                                managedController?.captureExecutionScope(job,checkNotNull(actualScope))
                                managedTreeController?.captureExecutionScope(job,checkNotNull(actualScope))
                                execute(job)
                                if (job.state != JobState.PAUSED) managedTreeController?.freezeJob(job)
                            }
                        }catch(stopped:Throwable){primary=stopped;throw stopped}
                        finally {
                            actualScope?.let { scope ->
                                var settlementFailure:Throwable?=null
                                withContext(NonCancellable){
                                    // coroutineScope has actually joined on success AND cancellation.
                                    // Closing admission must not suppress original resource settlement.
                                    try{
                                        check(scope.isCompleted)
                                        managedController?.finishExecutionScope(job,scope)
                                    }catch(settlement:Throwable){settlementFailure=settlement}
                                    try{managedTreeController?.finishExecutionScope(job,scope)}
                                    catch(settlement:Throwable){
                                        if(settlementFailure==null)settlementFailure=settlement
                                        else if(settlementFailure!==settlement)settlementFailure!!.addSuppressed(settlement)
                                    }
                                }
                                settlementFailure?.let{settlement->
                                    if(primary!=null){if(settlement!==primary)primary.addSuppressed(settlement)}else throw settlement
                                }
                            }
                        }
                    } finally { active.value = null }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Throwable) { if (workerFailure == null) workerFailure = e; unusable = true; active.value = null } // retain original, no further effects
    }
    companion object {
        suspend fun open(registry: BackendRegistry, journal: JobJournal, policy: JobPolicy = JobPolicy(),
            onOwnerOpened: (DurableJobEngine) -> Unit = {}): DurableJobEngine =
            openActual(registry, journal, policy, null, null, onOwnerOpened)
        suspend fun openManaged(registry: BackendRegistry, journal: JobJournal, factory: ManagedInputFactory,
            policy: JobPolicy = JobPolicy(), onOwnerOpened: (DurableJobEngine) -> Unit = {}): DurableJobEngine =
            openActual(registry, journal, policy, factory, null, onOwnerOpened)
        suspend fun openWithEffects(registry:BackendRegistry,journal:JobJournal,effects:JobEffectFactory,
            policy:JobPolicy=JobPolicy(),onOwnerOpened:(DurableJobEngine)->Unit={}):DurableJobEngine =
            openActual(registry,journal,policy,null,effects,onOwnerOpened)
        suspend fun openManagedWithEffects(registry:BackendRegistry,journal:JobJournal,factory:ManagedInputFactory,effects:JobEffectFactory,
            policy:JobPolicy=JobPolicy(),onOwnerOpened:(DurableJobEngine)->Unit={}):DurableJobEngine =
            openActual(registry,journal,policy,factory,effects,onOwnerOpened)
        private suspend fun openActual(registry: BackendRegistry, journal: JobJournal, policy: JobPolicy,
            factory: ManagedInputFactory?, effects:JobEffectFactory?, onOwnerOpened: (DurableJobEngine) -> Unit): DurableJobEngine {
            effects?.requireJournal(journal)
            factory?.requireJournal(journal) // No caller-implemented forwarding/membership assertion.
            var opened: DurableJobEngine? = null
            var cleanupAttempted = false
            suspend fun cleanup(primary: Throwable) {
                if (cleanupAttempted) return
                cleanupAttempted = true
                withContext(NonCancellable + Dispatchers.IO) {
                    try { opened?.shutdown() ?: journal.close() }
                    catch (_: Throwable) { primary.addSuppressed(RetainedJobOwnerFailure(opened ?: journal)) }
                }
            }
            try { return withContext(Dispatchers.IO) { try {
                val image = journal.load()?.let(JournalCodec::decodeImage) ?: JobJournalImage(emptyList(), emptyList())
                if(image.requiresEffectCustody&&effects==null)throw IOException("Original journal requires concrete effect custody; no legacy execution downgrade")
                val records = image.jobs
                val managed = image.managedInputs.map { it.afterRestart() }
                val trees=image.managedTrees.map{it.afterRestart()}
                val incomplete=image.incompleteTrees.map{it.afterRestart()}
                // A persisted lookup is not a live consumer/producer or read-admission permit.
                // Retain every original fact and stop unfinished claimed work before any wake.
                for (input in managed) input.jobId?.let { id ->
                    val job = records.single { it.id == id }
                    if (input.phase != ManagedInputPhase.DISPOSED && job.state !in terminalJobs) {
                        job.state = JobState.NEEDS_ATTENTION
                        job.items.filter { it.snapshot.state !in settledItems }.forEach { item ->
                            item.snapshot = item.snapshot.copy(state = ItemState.NEEDS_ATTENTION,
                                failures = item.snapshot.failures + Failure(FailureCode.AMBIGUOUS_OUTCOME,
                                    "Managed input consumer requires its original live issuer; no replay authority reconstructed"))
                        }
                    }
                }
                for(record in image.effects)if(!record.localRetirementConfirmed||!record.executionScopeJoined){
                    val job=records.single{it.id==record.job};job.state=JobState.NEEDS_ATTENTION
                    val item=job.items.single{it.snapshot.id==record.item}
                    item.snapshot=item.snapshot.copy(state=ItemState.NEEDS_ATTENTION,failures=item.snapshot.failures+
                        Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original remote effect retirement was unconfirmed; no live ownership reconstructed"))
                }
                for (job in records) {
                    var uncertain = false
                    if (job.plan?.nodes?.any { it.targetMetadata != null } == true && job.state !in terminalJobs) {
                        // Destination intent and original source facts cannot reconstruct
                        // the original native tree, catalog consumer or read admissions.
                        uncertain = true
                        job.state = JobState.NEEDS_ATTENTION
                        job.items.filter { it.snapshot.state !in settledItems }.forEach { item ->
                            item.snapshot = item.snapshot.copy(state = ItemState.NEEDS_ATTENTION,
                                failures = item.snapshot.failures + Failure(FailureCode.AMBIGUOUS_OUTCOME,
                                    "Original private tree issuer is unavailable after restart; no consumer reconstructed"))
                        }
                    }
                    val outputNeedsBinding = job.request is OperationRequest.Copy || job.request is OperationRequest.Move ||
                        job.request is OperationRequest.Create || job.request is OperationRequest.CreateLink ||
                        job.request is OperationRequest.Rename || job.request is OperationRequest.ReplaceContent
                    if (outputNeedsBinding && job.binding == null && job.request.observedPathConsent() == null) {
                        for (item in job.items.filter { it.snapshot.state !in settledItems }) {
                            uncertain = true
                            item.snapshot = item.snapshot.copy(state = ItemState.NEEDS_ATTENTION,
                                failures = item.snapshot.failures + Failure(FailureCode.AMBIGUOUS_OUTCOME, "Older unfinished output has no durable chosen-directory binding"))
                        }
                        if (uncertain) job.state = JobState.NEEDS_ATTENTION
                    }
                    val unknownPublished = job.request.observedPathConsent() == null && job.items.any { it.snapshot.checkpoint?.publishedObject != null && it.publicationStage == null }
                    if (unknownPublished && job.state !in terminalJobs && job.items.any { it.snapshot.state !in settledItems }) {
                        uncertain = true
                        job.state = JobState.NEEDS_ATTENTION
                        for (item in job.items.filter { it.snapshot.state !in settledItems }) item.snapshot = item.snapshot.copy(state = ItemState.NEEDS_ATTENTION,
                            failures = item.snapshot.failures + Failure(FailureCode.AMBIGUOUS_OUTCOME, "Older unfinished publication has no owned-stage disposition; no cleanup authority inferred"))
                    }
                    for (item in job.items) {
                        if (item.snapshot.state in settledItems) continue
                        val interruptedStream = (item.observedCreation?.method?.let { it != ObservedCreationMethod.SPLIT_FRESH } == true ||
                            item.observedReplacementPlan?.method == ObservedReplacementMethod.OWNED_HANDLE) &&
                            (item.snapshot.state == ItemState.RUNNING || item.snapshot.completedBytes > 0 || item.snapshot.observedPathResult?.streamedBodyBytesWritten != null ||
                                item.snapshot.checkpoint?.phase?.let { it != TransferPhase.PREPARING } == true)
                        if (interruptedStream || item.intent != null || (job.request.observedPathConsent() != null && item.observedOutput != null) || item.snapshot.checkpoint?.phase == TransferPhase.DELETING_SOURCE ||
                            (item.snapshot.checkpoint?.phase == TransferPhase.PUBLISHING && item.publicationStage == null)) {
                            uncertain = true
                            item.snapshot = item.snapshot.copy(state = ItemState.NEEDS_ATTENTION,
                                failures = item.snapshot.failures + Failure(FailureCode.AMBIGUOUS_OUTCOME, "Interrupted side effect requires reconciliation", item.snapshot.source))
                        } else if (job.state !in setOf(JobState.PAUSED, JobState.CANCELLED, JobState.NEEDS_ATTENTION)) {
                            item.snapshot = item.snapshot.copy(state = ItemState.PENDING)
                        }
                    }
                    if (uncertain) job.state = JobState.NEEDS_ATTENTION
                    else if (job.state == JobState.RUNNING) job.state = JobState.QUEUED
                    else if (job.state == JobState.CANCELLING) {
                        job.state = JobState.CANCELLED
                        job.items.filter { it.snapshot.state !in settledItems }.forEach { it.snapshot = it.snapshot.copy(state = ItemState.CANCELLED) }
                    }
                }
                journal.save(JournalCodec.encodeImage(JobJournalImage(records, managed, image.disposedInputs,image.effects,image.requiresEffectCustody,trees,incomplete),if(incomplete.isNotEmpty())15 else if(image.effects.any{it.request is JobLocalIoRequest||it.returnedAddress!=null&&it.returnedAddress !is Location.Remote})14 else if(trees.isNotEmpty()||records.any{it.plan?.nodes?.any{node->node.targetMetadata!=null}==true})13 else if(image.jobs.any{(it.request as? OperationRequest.Copy)?.destinationRawName!=null})12 else if(effects!=null||image.effects.isNotEmpty())11 else 10))
                DurableJobEngine(registry, journal, policy, records, managed, factory, image.disposedInputs,effects,image.effects,trees,incomplete).also {
                    opened = it
                    onOwnerOpened(it) // synchronous custody publication BEFORE native catalog/wake/return
                    it.managedController?.open()
                    it.managedTreeController?.open()
                    effects?.open(it.effectIssuer){actual->check(it.effectSession==null);it.effectSession=actual}
                    check(!it.closing.get() && !it.journalCloseConfirmed && it.worker.isActive) { "Original job owner was retired during opening" }
                    currentCoroutineContext().ensureActive() // cancellation can still race the wake
                    it.admissionEnabled = true; it.wake.trySend(Unit)
                }
            } catch (failure: Throwable) { cleanup(failure); throw failure } } }
            catch (failure: Throwable) { cleanup(failure); throw failure }
        }
        private fun dispositionReceipts(inputs:List<ManagedInputRecord>,history:List<ManagedDisposedHistory>):Map<ManagedInputRef,ManagedInputDiscardReceipt> {
            val result=history.associate { it.original.ref to it.receipt }.toMutableMap()
            for(row in inputs)if(row.phase==ManagedInputPhase.DISPOSED&&row.discardAcceptedAt!=null&&row.discardCompletedAt!=null)
                result[row.ref]=ManagedInputDiscardReceipt(row.ref,checkNotNull(row.sha256),checkNotNull(row.sizeBytes),row.discardAcceptedAt,row.discardCompletedAt,row.jobId)
            return result.toMap()
        }
        private val settledItems = setOf(ItemState.COMPLETED, ItemState.SKIPPED, ItemState.CANCELLED, ItemState.FAILED)
        private val terminalJobs = setOf(JobState.COMPLETED, JobState.PARTIALLY_COMPLETED, JobState.FAILED, JobState.CANCELLED)
    }
    private fun commit(permitClosingCapture: Boolean = false) {
        if (!permitClosingCapture || unusable) requireUsable()
        val canonical = records.mapValues { canonicalOperationRequest(it.value.request) }
        val addresses = addressKeys()
        try { journal.save(JournalCodec.encodeImage(JobJournalImage(records.values.toList(), managedInputs.values.toList(), disposedInputs.toList(),effectRecords.values.toList(),effectFactory!=null,managedTrees.values.toList(),incompleteTrees.values.toList()),if(incompleteTrees.isNotEmpty())15 else if(effectRecords.values.any{it.request is JobLocalIoRequest||it.returnedAddress!=null&&it.returnedAddress !is Location.Remote})14 else if(managedTrees.isNotEmpty()||records.values.any{it.plan?.nodes?.any{node->node.targetMetadata!=null}==true})13 else if(records.values.any{(it.request as? OperationRequest.Copy)?.destinationRawName!=null})12 else if(effectFactory!=null||effectRecords.isNotEmpty())11 else 10)) }
        catch (e: Throwable) { if (workerFailure == null) workerFailure = e; unusable = true; observedStreams.abortAll(); throw JournalFault(e) }
        committedRequests = canonical; confirmedAddresses = addresses
        confirmedDispositions = dispositionReceipts(managedInputs.values.toList(),disposedInputs)
        confirmedEffects=effectRecords.values.toList()
        snapshots.value = records.mapValues { it.value.snapshot() }
    }
    private class JournalFault(cause: Throwable) : IOException("Job persistence failed", cause)
    private fun requireUsable() {
        if (unusable || closing.get()) throw JournalFault(IOException("Job owner is closed or persistence failed; reopen journal"))
    }
    private class Rejected(val failure: Failure) : Exception()
    private class Stop : Exception()
    private class EffectReferencesHeld:IOException("Original effect references need typed settlement before journal close")
    private class TreeReferencesHeld:IOException("Original tree references require explicit reviewed disposition before journal close")
    private class InputReferencesHeld:IOException("Original managed input references require explicit settlement or reviewed disposition before journal close")
    @Volatile private var closeDeferral:JobOwnerCloseDeferred?=null
    /** Actual private negative result, not a caller-produced failure code or a
     * resource-close acknowledgement. Cleared before every new close attempt. */
    fun recognizesCloseDeferral(actual:JobOwnerCloseDeferred):Boolean=
        closeDeferral===actual&&workQuiesced&&!unusable&&!journalCloseConfirmed&&shutdownFailure==null
    private fun reject(code: FailureCode, message: String, location: Location? = null): Nothing = throw Rejected(Failure(code, message, location))
    private fun <T> Outcome<T>.value(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> throw Rejected(failure) }
    private fun backend(location: Location) = registry.resolve(location).value()
    private fun strong(actual: ObjectEvidence, expected: ObjectEvidence, location: Location) {
        if (actual.objectToken == null || actual.revisionToken == null || expected.objectToken == null || expected.revisionToken == null)
            reject(FailureCode.UNSUPPORTED, "Stable identity and observed revision are required", location)
        if (actual.objectToken != expected.objectToken || actual.revisionToken != expected.revisionToken)
            reject(FailureCode.CHANGED, "Object identity or revision changed", location)
    }
    private suspend fun inspect(source: SourceObject): DirectoryEntry = backend(source.location).inspect(source.location).value().also {
        strong(it.evidence, source.expected, source.location)
    }
    private suspend fun <T> port(action: suspend () -> T): Outcome<T> = try {
        if (unusable || closing.get() || !admissionEnabled || !worker.isActive) reject(FailureCode.IO, "Job engine is closed or persistence failed; reopen journal")
        Outcome.Success(action())
    } catch (e: ManagedInputFailure) { Outcome.Failed(e.failure) }
      catch (e: Rejected) { Outcome.Failed(e.failure) }
      catch (e: ObservedPathFailure) { Outcome.Failed(e.failure) }
      catch (e: IOException) { Outcome.Failed(Failure(FailureCode.IO, "Job journal unavailable")) }
      catch (_: IllegalArgumentException) { Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Invalid job request or binding")) }
    /** Recovery-only operations on SAME live issuer after actual work join. No new
     * source/consumer/job admission; final journal close serializes with these calls. */
    private suspend fun <T> custodyPort(action:suspend()->T):Outcome<T> = try {
        // A concurrent custody call may already be awaiting this original producer
        // or reservation callback. Refuse every own-scope reentry BEFORE its mutex.
        managedController?.retirementRefusal()?.let{reject(FailureCode.CONFLICT,it.message)}
        incompleteTreeController?.retirementRefusal()?.let{reject(FailureCode.CONFLICT,it.message)}
        if((currentCoroutineContext()[CustodyExecution]?:CustodyExecution.onThread())?.owner===effectIssuer)
            reject(FailureCode.CONFLICT,"Cannot nest original custody operations from their own publication")
        custodyCalls.withLock {
            if(unusable||journalCloseConfirmed||shutdownFailure!=null||!admissionEnabled||
                (closing.get()&&!workQuiesced)||(!worker.isActive&&!workQuiesced))
                reject(FailureCode.IO,"Original live custody journal is unavailable")
            withContext(CustodyExecution(effectIssuer)){Outcome.Success(action())}
        }
    }catch(e:ManagedInputFailure){Outcome.Failed(e.failure)}
     catch(e:Rejected){Outcome.Failed(e.failure)}
     catch(e:IOException){Outcome.Failed(Failure(FailureCode.IO,"Original custody journal unavailable"))}
     catch(_:IllegalArgumentException){Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Invalid original custody request"))}

    /** Exact original source token check, never a phase/ref/hash/receipt membership lookup. */
    fun recognizesManagedInputRetirement(event:ManagedInputRetirement,admission:ManagedInputAdmission):Boolean=
        event.belongsTo(managedRetirementIssuer,admission)
    override suspend fun reserveManagedInputPreparation(expectedBytes:Long,retain:(ManagedInputPreparation)->Unit):Outcome<ManagedInputPreparation> = port {
        val actual=managedController?:reject(FailureCode.UNSUPPORTED,"Actual native managed catalog is not installed")
        actual.reserve(expectedBytes,retain)
    }
    override suspend fun prepareReservedManagedInput(original:ManagedInputPreparation,bytes:ByteArray):Outcome<PreparedManagedInput> = port {
        val actual=managedController?:reject(FailureCode.UNSUPPORTED,"Actual native managed catalog is not installed")
        actual.prepareReserved(original,bytes)
    }
    override suspend fun settleUnstartedManagedInput(original:ManagedInputPreparation,retain:(ManagedInputUnstartedSettlement)->Unit):Outcome<Unit> {
        val actual=managedController?:return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original native managed catalog unavailable"))
        actual.retirementRefusal()?.let{return Outcome.Failed(Failure(FailureCode.CONFLICT,it.message))}
        return custodyPort{actual.settleUnstarted(original,retain)}
    }
    override suspend fun verifyUnstartedManagedInputSettlement(original:ManagedInputPreparation,settlement:ManagedInputUnstartedSettlement):Outcome<Unit> = custodyPort {
        val actual=managedController?:reject(FailureCode.UNSUPPORTED,"Original native managed catalog unavailable")
        actual.verifyUnstarted(original,settlement)
    }
    override suspend fun prepareManagedInput(bytes: ByteArray, retain: (ManagedInputPreparation) -> Unit): Outcome<PreparedManagedInput> = port {
        val actual = managedController ?: reject(FailureCode.UNSUPPORTED, "Actual native managed catalog is not installed")
        actual.prepare(bytes, retain)
    }
    override suspend fun prepareManagedInputFrom(request:StrictReadRequest,admission:PrivateReadAdmission,
        retain:(ManagedInputPreparation)->Unit):Outcome<PreparedManagedInput> = port {
        mutex.withLock{requireUsable()}
        val actual=managedController?:reject(FailureCode.UNSUPPORTED,"Original native managed catalog unavailable")
        actual.prepareFrom(request,admission,registry,retain)
    }
    override suspend fun recoverPreparedManagedInput(original:ManagedInputPreparation,
        retain:(PreparedManagedInput)->Unit):Outcome<Unit> {
        val actual=managedController?:return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original native managed catalog unavailable"))
        // Refuse own task BEFORE the custody mutex or NC: an external recovery may
        // already hold that mutex while waiting for this very producer to complete.
        actual.retirementRefusal()?.let{return Outcome.Failed(Failure(FailureCode.CONFLICT,it.message))}
        return custodyPort { actual.recoverPrepared(original,retain) }
    }
    override suspend fun managedInputs(): Outcome<List<ManagedInputStatus>> = mutex.withLock {
        val live = managedController?.inspection().orEmpty().associateBy { it.ref }
        val facts = managedInputs.values.map { original -> live[original.ref] ?: ManagedInputStatus(original.ref,
            when (original.phase) {
                ManagedInputPhase.PRODUCING -> ManagedPreparationPhase.PRODUCING
                ManagedInputPhase.SEALED -> ManagedPreparationPhase.SEALED
                ManagedInputPhase.CLAIMED, ManagedInputPhase.SETTLED -> ManagedPreparationPhase.CLAIMED
                ManagedInputPhase.FROZEN, ManagedInputPhase.DISPOSING, ManagedInputPhase.DISPOSED -> ManagedPreparationPhase.FROZEN
                ManagedInputPhase.UNKNOWN -> ManagedPreparationPhase.UNKNOWN
            }, original.sha256, original.sizeBytes)
        } + live.values.filter { !managedInputs.containsKey(it.ref) }
        Outcome.Success(java.util.Collections.unmodifiableList(facts))
    }
    override suspend fun inspectManagedInputDiscard(ref:ManagedInputRef):Outcome<ManagedInputDiscardReceipt> = mutex.withLock {
        // Same successful save/load acknowledgement boundary, not mutable pending rows.
        confirmedDispositions[ref]?.let { Outcome.Success(it) }
            ?: Outcome.Failed(Failure(FailureCode.NOT_FOUND,"No acknowledged actual disposition receipt"))
    }
    override suspend fun reviewManagedInputDiscard(admission: ManagedInputAdmission): Outcome<ManagedInputDiscardReview> = custodyPort {
        mutex.withLock { (managedController ?: reject(FailureCode.UNSUPPORTED,"Original managed catalog unavailable")).reviewDiscard(admission) }
    }
    override suspend fun closeManagedInputDiscardReview(review:ManagedInputDiscardReview):Outcome<Boolean> = custodyPort {
        mutex.withLock { (managedController ?: reject(FailureCode.UNSUPPORTED,"Original managed catalog unavailable")).closeDiscardReview(review) }
    }
    override suspend fun discardManagedInput(review: ManagedInputDiscardReview, choice: ManagedInputDiscardChoice): Outcome<ManagedInputDiscardReceipt> = custodyPort {
        (managedController ?: reject(FailureCode.UNSUPPORTED,"Original managed catalog unavailable")).discard(review,choice)
    }
    override suspend fun inspectManagedInput(admission: ManagedInputAdmission): Outcome<ManagedInputSeal> = custodyPort {
        (managedController ?: reject(FailureCode.UNSUPPORTED, "Original managed catalog unavailable")).inspectPrepared(admission)
    }
    override suspend fun inspectManagedInputClaim(admission:ManagedInputAdmission):Outcome<ManagedInputClaimFacts> = custodyPort {
        mutex.withLock{(managedController?:reject(FailureCode.UNSUPPORTED,"Original managed catalog unavailable"))
            .inspectClaim(admission){id->committedRequests[id]}}
    }
    suspend fun prepareManagedTree(producer:PrivateArchiveTreeProducer,manifest:PrivateArchiveTreeManifest,
        metadata:List<ManagedTreeTargetMetadata>,retain:(PreparedManagedTree)->Unit):Outcome<PreparedManagedTree> = port {
        mutex.withLock{requireUsable();check(admissionEnabled)}
        (managedTreeController?:reject(FailureCode.UNSUPPORTED,"Original native tree catalog is not configured"))
            .prepare(producer,manifest,metadata,RecursiveJobLimits(maxItems=10_001,maxDepth=256,maxBytes=Long.MAX_VALUE),retain)
    }
    suspend fun inspectManagedTree(actual:PreparedManagedTree):Outcome<ManagedTreeStatus> = custodyPort {
        (managedTreeController?:reject(FailureCode.UNSUPPORTED,"Original native tree catalog is not configured")).inspect(actual)
    }
    /** Exact current Native proof -> original journal metadata only. No source,
     * claim, unlink, namespace retirement or cache acknowledgement is issued. */
    suspend fun prepareIncompleteTree(work:NativeTreeSourceWork,permit:NativeIncompleteTreePermit,
        retain:(PreparedIncompleteTree)->Unit):Outcome<PreparedIncompleteTree> = custodyPort {
        (incompleteTreeController?:reject(FailureCode.UNSUPPORTED,"Original tree catalog unavailable")).prepare(work,permit,retain)
    }
    suspend fun inspectIncompleteTree(actual:PreparedIncompleteTree):Outcome<ManagedIncompleteTreeStatus> = custodyPort {
        (incompleteTreeController?:reject(FailureCode.UNSUPPORTED,"Original tree catalog unavailable")).inspect(actual)
    }
    /** Durable intent ONLY. Native effect/retirement method is deliberately absent. */
    suspend fun beginIncompleteTreeDisposition(actual:PreparedIncompleteTree,choice:ManagedIncompleteTreeDiscardChoice,
        retain:(ManagedIncompleteTreeDispositionIntent)->Unit):Outcome<ManagedIncompleteTreeDispositionIntent> = custodyPort {
        (incompleteTreeController?:reject(FailureCode.UNSUPPORTED,"Original tree catalog unavailable")).begin(actual,choice,retain)
    }
    suspend fun retainedIncompleteTreeIntent(actual:PreparedIncompleteTree):Outcome<ManagedIncompleteTreeDispositionIntent?> = custodyPort {
        (incompleteTreeController?:reject(FailureCode.UNSUPPORTED,"Original tree catalog unavailable")).intent(actual)
    }
    suspend fun verifyIncompleteTreeIntent(actual:PreparedIncompleteTree,intent:ManagedIncompleteTreeDispositionIntent):Outcome<Unit> = custodyPort {
        (incompleteTreeController?:reject(FailureCode.UNSUPPORTED,"Original tree catalog unavailable")).verifyIntent(actual,intent)
    }
    suspend fun disposeIncompleteTree(actual:PreparedIncompleteTree,intent:ManagedIncompleteTreeDispositionIntent):Outcome<ManagedIncompleteTreeDiscardReceipt> = custodyPort {
        (incompleteTreeController?:reject(FailureCode.UNSUPPORTED,"Original tree catalog unavailable")).discard(actual,intent)
    }
    fun recognizesIncompleteTreeRetirement(event:ManagedIncompleteTreeRetirement,actual:PreparedIncompleteTree)=event.belongsTo(managedRetirementIssuer,actual)
    fun recognizesManagedTreeRetirement(event:ManagedTreeRetirement,actual:PreparedManagedTree)=event.belongsTo(managedRetirementIssuer,actual)
    suspend fun reviewManagedTreeDiscard(actual:PreparedManagedTree):Outcome<ManagedTreeDiscardReview> = custodyPort {
        mutex.withLock{(managedTreeController?:reject(FailureCode.UNSUPPORTED,"Original tree catalog unavailable")).reviewDiscard(actual)}
    }
    suspend fun closeManagedTreeDiscardReview(actual:ManagedTreeDiscardReview):Outcome<Unit> = custodyPort {
        if(managedTreeController?.closeReview(actual)!=true)reject(FailureCode.CHANGED,"Original tree review is foreign or used")
    }
    suspend fun discardManagedTree(review:ManagedTreeDiscardReview,choice:ManagedTreeDiscardChoice):Outcome<ManagedTreeDiscardReceipt> = custodyPort {
        (managedTreeController?:reject(FailureCode.UNSUPPORTED,"Original tree catalog unavailable")).discard(review,choice)
    }
    suspend fun submitManagedTree(request:OperationRequest.Copy,admission:PreparedManagedTree,
        selectedPolicy:JobPolicy=policy):Outcome<JobId> = submitActual(request,null,selectedPolicy,admission)
    /** The native root is an artificial wrapper, separate from the chosen member cap.
     * Ordinary recursive jobs retain their existing total-node limit unchanged. */
    private fun treeLimits(selected:RecursiveJobLimits)=selected.copy(maxItems=minOf(10_001,selected.maxItems+1))
    override suspend fun submit(request: OperationRequest): Outcome<JobId> = submitActual(request, null, policy)
    override suspend fun submitManagedInput(request: OperationRequest, admission: ManagedInputAdmission): Outcome<JobId> = submitActual(request, admission, policy)
    /** Actual App generation lease supplies its already chosen policy; existing jobs keep
     * their persisted guarantee/plan. No mutable engine-wide default or fallback. */
    suspend fun submitWithPolicy(request: OperationRequest, selectedPolicy: JobPolicy): Outcome<JobId> = submitActual(request, null, selectedPolicy)
    suspend fun submitManagedInputWithPolicy(request: OperationRequest, admission: ManagedInputAdmission, selectedPolicy: JobPolicy): Outcome<JobId> = submitActual(request, admission, selectedPolicy)
    private suspend fun submitActual(request: OperationRequest, admission: ManagedInputAdmission?, selectedPolicy: JobPolicy,
        treeAdmission:PreparedManagedTree?=null): Outcome<JobId> {
        val capturedPolicy = JobPolicy(selectedPolicy.mutationGuarantee, selectedPolicy.recursiveLimits.copy())
        val capture = currentCoroutineContext()[JobAdmissionCapture]
        var frozen: OperationRequest? = null
        var recordAttempted = false
        var claimed = false
        var managedSelection: ManagedInputAdmission? = null
        var treeSelection:PreparedManagedTree?=null
        val result = try { port {
            if (capture != null) { claimed = capture.claim(); if (!claimed) reject(FailureCode.INVALID_INPUT, "Admission capture already used") }
            val owned = canonicalOperationRequest(freezeRequest(canonicalOperationRequest(request), capturedPolicy))
            frozen = owned
            var managed: ObservedObject? = null
            var treePlan:RecursivePlan?=null
            if(treeAdmission!=null) {
                require(admission==null)
                treePlan=(managedTreeController?:reject(FailureCode.UNSUPPORTED,"Original tree catalog unavailable")).select(treeAdmission,treeLimits(capturedPolicy.recursiveLimits))
                treeSelection=treeAdmission
                if(owned !is OperationRequest.Copy||owned.sources!=listOf(treePlan.nodes.first().source)||owned.observedPath!=null||
                    owned.destinationRawName!=null||owned.options.copyVerification!=CopyVerification.SHA256_READ_BACK)
                    reject(FailureCode.CHANGED,"Tree admission requires its exact original root, strong directory binding and SHA-256 Copy request")
                if(treePlan.nodes.any{node->checkNotNull(node.targetMetadata).let{it.preservePosixMode!=owned.options.preservePosixMode||it.preserveModificationTime!=owned.options.preserveModificationTime}})
                    reject(FailureCode.CHANGED,"Copy request differs from original frozen tree metadata choices")
                if(!backend(treePlan.nodes.first().source.location).supportsPrivateOwnedStrictRead())
                    reject(FailureCode.UNSUPPORTED,"Original native tree private reader unavailable; no queue effects")
                if(treePlan.nodes.any{node->node.targetMetadata?.let{it.policy==ManagedTreeMetadataPolicy.REQUIRE_EXACT&&(it.preservePosixMode||it.preserveModificationTime)}==true})
                    reject(FailureCode.UNSUPPORTED,"Destination has no exact metadata preflight/held-finalization contract; no destination effects")
            }else if (admission != null) {
                val controller = managedController ?: reject(FailureCode.UNSUPPORTED, "Original native managed catalog unavailable")
                val selected = controller.selected(admission).second
                managedSelection = admission
                when(owned){
                    is OperationRequest.ReplaceContent -> if(owned.stagedContent!=selected.source.location)reject(FailureCode.CHANGED,"Managed input differs from exact requested staged content")
                    is OperationRequest.Copy -> if(owned.sources!=listOf(selected.source)||owned.destinationRawName==null||owned.options.copyVerification!=CopyVerification.SHA256_READ_BACK)
                        reject(FailureCode.CHANGED,"Managed Copy requires its exact single source, explicit output name and SHA-256 readback")
                    else -> reject(FailureCode.UNSUPPORTED,"Managed admission requires exact ReplaceContent or single regular Copy")
                }
                if (!backend(selected.source.location).supportsPrivateOwnedStrictRead()) reject(FailureCode.UNSUPPORTED, "Genuine private owned reader unavailable; no queue effects")
                managed = ObservedObject(selected.source.location, selected.source.expected)
            } else {
                val protected = managedInputs.values.mapNotNull { it.source?.location }.toSet()+managedTrees.values.map{it.root.location}
                val submitted = when (owned) {
                    is OperationRequest.ReplaceContent -> listOf(owned.stagedContent, owned.source.location)
                    is OperationRequest.Copy -> owned.sources.map { it.location }
                    is OperationRequest.Move -> owned.sources.map { it.location }
                    is OperationRequest.Checksum -> owned.sources.map { it.location }
                    is OperationRequest.Delete -> owned.consent.sources.map { it.location }
                    is OperationRequest.Rename -> listOf(owned.source.location)
                    is OperationRequest.SetMode -> listOf(owned.source.location)
                    is OperationRequest.SetOwner -> listOf(owned.source.location)
                    else -> emptyList()
                }
                if (submitted.any { it in protected || managedTreeController?.protects(it)==true }) reject(FailureCode.DENIED, "Copied private input request requires its original catalog admission")
            }
            submitFrozen(owned, managed, admission, capturedPolicy,treeAdmission,treePlan) { id ->
                recordAttempted = true
                if (capture != null) {
                    val token = synchronized(admissionRefusals) {
                        if (admissionRefusals.size + admissionAttempts.size >= 64) reject(FailureCode.UNSUPPORTED, "Admission capture capacity reached")
                        JobAdmissionAttempt().also { admissionAttempts[it] = CapturedAdmission(owned, id) }
                    }
                    runCatching { capture.attempted(token) }
                }
            }
        } } finally { managedSelection?.let { managedController?.releaseUncommittedSelection(it) };treeSelection?.let{managedTreeController?.releaseSelection(it)} }
        if (capture != null && claimed && result is Outcome.Failed && !recordAttempted) frozen?.let { owned ->
            val token = synchronized(admissionRefusals) {
                if (admissionRefusals.size + admissionAttempts.size >= 64) null else JobAdmissionRefusal().also {
                    admissionRefusals[it] = JobAdmissionRefusalFacts(owned, result.failure.code)
                }
            }
            if (token != null) runCatching { capture.rejected(token) } // never replace the actual refusal
        }
        return result
    }
    private suspend fun submitObserved(request: OperationRequest, managed: ObservedObject?, admission: ManagedInputAdmission?, capturedPolicy: JobPolicy, recordAttempt: (JobId) -> Unit): JobId {
        val items = observedExecutor.prepare(request, managed)
        val id = JobId(UUID.randomUUID().toString())
        mutex.withLock {
            requireUsable(); if (records.size >= 1000) reject(FailureCode.INVALID_INPUT, "Job history limit reached")
            recordAttempt(id)
            val work=WorkJob(id,request,capturedPolicy.mutationGuarantee,JobState.QUEUED,items)
            if (admission != null) { checkNotNull(managedController).recordClaim(admission,work); managedAdmitting += id }
            records[id]=work
            commit()
        }
        if (admission != null) withContext(NonCancellable) { admitManagedCommitted(admission,id);wake.trySend(Unit) }
        else wake.trySend(Unit)
        return id
    }
    private suspend fun admitManagedCommitted(admission: ManagedInputAdmission, id: JobId) {
        try { checkNotNull(managedController).admitCommitted(admission, id) }
        catch (primary: Throwable) {
            withContext(NonCancellable) { change {
                val job = records.getValue(id)
                job.state = JobState.NEEDS_ATTENTION
                job.items.forEach { it.snapshot = it.snapshot.copy(state = ItemState.NEEDS_ATTENTION,
                    failures = it.snapshot.failures + Failure(FailureCode.AMBIGUOUS_OUTCOME, "Committed managed consumer admission held; never replayed")) }
            } }
            if (primary is CancellationException) throw primary
        } finally {
            withContext(NonCancellable) { mutex.withLock { managedAdmitting.remove(id) } }
        }
    }
    private suspend fun submitFrozen(request: OperationRequest, managed: ObservedObject?, admission: ManagedInputAdmission?, capturedPolicy: JobPolicy,
        treeAdmission:PreparedManagedTree?=null,treePlan:RecursivePlan?=null,recordAttempt: (JobId) -> Unit): JobId {
        if (request.observedPathConsent() != null) return submitObserved(request, managed, admission, capturedPolicy, recordAttempt)
        var editorInput: ObservedObject? = null
        val sources = when (request) {
            is OperationRequest.Copy -> request.sources
            is OperationRequest.Move -> request.sources
            is OperationRequest.Checksum -> request.sources.also { if (it.isEmpty()) reject(FailureCode.INVALID_INPUT, "Checksum sources required") }
            is OperationRequest.Delete -> request.consent.sources.also {
                if (it.isEmpty()) reject(FailureCode.INVALID_INPUT, "Deletion consent must identify at least one object")
                if (request.consent.confirmedAt.isAfter(Instant.now())) reject(FailureCode.INVALID_INPUT, "Deletion consent is dated in the future")
            }
            is OperationRequest.Rename -> listOf(request.source)
            is OperationRequest.SetMode -> listOf(request.source)
            is OperationRequest.SetOwner -> listOf(request.source).also {
                if (request.owner == null && request.group == null) reject(FailureCode.INVALID_INPUT, "Owner or group is required")
                principalId(request.owner); principalId(request.group)
            }
            is OperationRequest.CreateLink -> when (val target = request.target) {
                is LinkTarget.Hard -> listOf(target.source)
                is LinkTarget.Symbolic -> emptyList()
            }
            is OperationRequest.Create -> emptyList()
            is OperationRequest.ReplaceContent -> {
                if (request.requireAtomic) reject(FailureCode.UNSUPPORTED, "Guaranteed atomic editor replacement is not implemented; original retained", request.source.location)
                if (request.stagedContent == request.source.location) reject(FailureCode.INVALID_INPUT, "Editor input must be separate from the original", request.source.location)
                // Input is read-only, never claimed as engine-owned or deleted. Capture BEFORE queue acceptance.
                if (managed != null) {
                    require(managed.location == request.stagedContent)
                    editorInput = managed // Genuine native sealed producer, not a metadata/path fallback.
                } else {
                    val input = backend(request.stagedContent).inspect(request.stagedContent).value()
                    strong(input.evidence, input.evidence, input.location)
                    if (input.metadata.type.valueOrNull() != EntryType.REGULAR_FILE)
                        reject(FailureCode.UNSUPPORTED, "Editor input must be a strongly identified regular file", input.location)
                    editorInput = ObservedObject(input.location, input.evidence)
                }
                listOf(request.source)
            }
        }.toList()
        if (sources.size > 10_000) reject(FailureCode.INVALID_INPUT, "Too many items for bounded journal")
        if (sources.map { it.location }.distinct().size != sources.size) reject(FailureCode.INVALID_INPUT, "Duplicate source locations")
        val plan = treePlan ?: try { when (request) {
            is OperationRequest.Copy, is OperationRequest.Move -> if(managed!=null){
                val entry=checkNotNull(managedController).inspectSelected(checkNotNull(admission))
                if(sources!=listOf(SourceObject(entry.location,entry.evidence))||entry.metadata.type!=Metadata.Reported(EntryType.REGULAR_FILE))
                    reject(FailureCode.CHANGED,"Managed plan differs from actual sealed regular source")
                RecursivePlan(listOf(PlannedNode(0,null,0,sources.single(),entry.rawName,EntryType.REGULAR_FILE,
                    entry.metadata.mode,entry.metadata.modified,null,entry.metadata.owner,entry.metadata.group)),capturedPolicy.recursiveLimits,
                    checkNotNull(entry.metadata.sizeBytes.valueOrNull()),0)
            }else RecursivePlanner(registry, capturedPolicy.recursiveLimits).build(sources)
            is OperationRequest.Delete -> request.consent.recursiveScope?.let { scope ->
                if (scope.size > capturedPolicy.recursiveLimits.maxItems || scope.map { it.location }.distinct().size != scope.size)
                    reject(FailureCode.INVALID_INPUT, "Recursive consent has duplicate or excessive members")
                val prepared = RecursivePlanner(registry, capturedPolicy.recursiveLimits).build(sources)
                if (prepared.nodes.map { it.source }.toSet() != scope.toSet())
                    reject(FailureCode.CHANGED, "Recursive consent does not match exact complete tree membership")
                prepared
            }
            else -> null
        } } catch (e: PlanFailure) { throw Rejected(e.failure) }
        (request as? OperationRequest.Copy)?.destinationRawName?.let {
            if(plan?.nodes?.singleOrNull()?.type != EntryType.REGULAR_FILE)
                reject(FailureCode.UNSUPPORTED,"Explicit Copy output name requires one regular source; no effects")
        }
        val parent = when (request) {
            is OperationRequest.Copy -> request.destinationDirectory
            is OperationRequest.Move -> request.destinationDirectory
            is OperationRequest.Create -> request.parent
            is OperationRequest.CreateLink -> request.parent
            is OperationRequest.Rename -> operationParent(request.source.location)
            is OperationRequest.ReplaceContent -> operationParent(request.source.location)
            else -> null
        }
        val explicit = when (request) {
            is OperationRequest.Copy -> request.expectedDestinationDirectory
            is OperationRequest.Move -> request.expectedDestinationDirectory
            is OperationRequest.Create -> request.expectedParent
            is OperationRequest.CreateLink -> request.expectedParent
            is OperationRequest.Rename -> request.expectedParent
            else -> null
        }
        val binding = parent?.let { captureBinding(it, explicit) }
        if (binding != null && plan != null && plan.nodes.any { node -> node.type == EntryType.DIRECTORY &&
                (node.source.location == binding.anchor.location || node.source.expected.objectToken == binding.anchor.objectToken) })
            reject(FailureCode.INVALID_INPUT, "Destination cannot be inside a transferred source tree")
        val ownedRequest = when (request) {
            is OperationRequest.Copy -> request.copy(sources = sources, expectedDestinationDirectory = binding)
            is OperationRequest.Move -> request.copy(sources = sources, expectedDestinationDirectory = binding)
            is OperationRequest.Create -> request.copy(expectedParent = binding)
            is OperationRequest.CreateLink -> request.copy(expectedParent = binding)
            is OperationRequest.Rename -> request.copy(expectedParent = binding)
            is OperationRequest.Checksum -> request.copy(sources = sources)
            is OperationRequest.Delete -> request.copy(consent = request.consent.copy(sources = sources, recursiveScope = request.consent.recursiveScope?.toList()))
            else -> request
        }
        val id = JobId(UUID.randomUUID().toString())
        val items = (plan?.nodes?.map { it.source } ?: if (sources.isEmpty()) listOf<SourceObject?>(null) else sources).map {
            WorkItem(ItemSnapshot(ItemId(UUID.randomUUID().toString()), it?.location, null, ItemState.PENDING, 0,
                editorInput?.evidence?.sizeBytes?.valueOrNull() ?: it?.expected?.sizeBytes?.valueOrNull(), null, emptyList(), emptyList()), editorInput = editorInput)
        }.toMutableList()
        mutex.withLock {
            if (records.size >= 1000) reject(FailureCode.INVALID_INPUT, "Job history limit reached")
            recordAttempt(id)
            val work=WorkJob(id,canonicalOperationRequest(ownedRequest),capturedPolicy.mutationGuarantee,JobState.QUEUED,items,binding=binding,plan=plan)
            if (admission != null) { checkNotNull(managedController).recordClaim(admission,work); managedAdmitting += id }
            if(treeAdmission!=null){checkNotNull(managedTreeController).recordClaim(treeAdmission,id);managedAdmitting+=id}
            records[id]=work
            commit()
        }
        if(treeAdmission!=null)withContext(NonCancellable){
            try{checkNotNull(managedTreeController).admitCommitted(treeAdmission,id)}catch(primary:Throwable){
                captureObserved{val job=records.getValue(id);job.state=JobState.NEEDS_ATTENTION
                    job.items.forEach{it.snapshot=it.snapshot.copy(state=ItemState.NEEDS_ATTENTION,failures=it.snapshot.failures+
                        Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original committed tree consumer held; no replay"))}}
                throw primary
            }finally{mutex.withLock{managedAdmitting.remove(id)}}
            wake.trySend(Unit)
        }else if (admission != null) withContext(NonCancellable) { admitManagedCommitted(admission,id);wake.trySend(Unit) }
        else wake.trySend(Unit)
        return id
    }
    override suspend fun jobs(): Outcome<List<JobSnapshot>> = port { mutex.withLock { records.values.map { it.snapshot() } } }
    override suspend fun observe(id: JobId, emit: suspend (JobSnapshot) -> Unit): Outcome<Unit> = port {
        if (snapshots.value[id] == null) reject(FailureCode.NOT_FOUND, "Unknown job")
        snapshots.map { it.getValue(id) }.distinctUntilChanged().first { emit(it); it.state in terminalJobs }
        Unit
    }
    override suspend fun control(id: JobId, control: JobControl): Outcome<Unit> = port {
        mutex.withLock {
            val job = records[id] ?: reject(FailureCode.NOT_FOUND, "Unknown job")
            if (job.state in terminalJobs) reject(FailureCode.INVALID_INPUT, "Job is terminal")
            if (managedInputs.values.any { it.jobId == id && it.futureReadsFrozen } && control != JobControl.Cancel)
                reject(FailureCode.UNSUPPORTED, "Original managed consumer is frozen; no future input reads admitted")
            if(managedTrees.values.any{it.job==id&&it.futureReadsFrozen}&&control!=JobControl.Cancel)
                reject(FailureCode.UNSUPPORTED,"Original tree consumer is frozen; no future source reads admitted")
            when (control) {
                JobControl.Pause -> {
                    if (job.state !in setOf(JobState.QUEUED, JobState.RUNNING)) reject(FailureCode.INVALID_INPUT, "Job cannot pause")
                    if (job.request.observedPathConsent() != null && job.items.any { it.snapshot.state !in settledItems && (it.intent != null || it.observedOutput != null) })
                        reject(FailureCode.UNSUPPORTED, "Observed output/mutation has started; pause cannot safely reopen its writer. Cancel retains attention instead")
                    job.state = JobState.PAUSED
                    job.items.filter { it.snapshot.state == ItemState.RUNNING }.forEach { it.snapshot = it.snapshot.copy(state = ItemState.PAUSED) }
                }
                JobControl.Resume -> {
                    if (job.state != JobState.PAUSED || job.items.any { it.intent != null || it.snapshot.state == ItemState.NEEDS_ATTENTION }) reject(FailureCode.INVALID_INPUT, "Only safe paused work can resume; uncertainty needs reconciliation")
                    job.state = JobState.QUEUED
                }
                JobControl.Cancel -> {
                    job.state = JobState.CANCELLING
                    // Worker acknowledges at a safe checkpoint; completed items remain completed.
                }
                is JobControl.Resolve -> {
                    val conflict = job.conflicts.singleOrNull { it.id == control.conflict } ?: reject(FailureCode.CHANGED, "Conflict is stale")
                    val item = job.items.single { it.snapshot.source == conflict.source.location && it.snapshot.state == ItemState.NEEDS_ATTENTION }
                    when (val resolution = control.resolution) {
                        ConflictResolution.Replace -> { item.replacement = conflict.destination; item.snapshot = item.snapshot.copy(state = ItemState.PENDING) }
                        ConflictResolution.Skip -> item.snapshot = item.snapshot.copy(state = ItemState.SKIPPED)
                        is ConflictResolution.KeepBoth -> {
                            if (resolution.newRawName.isEmpty() || resolution.newRawName in setOf(".", "..") || '\u0000' in resolution.newRawName)
                                reject(FailureCode.INVALID_INPUT, "Invalid new name")
                            item.name = resolution.newRawName; item.replacement = null; item.observedReplacement = null; item.snapshot = item.snapshot.copy(state = ItemState.PENDING)
                        }
                    }
                    job.conflicts.remove(conflict)
                    job.state = if (job.items.any { it.intent != null }) JobState.NEEDS_ATTENTION else JobState.QUEUED
                }
            }
            commit()
        }
        if (control == JobControl.Cancel) observedStreams.abortJob(id)
        wake.trySend(Unit)
        if (control == JobControl.Pause || control == JobControl.Cancel) {
            active.first { it != id }
            requireUsable() // never acknowledge a resource/persistence failure as settled control
        }
        Unit
    }
    /** Bounded current-process inspection bypasses ONLY the read admission gate. Never saves,
     * changes job state or authorizes effects. No survival after failed storage/process loss. */
    suspend fun emergencyObservedCustody(limit: Int = 128): Outcome<ObservedPathCustodySnapshot> {
        if (limit !in 1..1000) return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Emergency custody limit must be 1..1000"))
        return mutex.withLock {
            val found = ArrayList<ObservedPathCustody>()
            for (job in records.values) for (item in job.items) {
                val output = item.observedOutput ?: continue
                val operation = when (job.request) {
                    is OperationRequest.Copy -> ObservedPathCustodyOperation.COPY
                    is OperationRequest.Create -> ObservedPathCustodyOperation.CREATE
                    is OperationRequest.Rename -> ObservedPathCustodyOperation.RENAME
                    is OperationRequest.ReplaceContent -> ObservedPathCustodyOperation.REPLACE_CONTENT
                    else -> continue
                }
                if (found.size == limit) return@withLock Outcome.Success(ObservedPathCustodySnapshot(found.toList(), true))
                found += ObservedPathCustody(job.id, item.snapshot.id, operation, output.backendId, output.operationId, output.location, output.observed, interpretation = output.interpretation)
            }
            Outcome.Success(ObservedPathCustodySnapshot(found.toList(), false))
        }
    }
    /** Current owner status plus unconfirmed addresses, filtered BEFORE bounding historical rows.
     * A confirmed address says only that metadata reached a successful journal save. */
    suspend fun inspectOwnerCustody(limit: Int = 128): Outcome<JobOwnerCustodySnapshot> {
        if (limit !in 1..1000) return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Custody limit must be 1..1000"))
        return mutex.withLock {
            val found = ArrayList<ObservedPathCustody>(); var truncated = false
            scan@ for (job in records.values) for (item in job.items) {
                val output = item.observedOutput ?: continue
                if (AddressKey(job.id, item.snapshot.id, output.backendId, output.operationId, output.location, output.interpretation) in confirmedAddresses) continue
                if (found.size == limit) { truncated = true; break@scan }
                val operation = when (job.request) {
                    is OperationRequest.Copy -> ObservedPathCustodyOperation.COPY
                    is OperationRequest.Create -> ObservedPathCustodyOperation.CREATE
                    is OperationRequest.Rename -> ObservedPathCustodyOperation.RENAME
                    is OperationRequest.ReplaceContent -> ObservedPathCustodyOperation.REPLACE_CONTENT
                    else -> continue
                }
                found += ObservedPathCustody(job.id, item.snapshot.id, operation, output.backendId, output.operationId, output.location, output.observed, interpretation = output.interpretation)
            }
            Outcome.Success(JobOwnerCustodySnapshot(admissionEnabled && !unusable && !closing.get() && worker.isActive, worker.isCompleted && observedStreams.quiescent,
                journalCloseConfirmed, ObservedPathCustodySnapshot(java.util.Collections.unmodifiableList(found), truncated),failureDiagnostics()))
        }
    }
    private fun failureDiagnostics():List<JobFailureDiagnostic> {
        val first=workerFailure?:return emptyList()
        val pending=java.util.ArrayDeque<Throwable>();pending.add(first)
        val seen=java.util.IdentityHashMap<Throwable,Unit>();val facts=ArrayList<JobFailureDiagnostic>()
        while(pending.isNotEmpty()&&facts.size<8){
            val actual=pending.removeFirst();if(seen.put(actual,Unit)!=null)continue
            val frames=actual.stackTrace.asSequence().filter{it.className.startsWith("dev.muntedcrocodile.filexplorer.")}.take(8)
                .map{"${it.className.take(256)}.${it.methodName.take(128)}:${it.lineNumber}"}.toList()
            facts+=JobFailureDiagnostic(actual.javaClass.name.take(256),java.util.Collections.unmodifiableList(frames))
            actual.cause?.let{if(!seen.containsKey(it))pending.addLast(it)}
            actual.suppressed.take(4).forEach{if(!seen.containsKey(it))pending.addLast(it)}
        }
        return java.util.Collections.unmodifiableList(facts)
    }
    /** Actual confirmed admission IDs only. Works after poison/quiescence without permitting IO.
     * Query/exclusion ownership is bounded and frozen BEFORE the first possible suspension. */
    suspend fun inspectCommittedAdmissions(request: OperationRequest, excludedIds: Set<JobId> = emptySet(), limit: Int = 2): Outcome<CommittedAdmissionMatches> {
        val frozen: OperationRequest; val excluded = HashSet<JobId>()
        try {
            require(limit in 1..1000)
            frozen = canonicalOperationRequest(request)
            val iterator = excludedIds.iterator()
            while (iterator.hasNext()) { require(excluded.size < 1000); require(excluded.add(iterator.next())) }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Invalid/bounded admission inspection"))
        }
        return mutex.withLock {
            val matches = ArrayList<JobId>()
            for ((id, stored) in committedRequests) if (id !in excluded && stored == frozen) {
                if (matches.size == limit) return@withLock Outcome.Success(CommittedAdmissionMatches(java.util.Collections.unmodifiableList(matches), true))
                matches += id
            }
            Outcome.Success(CommittedAdmissionMatches(java.util.Collections.unmodifiableList(matches), false))
        }
    }
    /** Stops admission and joins actual file work. The SAME journal/controller remains
     * retained for typed transport settlement and durable effect metadata publication. */
    suspend fun quiesceWorkAndJoin():Outcome<Unit>{
        if((currentCoroutineContext()[CustodyExecution]?:CustodyExecution.onThread())?.owner===effectIssuer)
            return Outcome.Failed(Failure(FailureCode.CONFLICT,"Original custody publication cannot quiesce its own engine"))
        if(currentCoroutineContext()[EngineExecution]?.owner===effectIssuer||EngineExecution.onThread()?.owner===effectIssuer)
            return Outcome.Failed(Failure(FailureCode.CONFLICT,"Job execution cannot join its own engine"))
        managedController?.retirementRefusal()?.let{return Outcome.Failed(it)}
        managedTreeController?.retirementRefusal()?.let{return Outcome.Failed(it)}
        incompleteTreeController?.retirementRefusal()?.let{return Outcome.Failed(it)}
        return withContext(NonCancellable+Dispatchers.IO){workStopping.withLock{
            closing.set(true);observedStreams.abortAll();worker.cancelAndJoin();active.value=null;workQuiesced=true
            Outcome.Success(Unit)
        }}
    }
    /** Joins structured result capture before close; failed close is sticky, never retried as success. */
    suspend fun shutdown() {
      if((currentCoroutineContext()[CustodyExecution]?:CustodyExecution.onThread())?.owner===effectIssuer)
          throw IOException("Original custody publication cannot close its own engine")
      if(currentCoroutineContext()[EngineExecution]?.owner===effectIssuer||EngineExecution.onThread()?.owner===effectIssuer)
          throw IllegalStateException("Job execution cannot retire its own engine")
      managedController?.retirementRefusal()?.let { throw ManagedInputFailure(it) }
      managedTreeController?.retirementRefusal()?.let { throw ManagedInputFailure(it) }
      incompleteTreeController?.retirementRefusal()?.let { throw ManagedInputFailure(it) }
      withContext(NonCancellable + Dispatchers.IO) { shutdownMutex.withLock {
        if (journalCloseConfirmed) return@withLock
        shutdownFailure?.let { throw it }
        closeDeferral=null
        closing.set(true)
        try {
            quiesceWorkAndJoin().value()
            custodyCalls.withLock {
            try {
            observedStreams.closeOutstanding()
            incompleteTreeController?.closeRefusal()?.let{if(it.code==FailureCode.CONFLICT)throw TreeReferencesHeld()else throw Rejected(it)}
            when(val tree=managedTreeController?.closeAndJoin()) {
                is Outcome.Failed -> if(tree.failure.code==FailureCode.CONFLICT)throw TreeReferencesHeld()else throw Rejected(tree.failure)
                else -> Unit
            }
            when(val input=managedController?.closeAndJoin()) {
                is Outcome.Failed -> if(input.failure.code==FailureCode.CONFLICT)throw InputReferencesHeld()else throw Rejected(input.failure)
                else -> Unit
            }
            when(val effects=effectSession?.close(effectIssuer)){
                is Outcome.Failed->if(effects.failure.code==FailureCode.CONFLICT)throw EffectReferencesHeld()else throw Rejected(effects.failure)
                else->Unit
            }
            scope.cancel()
            unusable = true
            mutex.withLock { journal.close(); journalCloseConfirmed = true }
            }catch(failure:Throwable){if(failure !is EffectReferencesHeld && failure !is TreeReferencesHeld && failure !is InputReferencesHeld)shutdownFailure=failure;throw failure}
            }
        } catch (failure: Throwable) {
            if(failure is EffectReferencesHeld || failure is TreeReferencesHeld || failure is InputReferencesHeld){
                val actual=JobOwnerCloseDeferred.issue();closeDeferral=actual;throw actual
            }
            shutdownFailure = failure;throw failure
        }
    } } }
    private suspend fun running(job: WorkJob) {
        currentCoroutineContext().ensureActive()
        mutex.withLock { requireUsable(); if (job.state != JobState.RUNNING) throw Stop() }
    }
    private suspend fun change(action: () -> Unit) = mutex.withLock { requireUsable(); action(); commit() }
    /** Known actual returned addresses are retained while shutdown waits for this worker.
     * A poisoned journal still refuses saves; this never bypasses a persistence failure. */
    private suspend fun captureObserved(action: () -> Unit) = withContext(NonCancellable) { mutex.withLock {
        if (journalCloseConfirmed) throw JournalFault(IOException("Result capture after confirmed close is not permitted"))
        action(); commit(permitClosingCapture = true)
    } }
    private suspend fun inspectJobInput(job: WorkJob, source: SourceObject): DirectoryEntry =
        managedTreeController?.inspectInput(job,source) ?: managedController?.inspectInput(job, source) ?: inspect(source)
    private suspend fun openJobInput(job: WorkJob, input: ObservedObject): ContentReader =
        managedTreeController?.openInput(job,input,registry) ?: managedController?.openInput(job, input, registry) ?: backend(input.location).openRead(input.location, input.evidence, 0).value()
    private val observedExecutor by lazy { ObservedPathExecutor(registry, ::change, ::captureObserved, ::running, observedStreams,
        ::openJobInput, { job, input -> managedController?.checkInput(job, input) == true }) }

    private suspend fun phase(job: WorkJob, item: WorkItem, phase: TransferPhase, intent: String? = null) {
        change {
            if (phase != TransferPhase.FINISHED && job.state != JobState.RUNNING) throw Stop()
            val cp = item.snapshot.checkpoint!!
            val now = Instant.now()
            val history = cp.journal.map { if (it.completedAt == null) it.copy(completedAt = now) else it } +
                PhaseRecord(phase, now, if (phase == TransferPhase.FINISHED) now else null)
            item.snapshot = item.snapshot.copy(checkpoint = cp.copy(phase = phase, journal = history))
            item.intent = intent
        }
    }
    /** Joined item execution, not a queue/fact inference. No producer receives the
     * original positive JobUse automatically across an independent scope. */
    private suspend fun <T> withEffectUnit(job:WorkJob,item:WorkItem,action:suspend()->T):T{
        val actual=effectSession
        if(actual==null)return withContext(EngineExecution(effectIssuer)){action()}
        var use:JobEffectUse?=null;var execution:Job?=null;var primary:Throwable?=null
        try{return coroutineScope{
            execution=currentCoroutineContext()[Job]!!
            val issued=actual.begin(effectIssuer,Any(),job.id,item.snapshot.id,execution!!)
            use=issued;synchronized(effectState){pendingEffectUnits[issued]=execution!!} // BEFORE backend action/admission.
            withContext(issued+EngineExecution(effectIssuer)){action()}
        }}catch(error:Throwable){primary=error;throw error}
        finally{
            val issued=use
            if(issued!=null)withContext(NonCancellable+EngineExecution(effectIssuer)){
                try{
                    publishEffectUnit(issued,checkNotNull(execution)) // Persisted but live local owners remain explicit Root custody, not byte-result failure.
                    val older=synchronized(effectState){pendingEffectUnits.entries.filter{it.key!==issued&&it.value.isCompleted}.map{it.key to it.value}}
                    for((previous,scope) in older)publishEffectUnit(previous,scope) // Unconfirmed results remain held; no transport retry.
                }
                catch(error:Throwable){if(primary==null)throw error else if(error!==primary)primary.addSuppressed(error)}
            }
        }
    }
    private suspend fun publishEffectUnit(use:JobEffectUse,execution:Job):Outcome<Unit> = effectPublication.withLock{
        val actual=checkNotNull(effectSession)
        val answer=actual.publishIo(effectIssuer,use,execution){facts->mutex.withLock{
            for(value in facts){
                val before=effectRecords[value.entry]
                if(before!=null)require(before.copy(returnedAddress=value.returnedAddress,
                    localRetirementConfirmed=value.localRetirementConfirmed,executionScopeJoined=value.executionScopeJoined)==value&&
                    (before.returnedAddress==null||before.returnedAddress==value.returnedAddress)&&
                    (!before.localRetirementConfirmed||value.localRetirementConfirmed)&&(!before.executionScopeJoined||value.executionScopeJoined))
                else require(effectRecords.size<100_000)
                effectRecords[value.entry]=value
            }
            commit(permitClosingCapture=true) // Actual native full-image acknowledgement BEFORE metadata callback.
        }}
        if(answer is Outcome.Success)synchronized(effectState){pendingEffectUnits.remove(use)}
        answer
    }
    /** Metadata-only reconciliation of ORIGINAL retained units after actual transport
     * settlement. It never repeats transport/effects or creates a fresh issuer. */
    suspend fun reconcileJobEffects():Outcome<Unit>{
        if(currentCoroutineContext()[EngineExecution]?.owner===effectIssuer||EngineExecution.onThread()?.owner===effectIssuer)
            return Outcome.Failed(Failure(FailureCode.CONFLICT,"Job execution cannot publish its own outer custody"))
        if(journalCloseConfirmed||unusable)return Outcome.Failed(Failure(FailureCode.IO,"Original effect journal is unavailable"))
        return withContext(NonCancellable+Dispatchers.IO){
            var held:Failure?=null
            val original=synchronized(effectState){pendingEffectUnits.entries.map{it.key to it.value}}
            for((use,actualScope) in original){
                if(!actualScope.isCompleted){held=Failure(FailureCode.CONFLICT,"Original execution scope is still active");continue}
                when(val result=publishEffectUnit(use,actualScope)){is Outcome.Failed->held=result.failure;is Outcome.Success->Unit}
            }
            held?.let{Outcome.Failed(it)}?:Outcome.Success(Unit)
        }
    }
    suspend fun inspectJobEffects(id:JobId,limit:Int=100):Outcome<List<JobIoEffectRecord>> = mutex.withLock{
        if(limit !in 1..1000)return@withLock Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Invalid effect history bound"))
        Outcome.Success(java.util.Collections.unmodifiableList(confirmedEffects.filter{it.job==id}.take(limit)))
    }
    private suspend fun execute(job: WorkJob) {
        if (job.plan != null) executeTree(job) else for ((index, item) in job.items.withIndex()) {
            try {
                running(job)
                if (item.snapshot.state in settledItems) continue
                if (item.intent != null) reject(FailureCode.AMBIGUOUS_OUTCOME, "Unresolved mutation intent cannot be replayed", item.snapshot.source)
                change { item.snapshot = item.snapshot.copy(state = ItemState.RUNNING) }
                withEffectUnit(job,item){
                when (val request = job.request) {
                    is OperationRequest.Create -> if (request.observedPath != null) observedExecutor.execute(job, item, index) else create(job, item, request)
                    is OperationRequest.Checksum -> checksum(job, item, request.sources[index], request.algorithm)
                    is OperationRequest.Copy -> if (request.observedPath != null) observedExecutor.execute(job, item, index) else transfer(job, item, request.sources[index], request.destinationDirectory, request.options, false)
                    is OperationRequest.Move -> transfer(job, item, request.sources[index], request.destinationDirectory, request.options, true)
                    is OperationRequest.Delete -> if (request.observedPath != null) observedExecutor.execute(job, item, index) else delete(job, item, request.consent.sources[index])
                    is OperationRequest.Rename -> if (request.observedPath != null) observedExecutor.execute(job, item, index) else rename(job, item, request)
                    is OperationRequest.SetMode -> setMode(job, item, request)
                    is OperationRequest.SetOwner -> setOwner(job, item, request)
                    is OperationRequest.CreateLink -> createLink(job, item, request)
                    is OperationRequest.ReplaceContent -> if (request.observedPath != null) observedExecutor.execute(job, item, index) else replaceContent(job, item, request)
                }
                }
            } catch (e: Stop) { break }
              catch (e: ObservedPathYield) { break }
              catch (e: JournalFault) { throw e }
              catch (e: CancellationException) { throw e }
              catch (e: Exception) {
                val failure = when (e) { is Rejected -> e.failure; is ObservedPathFailure -> e.failure; else -> null } ?: Failure(FailureCode.IO, "Job IO failed", item.snapshot.source)
                change { item.snapshot = item.snapshot.copy(state = ItemState.NEEDS_ATTENTION, failures = item.snapshot.failures + failure)
                    if (job.request.observedPathConsent() != null) job.state = JobState.NEEDS_ATTENTION }
            }
        }
        change {
            when (job.state) {
                JobState.CANCELLING -> {
                    job.items.filter { it.snapshot.state !in settledItems && it.snapshot.state != ItemState.NEEDS_ATTENTION }.forEach {
                        it.snapshot = it.snapshot.copy(state = if (it.intent == null) ItemState.CANCELLED else ItemState.NEEDS_ATTENTION)
                    }
                    job.state = if (job.items.any { it.snapshot.state == ItemState.NEEDS_ATTENTION }) JobState.NEEDS_ATTENTION else JobState.CANCELLED
                }
                JobState.RUNNING -> job.state = when {
                    job.items.any { it.snapshot.state == ItemState.NEEDS_ATTENTION } -> JobState.NEEDS_ATTENTION
                    job.items.all { it.snapshot.state == ItemState.COMPLETED || it.snapshot.state == ItemState.SKIPPED } -> JobState.COMPLETED
                    else -> JobState.PARTIALLY_COMPLETED
                }
                else -> Unit
            }
        }
    }
    private suspend fun create(job: WorkJob, item: WorkItem, request: OperationRequest.Create) {
        val existing = named(request.parent, request.rawName)
        if (existing != null) reject(FailureCode.CONFLICT, "Create destination already exists", existing.location)
        running(job); change { item.intent = "CREATE" }
        val receipt = backend(request.parent).create(outputBinding(job, item, request.parent), request.rawName, request.kind, job.guarantee).value()
        val entry = receipt.observed ?: reject(FailureCode.AMBIGUOUS_OUTCOME, "Create returned no identity")
        if (receipt.guarantee != job.guarantee) reject(FailureCode.AMBIGUOUS_OUTCOME, "Create returned a different guarantee")
        finishDirect(item, entry, receipt.durability)
    }
    /** Persist the exact direct-operation request and intent under the same owner guard as
     * transfer phases. A lost reply remains unresolved on reopen, never guessed/replayed. */
    private suspend fun beginDirect(job: WorkJob, item: WorkItem, intent: String) = change {
        if (job.state != JobState.RUNNING) throw Stop()
        item.intent = intent
    }
    private suspend fun finishDirect(item: WorkItem, result: DirectoryEntry? = null,
        durability: PublicationDurability = PublicationDurability.NOT_CONFIRMED) = change {
        item.result = result?.let { ObservedObject(it.location, it.evidence) }
        item.durability = durability
        item.intent = null
        item.snapshot = item.snapshot.copy(destination = result?.location, state = ItemState.COMPLETED)
    }
    private fun sameIdentity(actual: DirectoryEntry, expected: SourceObject) {
        if (expected.expected.objectToken == null || actual.evidence.objectToken != expected.expected.objectToken)
            reject(FailureCode.AMBIGUOUS_OUTCOME, "Mutation returned a different object identity", actual.location)
    }
    private suspend fun delete(job: WorkJob, item: WorkItem, source: SourceObject) {
        val entry = inspect(source) // exact evidence copied from the persisted permanent-deletion consent
        when (entry.metadata.type.valueOrNull()) {
            EntryType.REGULAR_FILE, EntryType.SYMBOLIC_LINK -> Unit
            EntryType.DIRECTORY -> {
                var nonempty = false
                backend(source.location).list(source.location) { event -> when (event) {
                    is ListingEvent.Entries -> if (event.entries.isNotEmpty()) nonempty = true
                    is ListingEvent.Incomplete -> throw Rejected(event.failure)
                    else -> Unit
                } }.value()
                if (nonempty) reject(FailureCode.UNSUPPORTED, "Recursive deletion is not implemented; directory retained", source.location)
            }
            else -> reject(FailureCode.UNSUPPORTED, "Deletion requires a known regular file, link or empty directory", source.location)
        }
        checkSourceParent(job, item)
        beginDirect(job, item, "DELETE")
        val receipt = backend(source.location).delete(source, job.guarantee).value()
        if (receipt.guarantee != job.guarantee || receipt.observed != null)
            reject(FailureCode.AMBIGUOUS_OUTCOME, "Deletion returned an unexpected receipt", source.location)
        val parentProgress = sourceParentAfterDelete(job, item)
        change { item.sourceDeleted = true; parentProgress?.let { it.first.sourceDirectoryEvidence = it.second } }
        if (job.request is OperationRequest.Move) change { item.intent = null; item.snapshot = item.snapshot.copy(state = ItemState.COMPLETED) }
        else finishDirect(item)
    }
    private suspend fun rename(job: WorkJob, item: WorkItem, request: OperationRequest.Rename) {
        inspect(request.source) // lstat-style evidence; do not read/follow the source link
        val parent = when (val navigation = backend(request.source.location).parent(request.source.location).value()) {
            is ParentNavigation.Available -> navigation.location
            is ParentNavigation.Boundary -> reject(FailureCode.UNSUPPORTED, "Cannot rename a navigation boundary", request.source.location)
        }
        if (item.name == null) change { item.name = request.newRawName }
        destination(job, item, request.source, parent)
        beginDirect(job, item, "RENAME")
        val expected = item.replacement?.let { DestinationExpectation.Existing(it.evidence) } ?: DestinationExpectation.Absent
        val receipt = backend(request.source.location).rename(request.source, outputBinding(job, item, parent), item.name!!, expected, job.guarantee).value()
        val result = receipt.observed ?: reject(FailureCode.AMBIGUOUS_OUTCOME, "Rename returned no observed destination", request.source.location)
        if (receipt.guarantee != job.guarantee) reject(FailureCode.AMBIGUOUS_OUTCOME, "Rename changed the requested guarantee", result.location)
        sameIdentity(result, request.source)
        finishDirect(item, result, receipt.durability)
    }
    private fun principalId(principal: Principal?): Int? = principal?.let {
        val id = it.numericId ?: reject(FailureCode.UNSUPPORTED, "A principal name is not a numeric ownership authorization")
        if (id !in 0..Int.MAX_VALUE.toLong()) reject(FailureCode.UNSUPPORTED, "Backend owner/group ID is outside the supported range")
        id.toInt()
    }
    private suspend fun metadataSource(job: WorkJob, source: SourceObject, capability: Capability): DirectoryEntry {
        if (job.guarantee != MutationGuarantee.CHECKED)
            reject(FailureCode.UNSUPPORTED, "Metadata SPI cannot conditionally compare a revision; explicit CHECKED policy required", source.location)
        return inspect(source).also {
            if (it.metadata.type.valueOrNull() !in setOf(EntryType.REGULAR_FILE, EntryType.DIRECTORY))
                reject(FailureCode.UNSUPPORTED, "Metadata actions do not follow or modify symbolic links", source.location)
            if (it.metadata.mode is Metadata.Synthetic || backend(source.location).capabilities(source.location).value()[capability] is CapabilitySupport.Unavailable)
                reject(FailureCode.UNSUPPORTED, "Storage does not authorize this POSIX metadata action", source.location)
        }
    }
    private suspend fun setMode(job: WorkJob, item: WorkItem, request: OperationRequest.SetMode) {
        metadataSource(job, request.source, Capability.CHMOD)
        beginDirect(job, item, "SET_MODE")
        val result = backend(request.source.location).setMode(request.source, request.mode).value()
        sameIdentity(result, request.source)
        if (result.metadata.mode !is Metadata.Reported || result.metadata.mode.valueOrNull() != request.mode)
            reject(FailureCode.AMBIGUOUS_OUTCOME, "Requested mode was not confirmed by storage", result.location)
        finishDirect(item, result)
    }
    private suspend fun setOwner(job: WorkJob, item: WorkItem, request: OperationRequest.SetOwner) {
        metadataSource(job, request.source, Capability.CHOWN)
        val uid = principalId(request.owner); val gid = principalId(request.group)
        beginDirect(job, item, "SET_OWNER")
        val result = backend(request.source.location).setOwner(request.source, uid, gid).value()
        sameIdentity(result, request.source)
        if ((uid != null && (result.metadata.owner !is Metadata.Reported || result.metadata.owner.valueOrNull()?.numericId != uid.toLong())) ||
            (gid != null && (result.metadata.group !is Metadata.Reported || result.metadata.group.valueOrNull()?.numericId != gid.toLong())))
            reject(FailureCode.AMBIGUOUS_OUTCOME, "Requested numeric ownership was not confirmed by storage", result.location)
        finishDirect(item, result)
    }
    private suspend fun createLink(job: WorkJob, item: WorkItem, request: OperationRequest.CreateLink) {
        if (named(request.parent, request.rawName) != null) reject(FailureCode.CONFLICT, "Link destination exists; no implicit replacement", request.parent)
        when (val target = request.target) {
            is LinkTarget.Symbolic -> Unit // raw text, never interpreted as an operation address
            is LinkTarget.Hard -> {
                val source = inspect(target.source)
                if (source.metadata.type.valueOrNull() !in setOf(EntryType.REGULAR_FILE, EntryType.SYMBOLIC_LINK))
                    reject(FailureCode.UNSUPPORTED, "Hard links require a regular file or link object", target.source.location)
            }
        }
        beginDirect(job, item, "CREATE_LINK")
        val receipt = backend(request.parent).createLink(outputBinding(job, item, request.parent), request.rawName, request.target, job.guarantee).value()
        if (receipt.guarantee != job.guarantee) reject(FailureCode.AMBIGUOUS_OUTCOME, "Link returned a different guarantee")
        val result = receipt.observed ?: reject(FailureCode.AMBIGUOUS_OUTCOME, "Link returned no identity")
        when (val target = request.target) {
            is LinkTarget.Hard -> sameIdentity(result, target.source)
            is LinkTarget.Symbolic -> if (result.metadata.type.valueOrNull() != EntryType.SYMBOLIC_LINK ||
                result.metadata.symlinkTarget.valueOrNull() != target.rawTarget)
                reject(FailureCode.AMBIGUOUS_OUTCOME, "Created symbolic-link text/type was not confirmed", result.location)
        }
        finishDirect(item, result, receipt.durability)
    }
    private suspend fun replaceContent(job: WorkJob, item: WorkItem, request: OperationRequest.ReplaceContent) {
        if (request.requireAtomic) reject(FailureCode.UNSUPPORTED, "Guaranteed atomic editor replacement is not implemented", request.source.location)
        val original = inspect(request.source)
        if (original.metadata.type.valueOrNull() != EntryType.REGULAR_FILE)
            reject(FailureCode.UNSUPPORTED, "Editor replacement does not follow links or replace directories", request.source.location)
        val input = item.editorInput ?: reject(FailureCode.AMBIGUOUS_OUTCOME, "Editor input evidence was not captured", request.stagedContent)
        val parent = when (val navigation = backend(original.location).parent(original.location).value()) {
            is ParentNavigation.Available -> navigation.location
            is ParentNavigation.Boundary -> reject(FailureCode.UNSUPPORTED, "Editor destination has no accessible parent", original.location)
        }
        change { item.name = original.rawName; item.replacement = ObservedObject(original.location, request.source.expected) }
        // Original expected evidence is explicit replacement consent, never a blind overwrite.
        // Hash both stage and final bytes; editor input remains untouched, including after failure.
        transfer(job, item, SourceObject(input.location, input.evidence), parent,
            TransferOptions(CopyVerification.SHA256_READ_BACK, preserveModificationTime = false, preservePosixMode = true),
            move = false, metadataSource = original, verifyFinal = true)
    }
    private fun hash(algorithm: ChecksumAlgorithm = ChecksumAlgorithm.SHA256) = MessageDigest.getInstance(if (algorithm == ChecksumAlgorithm.SHA256) "SHA-256" else "SHA-512")
    private fun digest(hash: MessageDigest, algorithm: ChecksumAlgorithm = ChecksumAlgorithm.SHA256) = Digest(algorithm, hash.digest().joinToString("") { "%02x".format(it) })
    private fun prefix(hash: MessageDigest) = digest(hash.clone() as MessageDigest)
    private suspend fun checksum(job: WorkJob, item: WorkItem, source: SourceObject, algorithm: ChecksumAlgorithm) {
        val entry = inspect(source)
        if (entry.metadata.type.valueOrNull() != EntryType.REGULAR_FILE) reject(FailureCode.UNSUPPORTED, "Checksum requires a regular file", source.location)
        val hash = hash(algorithm); var count = 0L
        backend(source.location).openRead(source.location, source.expected, 0).value().useJobInput { reader ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                running(job); val n = reader.read(buffer); if (n < 0) break
                if (n == 0) reject(FailureCode.IO, "Reader made no progress")
                hash.update(buffer, 0, n); count = Math.addExact(count, n.toLong())
                change { item.snapshot = item.snapshot.copy(completedBytes = count) }
            }
        }
        inspect(source)
        if (entry.metadata.sizeBytes.valueOrNull()?.let { it != count } == true)
            reject(FailureCode.CHANGED, "Checksum source byte count differs", source.location)
        change { item.snapshot = item.snapshot.copy(state = ItemState.COMPLETED, checksum = digest(hash, algorithm)) }
    }
    private suspend fun named(parent: Location, name: String): DirectoryEntry? {
        val matches = mutableListOf<DirectoryEntry>()
        var count = 0
        backend(parent).list(parent) { event -> when (event) {
            is ListingEvent.Incomplete -> throw Rejected(event.failure)
            is ListingEvent.Entries -> {
                count += event.entries.size
                if (count > 100_000) reject(FailureCode.UNSUPPORTED, "Destination listing budget exhausted", parent)
                matches += event.entries.filter { it.rawName == name }
            }
            else -> Unit
        } }.value()
        if (matches.size > 1) reject(FailureCode.CONFLICT, "Multiple provider entries share destination name", parent)
        return matches.singleOrNull()
    }
    private suspend fun destination(job: WorkJob, item: WorkItem, source: SourceObject, parent: Location) {
        outputBinding(job, item, parent)
        val existing = named(parent, item.name!!)
        if (existing?.location == source.location) reject(FailureCode.INVALID_INPUT, "Source and destination are the same location", source.location)
        val approved = item.replacement
        if (approved != null) {
            if (existing == null || existing.location != approved.location) reject(FailureCode.CHANGED, "Approved destination changed", parent)
            strong(existing.evidence, approved.evidence, existing.location)
        } else if (existing != null) {
            change {
                job.conflicts += JobConflict(ConflictId(UUID.randomUUID().toString()), source, ObservedObject(existing.location, existing.evidence))
                item.snapshot = item.snapshot.copy(state = ItemState.NEEDS_ATTENTION)
            }
            throw Stop()
        }
    }
    private suspend fun validateOwnedStage(job: WorkJob, item: WorkItem, source: SourceObject, parent: Location, stage: StagedObject) {
        if (stage.backendId != backend(parent).id || stage.operationId != "${job.id.value}:${item.snapshot.id.value}" ||
            stage.initialEvidence.objectToken == null || stage.initialEvidence.revisionToken == null || operationParent(stage.location) != parent)
            reject(FailureCode.AMBIGUOUS_OUTCOME, "Stage does not have exact owned attribution/strong creation evidence")
        val protected = listOf(ObservedObject(source.location, source.expected)) + listOfNotNull(item.editorInput,
            (job.request as? OperationRequest.ReplaceContent)?.source?.let { ObservedObject(it.location, it.expected) })
        for (original in protected) if (stage.location == original.location ||
            (backend(stage.location).id == backend(original.location).id && stage.initialEvidence.objectToken == original.evidence.objectToken))
            reject(FailureCode.AMBIGUOUS_OUTCOME, "Owned stage overlaps immutable input/original source; not written or cleaned")
    }
    private suspend fun transfer(job: WorkJob, item: WorkItem, source: SourceObject, parent: Location, options: TransferOptions, move: Boolean,
        metadataSource: DirectoryEntry? = null, verifyFinal: Boolean = false) {
        if (item.snapshot.checkpoint?.publishedObject != null) {
            completePublication(job, item, source, parent, options, move, verifyFinal)
            return
        }
        val entry = inspectJobInput(job, source)
        if (entry.metadata.type.valueOrNull() != EntryType.REGULAR_FILE)
            reject(FailureCode.UNSUPPORTED, "This transfer slice handles regular files only; links/directories are retained", source.location)
        if (item.name == null) change { item.name = (job.request as? OperationRequest.Copy)?.destinationRawName ?: entry.rawName }
        destination(job, item, source, parent)
        val dest = backend(parent)
        if (item.snapshot.checkpoint == null) change {
            item.snapshot = item.snapshot.copy(checkpoint = TransferCheckpoint(item.snapshot.id, ObservedObject(source.location, source.expected),
                item.replacement, null, 0, null, TransferPhase.PREPARING, emptyList(), null, null, false))
        }
        if (item.stage == null) {
            phase(job, item, TransferPhase.PREPARING, "STAGE")
            val stage = dest.stage(outputBinding(job, item, parent), "${job.id.value}:${item.snapshot.id.value}", job.guarantee).value()
            change { item.stage = stage; item.intent = null; item.snapshot = item.snapshot.copy(checkpoint = item.snapshot.checkpoint!!.copy(
                stagingObject = ObservedObject(stage.location, stage.initialEvidence), retainedBytes = 0, retainedPrefixDigest = null)) }
        }
        var stage = item.stage!!
        validateOwnedStage(job, item, source, parent, stage)
        var cp = item.snapshot.checkpoint!!
        var resumed = cp.retainedPrefixDigest != null
        var writer = dest.openWrite(stage, if (resumed) ResumePoint(cp.stagingObject!!.evidence, cp.retainedBytes, cp.retainedPrefixDigest!!) else null)
        if (writer is Outcome.Failed && writer.failure.code == FailureCode.UNSUPPORTED && resumed) {
            // Retain abandoned stage identities in the journal; never delete an unvalidated partial.
            change { item.abandoned += stage; item.stage = null; item.intent = "STAGE" }
            stage = dest.stage(outputBinding(job, item, parent), "${job.id.value}:${item.snapshot.id.value}", job.guarantee).value()
            change { item.stage = stage; item.intent = null; item.snapshot = item.snapshot.copy(completedBytes = 0, checkpoint = cp.copy(
                retainedBytes = 0, retainedPrefixDigest = null, stagingObject = ObservedObject(stage.location, stage.initialEvidence))) }
            cp = item.snapshot.checkpoint!!; resumed = false
            validateOwnedStage(job, item, source, parent, stage)
            writer = dest.openWrite(stage, null)
        }
        val hash = hash(); var count = 0L
        writer.value().use { output ->
            openJobInput(job, ObservedObject(source.location, source.expected)).useJobInput { input ->
                val buffer = ByteArray(64 * 1024)
                // Rebuild digest from original source prefix; stage.openWrite separately validated retained bytes.
                while (count < cp.retainedBytes) {
                    running(job); val n = input.read(buffer, 0, minOf(buffer.size.toLong(), cp.retainedBytes - count).toInt())
                    if (n <= 0) reject(FailureCode.CHANGED, "Source retained prefix ended early", source.location)
                    hash.update(buffer, 0, n); count += n
                }
                if (resumed && prefix(hash) != cp.retainedPrefixDigest) reject(FailureCode.CHANGED, "Source prefix differs from checkpoint", source.location)
                phase(job, item, TransferPhase.COPYING)
                while (true) {
                    running(job); val n = input.read(buffer); if (n < 0) break
                    running(job)
                    if (n == 0) reject(FailureCode.IO, "Reader made no progress")
                    job.plan?.let { plan ->
                        val others = job.items.filter { it !== item }.sumOf { it.snapshot.completedBytes }
                        if (count > plan.limits.maxBytes - others - n) reject(FailureCode.UNSUPPORTED, "Actual transfer-byte budget exhausted", source.location)
                    }
                    output.write(buffer, 0, n); hash.update(buffer, 0, n); count = Math.addExact(count, n.toLong())
                    val evidence = output.checkpoint()
                    change { item.snapshot = item.snapshot.copy(completedBytes = count, checkpoint = item.snapshot.checkpoint!!.copy(
                        stagingObject = ObservedObject(stage.location, evidence), retainedBytes = count, retainedPrefixDigest = prefix(hash))) }
                }
                // Also establish a checkpoint for a zero-byte file.
                val evidence = output.checkpoint()
                change { item.snapshot = item.snapshot.copy(checkpoint = item.snapshot.checkpoint!!.copy(
                    stagingObject = ObservedObject(stage.location, evidence), retainedBytes = count, retainedPrefixDigest = prefix(hash))) }
            }
        }
        val sourceDigest = digest(hash)
        itemNode(job,item)?.sourceSha256?.let{expected->if(sourceDigest!=Digest(ChecksumAlgorithm.SHA256,expected))
            reject(FailureCode.CHANGED,"Original sealed tree payload hash differs; destination not published",source.location)}
        inspectJobInput(job, source)
        val total = entry.metadata.sizeBytes.valueOrNull()
        if (total != null && total != count) reject(FailureCode.CHANGED, "Source byte count changed", source.location)
        phase(job, item, TransferPhase.VERIFYING)
        val stageObserved = item.snapshot.checkpoint!!.stagingObject!!
        val stageNow = dest.inspect(stageObserved.location).value()
        strong(stageNow.evidence, stageObserved.evidence, stageObserved.location)
        val stageSize = stageNow.metadata.sizeBytes.valueOrNull()
        if (stageSize != null && stageSize != count) reject(FailureCode.CHANGED, "Staging byte count differs", stageObserved.location)
        if (move || options.copyVerification == CopyVerification.SHA256_READ_BACK || stageSize == null) {
            val observed = item.snapshot.checkpoint!!.stagingObject!!
            val receipt = readBack(job, observed, sourceDigest, count)
            change { item.snapshot = item.snapshot.copy(checkpoint = item.snapshot.checkpoint!!.copy(verification = receipt)) }
        }
        preserve(job, item, itemNode(job,item)?.targetMetadata?.archiveMetadata ?: (metadataSource ?: entry).metadata, options)
        destination(job, item, source, parent)
        inspectJobInput(job, source)
        phase(job, item, TransferPhase.PUBLISHING, "PUBLISH")
        val expectation = item.replacement?.let { DestinationExpectation.Existing(it.evidence) } ?: DestinationExpectation.Absent
        val result = dest.publish(stage, item.snapshot.checkpoint!!.stagingObject!!.evidence, outputBinding(job, item, parent), item.name!!, expectation, job.guarantee).value()
        if (result.guarantee != job.guarantee) reject(FailureCode.AMBIGUOUS_OUTCOME, "Backend returned a different mutation guarantee", parent)
        val published = result.observed ?: reject(FailureCode.AMBIGUOUS_OUTCOME, "Publication returned no identity", parent)
        val proof = result.publicationStage ?: reject(FailureCode.AMBIGUOUS_OUTCOME, "Publication has unknown stage disposition; retain source and stage")
        if (proof.stage != stage || published.evidence.objectToken != stage.initialEvidence.objectToken || published.evidence.revisionToken == null ||
            published.location == stage.location || published.metadata.type.valueOrNull() != EntryType.REGULAR_FILE)
            reject(FailureCode.AMBIGUOUS_OUTCOME, "Publication is not the exact owned stage/destination")
        if (proof.disposition == PublicationStageDisposition.RETAINED_ALIAS && proof.observedAlias!!.evidence != published.evidence)
            reject(FailureCode.AMBIGUOUS_OUTCOME, "Retained alias and published revision differ")
        change {
            item.intent = null; item.durability = result.durability; item.publicationStage = proof
            item.stageCleanup = if (proof.disposition == PublicationStageDisposition.CONSUMED) StageCleanupState.DONE else StageCleanupState.PENDING
            item.snapshot = item.snapshot.copy(destination = published.location, checkpoint = item.snapshot.checkpoint!!.copy(
                publishedObject = ObservedObject(published.location, published.evidence), verification = null))
        }
        completePublication(job, item, source, parent, options, move, verifyFinal)
    }
    /** Resumes only a fully journaled publication, never writer/republication after alias disposal. */
    private suspend fun completePublication(job: WorkJob, item: WorkItem, source: SourceObject, parent: Location,
        options: TransferOptions, move: Boolean, verifyFinal: Boolean) {
        running(job)
        val proof = item.publicationStage ?: reject(FailureCode.AMBIGUOUS_OUTCOME, "Publication stage disposition unknown")
        var published = item.snapshot.checkpoint!!.publishedObject ?: reject(FailureCode.AMBIGUOUS_OUTCOME, "Publication evidence missing")
        val sourceDigest = item.snapshot.checkpoint!!.retainedPrefixDigest ?: reject(FailureCode.AMBIGUOUS_OUTCOME, "Complete source digest missing")
        val count = item.snapshot.checkpoint!!.retainedBytes
        if (item.stageCleanup == StageCleanupState.PENDING) {
            val alias = proof.observedAlias ?: reject(FailureCode.AMBIGUOUS_OUTCOME, "Owned alias evidence missing")
            if (proof.disposition != PublicationStageDisposition.RETAINED_ALIAS || alias.evidence != published.evidence)
                reject(FailureCode.AMBIGUOUS_OUTCOME, "Cleanup proof is not the recorded current publication")
            beginDirect(job, item, "CLEANUP_PUBLISHED_STAGE")
            val cleaned = backend(published.location).cleanupPublishedStage(proof.stage, alias.evidence,
                SourceObject(published.location, published.evidence), outputBinding(job, item, parent), job.guarantee).value()
            val after = cleaned.observed ?: reject(FailureCode.AMBIGUOUS_OUTCOME, "Cleanup has no final observed publication")
            if (cleaned.guarantee != job.guarantee || after.location != published.location || after.evidence.objectToken != published.evidence.objectToken ||
                after.evidence.revisionToken == null || after.metadata.type.valueOrNull() != EntryType.REGULAR_FILE)
                reject(FailureCode.AMBIGUOUS_OUTCOME, "Cleanup changed the published object/guarantee")
            published = ObservedObject(after.location, after.evidence)
            change { item.intent = null; item.stageCleanup = StageCleanupState.DONE; item.durability = cleaned.durability
                item.snapshot = item.snapshot.copy(checkpoint = item.snapshot.checkpoint!!.copy(publishedObject = published, verification = null)) }
        }
        if (item.stageCleanup != StageCleanupState.DONE) reject(FailureCode.AMBIGUOUS_OUTCOME, "Owned stage cleanup unfinished")
        if (item.abandoned.isNotEmpty()) reject(FailureCode.UNSUPPORTED, "Abandoned nonpublished stages retained; exact namespace needs separate bound disposal")
        inspectJobInput(job, source)
        if (move) {
            if (item.durability != PublicationDurability.DATA_AND_NAMESPACE_SYNCED)
                reject(FailureCode.UNSUPPORTED, "Destination data and namespace durability were not acknowledged; source retained", published.location)
            // Read final destination, not merely the stage. Always SHA-256 even for BYTE_COUNT options.
            val verified = readBack(job, ObservedObject(published.location, published.evidence), sourceDigest, count)
            change { item.snapshot = item.snapshot.copy(checkpoint = item.snapshot.checkpoint!!.copy(verification = verified)) }
            inspectJobInput(job, source)
            strong(backend(published.location).inspect(published.location).value().evidence, verified.destination.evidence, published.location)
            outputBinding(job, item, parent)
            checkSourceParent(job, item)
            strong(backend(published.location).inspect(published.location).value().evidence, verified.destination.evidence, published.location)
            phase(job, item, TransferPhase.DELETING_SOURCE, "DELETE_SOURCE")
            val deletion = backend(source.location).delete(source, job.guarantee).value()
            if (deletion.guarantee != job.guarantee) reject(FailureCode.AMBIGUOUS_OUTCOME, "Backend returned a different deletion guarantee", source.location)
            val parentProgress = sourceParentAfterDelete(job, item)
            change { item.intent = null; item.sourceDeleted = true; parentProgress?.let { it.first.sourceDirectoryEvidence = it.second }
                item.snapshot = item.snapshot.copy(checkpoint = item.snapshot.checkpoint!!.copy(sourceDeletionConfirmed = true)) }
        } else if (item.durability != PublicationDurability.DATA_AND_NAMESPACE_SYNCED) {
            reject(FailureCode.AMBIGUOUS_OUTCOME, "Final publication namespace/data durability unconfirmed; source and input retained", published.location)
        } else if (verifyFinal || options.copyVerification == CopyVerification.SHA256_READ_BACK) {
            val verified = readBack(job, ObservedObject(published.location, published.evidence), sourceDigest, count)
            change { if (verifyFinal) item.result = verified.destination
                item.snapshot = item.snapshot.copy(checkpoint = item.snapshot.checkpoint!!.copy(verification = verified)) }
        }
        phase(job, item, TransferPhase.FINISHED)
        change { item.snapshot = item.snapshot.copy(state = ItemState.COMPLETED) }
    }
    private suspend fun readBack(job: WorkJob, observed: ObservedObject, expected: Digest, bytes: Long): VerificationReceipt {
        val backend = backend(observed.location); val hash = hash(); var count = 0L
        strong(backend.inspect(observed.location).value().evidence, observed.evidence, observed.location)
        backend.openRead(observed.location, observed.evidence, 0).value().useJobInput { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                running(job); val n = input.read(buffer); if (n < 0) break
                if (n == 0) reject(FailureCode.IO, "Reader made no progress")
                if (n > bytes - count) reject(FailureCode.CHANGED, "Destination exceeds expected read-back byte count", observed.location)
                hash.update(buffer, 0, n); count = Math.addExact(count, n.toLong())
            }
        }
        strong(backend.inspect(observed.location).value().evidence, observed.evidence, observed.location)
        val actual = digest(hash)
        if (actual != expected || count != bytes) reject(FailureCode.CHANGED, "Destination read-back digest or count differs", observed.location)
        return VerificationReceipt(observed, actual, count)
    }
    private suspend fun preserve(job: WorkJob, item: WorkItem, desired: EntryMetadata, options: TransferOptions) {
        suspend fun apply(label: String, confirms:(DirectoryEntry)->Boolean, action: suspend (SourceObject) -> Outcome<DirectoryEntry>) {
            running(job)
            change { item.intent = "METADATA" }
            val observed = item.snapshot.checkpoint!!.stagingObject!!
            when (val result = action(SourceObject(observed.location, observed.evidence))) {
                is Outcome.Success -> {
                    sameIdentity(result.value,SourceObject(observed.location,observed.evidence))
                    if(result.value.location!=observed.location||result.value.metadata.type!=Metadata.Reported(EntryType.REGULAR_FILE)||result.value.evidence.revisionToken==null)
                        reject(FailureCode.AMBIGUOUS_OUTCOME,"Metadata setter changed the original stage address/type or dropped version evidence",observed.location)
                    if(!confirms(result.value))reject(FailureCode.AMBIGUOUS_OUTCOME,"Metadata setter did not confirm the exact requested value",observed.location)
                    change { item.intent = null; item.snapshot = item.snapshot.copy(checkpoint = item.snapshot.checkpoint!!.copy(
                        stagingObject = ObservedObject(result.value.location, result.value.evidence))) }
                }
                is Outcome.Failed -> {
                    if (result.failure.code !in setOf(FailureCode.UNSUPPORTED, FailureCode.DENIED)) throw Rejected(result.failure)
                    change { item.intent = null; item.snapshot = item.snapshot.copy(metadataLosses = item.snapshot.metadataLosses + label) }
                }
            }
        }
        val backend = backend(item.stage!!.location)
        if (options.preservePosixMode) {
            val mode = desired.mode
            if (mode is Metadata.Reported) apply("POSIX mode could not be preserved",{it.metadata.mode==Metadata.Reported(mode.value)}) { backend.setMode(it, mode.value) }
            else change { item.snapshot = item.snapshot.copy(metadataLosses = item.snapshot.metadataLosses + "POSIX mode unavailable or synthetic") }
        }
        if (options.preserveModificationTime) {
            val time = desired.modified
            if (time is Metadata.Reported) apply("Modification time could not be preserved",{it.metadata.modified==Metadata.Reported(time.value)}) { backend.setModified(it, time.value) }
            else change { item.snapshot = item.snapshot.copy(metadataLosses = item.snapshot.metadataLosses + "Modification time unavailable") }
        }
    }
    private suspend fun operationParent(location: Location): Location = when (val parent = backend(location).parent(location).value()) {
        is ParentNavigation.Available -> parent.location
        is ParentNavigation.Boundary -> reject(FailureCode.UNSUPPORTED, "Operation has no accessible parent", location)
    }
    private suspend fun captureBinding(parent: Location, expected: DirectoryBinding?): DirectoryBinding {
        val binding = expected?.copy(descendants = expected.descendants.toList()) ?: run {
            val observed = backend(parent).inspect(parent).value()
            if (observed.metadata.type.valueOrNull() != EntryType.DIRECTORY) reject(FailureCode.UNSUPPORTED, "Destination is not a directory", parent)
            val token = observed.evidence.objectToken ?: reject(FailureCode.UNSUPPORTED, "Destination lacks stable directory identity", parent)
            DirectoryBinding(DirectoryIdentity(parent, token))
        }
        if (binding.parent.location != parent) reject(FailureCode.CHANGED, "Chosen directory does not match request parent", parent)
        validateBinding(binding)
        return binding
    }
    private suspend fun validateBinding(binding: DirectoryBinding) {
        val chain = listOf(binding.anchor) + binding.descendants
        val owner = backend(binding.anchor.location).id
        for ((index, expected) in chain.withIndex()) {
            if (backend(expected.location).id != owner) reject(FailureCode.UNSUPPORTED, "Binding crosses backend ownership", expected.location)
            val actual = backend(expected.location).inspect(expected.location).value()
            if (actual.evidence.objectToken == null)
                reject(FailureCode.UNSUPPORTED, "Binding requires a positively identified directory", expected.location)
            if (actual.location != expected.location || actual.evidence.objectToken != expected.objectToken || actual.metadata.type.valueOrNull() != EntryType.DIRECTORY)
                reject(FailureCode.CHANGED, "Chosen directory object changed", expected.location)
            if (index > 0 && operationParent(expected.location) != chain[index - 1].location)
                reject(FailureCode.CHANGED, "Binding does not have the exact direct parent relationship", expected.location)
        }
    }
    private suspend fun outputBinding(job: WorkJob, item: WorkItem, parent: Location): DirectoryBinding {
        val binding = item.parentBinding ?: job.binding ?: reject(FailureCode.AMBIGUOUS_OUTCOME, "No durable chosen output directory", parent)
        if (binding.parent.location != parent) reject(FailureCode.CHANGED, "Output parent differs from durable binding", parent)
        validateBinding(binding)
        return binding
    }
    private fun plannedSource(job: WorkJob, node: PlannedNode): SourceObject =
        if (node.type == EntryType.DIRECTORY) node.source.copy(expected = job.items[node.index].sourceDirectoryEvidence ?: node.source.expected) else node.source
    private fun itemNode(job: WorkJob, item: WorkItem): PlannedNode? = job.plan?.nodes?.get(job.items.indexOf(item))
    /** Validate exact remaining membership. Only a just-acknowledged known child deletion permits
     * a new directory revision; a leaf's original expected evidence is NEVER refreshed. */
    private suspend fun sourceDirectory(job: WorkJob, node: PlannedNode, deleting: WorkItem? = null): ObjectEvidence {
        managedTreeController?.checkDirectory(job,node)?.let{return it}
        val source = plannedSource(job, node)
        val before = backend(source.location).inspect(source.location).value()
        if (before.evidence.objectToken != node.source.expected.objectToken || before.metadata.type.valueOrNull() != EntryType.DIRECTORY || before.metadata.mode != node.mode || before.metadata.owner != node.owner || before.metadata.group != node.group)
            reject(FailureCode.CHANGED, "Planned directory identity/type/mode/ownership changed", source.location)
        if (deleting == null) strong(before.evidence, source.expected, source.location)
        val expected = job.plan!!.nodes.filter { it.parent == node.index && !job.items[it.index].sourceDeleted && job.items[it.index] !== deleting }
            .associate { it.source.location to plannedSource(job, it).expected }
        val seen = HashSet<Location>()
        backend(source.location).list(source.location) { event -> when (event) {
            is ListingEvent.Incomplete -> throw Rejected(event.failure)
            is ListingEvent.Entries -> for (entry in event.entries) {
                if (deleting == null) running(job) else { currentCoroutineContext().ensureActive(); mutex.withLock { requireUsable() } }
                val evidence = expected[entry.location] ?: reject(FailureCode.CHANGED, "New or unplanned source child; consent not expanded", entry.location)
                if (!seen.add(entry.location)) reject(FailureCode.CHANGED, "Duplicate source child", entry.location)
                strong(entry.evidence, evidence, entry.location)
            }
            else -> Unit
        } }.value()
        if (seen != expected.keys) reject(FailureCode.CHANGED, "Planned source membership changed", source.location)
        val after = backend(source.location).inspect(source.location).value()
        strong(after.evidence, before.evidence, source.location)
        return after.evidence
    }
    private suspend fun checkSourceParent(job: WorkJob, item: WorkItem) {
        val node = itemNode(job, item) ?: return
        node.parent?.let { sourceDirectory(job, job.plan!!.nodes[it]) }
    }
    private suspend fun sourceParentAfterDelete(job: WorkJob, item: WorkItem): Pair<WorkItem, ObjectEvidence>? {
        val node = itemNode(job, item) ?: return null
        val parent = node.parent ?: return null
        return job.items[parent] to sourceDirectory(job, job.plan!!.nodes[parent], item)
    }
    private suspend fun executeTree(job: WorkJob) {
        val plan = job.plan!!
        suspend fun executeNode(node: PlannedNode) {
            val item = job.items[node.index]
            running(job)
            if (item.snapshot.state == ItemState.SKIPPED) {
                change { plan.nodes.filter { it.root == node.root && it.index > node.index }.filter { candidate ->
                    var parent = candidate.parent
                    while (parent != null && parent != node.index) parent = plan.nodes[parent].parent
                    parent == node.index
                }.forEach { child -> if (job.items[child.index].snapshot.state !in settledItems) job.items[child.index].snapshot = job.items[child.index].snapshot.copy(state = ItemState.SKIPPED) } }
                return
            }
            if (item.snapshot.state == ItemState.COMPLETED || item.sourceDeleted) return
            try {
                if (item.intent != null) reject(FailureCode.AMBIGUOUS_OUTCOME, "Unresolved tree mutation intent cannot be replayed", node.source.location)
                change { item.snapshot = item.snapshot.copy(state = ItemState.RUNNING) }
                val source = withEffectUnit(job,item){
                    plannedSource(job,node).also{if(node.type==EntryType.DIRECTORY)sourceDirectory(job,node)else inspectJobInput(job,it)}
                }
                if (job.request is OperationRequest.Delete) {
                    for (child in plan.nodes.filter { it.parent == node.index }) executeNode(child)
                    withEffectUnit(job,item){
                        if (plan.nodes.any { it.parent == node.index && !job.items[it.index].sourceDeleted })
                            reject(FailureCode.CHANGED, "Unfinished or retained descendant; directory deletion refused", source.location)
                        delete(job, item, plannedSource(job, node))
                    }
                    return
                }
                if (item.parentBinding == null) {
                    val parentBinding = if (node.parent == null) job.binding!! else createdBinding(job.items[node.parent])
                    change { item.parentBinding = parentBinding }
                }
                val parent = item.parentBinding!!.parent.location
                val options = when (val request = job.request) { is OperationRequest.Copy -> request.options; is OperationRequest.Move -> request.options; else -> error("Not a tree transfer") }
                val move = job.request is OperationRequest.Move
                when (node.type) {
                    EntryType.REGULAR_FILE -> withEffectUnit(job,item){transfer(job, item, source, parent, options, move,
                        verifyFinal=node.targetMetadata!=null)}
                    EntryType.SYMBOLIC_LINK -> withEffectUnit(job,item){transferLink(job, item, node, parent, options, move)}
                    EntryType.DIRECTORY -> {
                        withEffectUnit(job,item){
                            if (item.name == null) change { item.name = node.rawName }
                            if (item.result == null) {
                                destination(job, item, source, parent)
                                if (item.replacement != null) reject(FailureCode.UNSUPPORTED, "Directory replacement/merge is not implemented; choose Skip or KeepBoth", parent)
                                beginDirect(job, item, "CREATE_DIRECTORY")
                                val receipt = backend(parent).create(outputBinding(job, item, parent), item.name!!, CreationKind.DIRECTORY, job.guarantee).value()
                                val created = receipt.observed ?: reject(FailureCode.AMBIGUOUS_OUTCOME, "Created directory has no identity")
                                if (receipt.guarantee != job.guarantee || created.metadata.type.valueOrNull() != EntryType.DIRECTORY || created.evidence.objectToken == null)
                                    reject(FailureCode.AMBIGUOUS_OUTCOME, "Created directory result is unconfirmed")
                                change { item.intent = null; item.result = ObservedObject(created.location, created.evidence); item.durability = receipt.durability; item.snapshot = item.snapshot.copy(destination = created.location) }
                            }
                            validateBinding(createdBinding(item))
                        }
                        for (child in plan.nodes.filter { it.parent == node.index }) executeNode(child)
                        withEffectUnit(job,item){
                            if (plan.nodes.any { it.parent == node.index && job.items[it.index].snapshot.state !in settledItems })
                                reject(FailureCode.CHANGED, "Descendant needs attention; source directory retained", source.location)
                            finalizeDirectory(job, item, node, options, move)
                        }
                    }
                    else -> reject(FailureCode.UNSUPPORTED, "Unsupported planned node")
                }
            } catch (e: Stop) { throw e }
              catch (e: JournalFault) { throw e }
              catch (e: CancellationException) { throw e }
              catch (e: Exception) {
                val failure = when (e) { is Rejected -> e.failure; is ObservedPathFailure -> e.failure; else -> null } ?: Failure(FailureCode.IO, "Recursive node IO failed", node.source.location)
                change { item.snapshot = item.snapshot.copy(state = ItemState.NEEDS_ATTENTION, failures = item.snapshot.failures + failure)
                    if (job.request.observedPathConsent() != null) job.state = JobState.NEEDS_ATTENTION }
            }
        }
        for (root in plan.nodes.filter { it.parent == null }) {
            try { executeNode(root) } catch (_: Stop) { break }
        }
    }
    private fun createdBinding(item: WorkItem): DirectoryBinding {
        val parent = item.parentBinding ?: reject(FailureCode.AMBIGUOUS_OUTCOME, "Created directory has no saved parent")
        val result = item.result ?: reject(FailureCode.AMBIGUOUS_OUTCOME, "Created directory has no saved identity")
        val token = result.evidence.objectToken ?: reject(FailureCode.UNSUPPORTED, "Created directory has weak identity")
        return parent.copy(descendants = parent.descendants + DirectoryIdentity(result.location, token))
    }
    private suspend fun transferLink(job: WorkJob, item: WorkItem, node: PlannedNode, parent: Location, options: TransferOptions, move: Boolean) {
        val source = inspect(node.source)
        if (source.metadata.type.valueOrNull() != EntryType.SYMBOLIC_LINK || source.metadata.symlinkTarget != Metadata.Reported(node.linkText))
            reject(FailureCode.CHANGED, "Symbolic link text/type changed", node.source.location)
        if (item.name == null) change { item.name = node.rawName }
        destination(job, item, node.source, parent)
        if (item.replacement != null) reject(FailureCode.UNSUPPORTED, "Symlink replacement publication is not implemented; choose Skip or KeepBoth")
        beginDirect(job, item, "COPY_LINK")
        val receipt = backend(parent).createLink(outputBinding(job, item, parent), item.name!!, LinkTarget.Symbolic(node.linkText!!), job.guarantee).value()
        val created = receipt.observed ?: reject(FailureCode.AMBIGUOUS_OUTCOME, "Link result has no identity")
        if (receipt.guarantee != job.guarantee || created.metadata.type.valueOrNull() != EntryType.SYMBOLIC_LINK || created.metadata.symlinkTarget != Metadata.Reported(node.linkText))
            reject(FailureCode.AMBIGUOUS_OUTCOME, "Transferred link was not confirmed")
        change { item.intent = null; item.result = ObservedObject(created.location, created.evidence); item.durability = receipt.durability; item.snapshot = item.snapshot.copy(destination = created.location) }
        inspect(node.source)
        if (options.preservePosixMode || options.preserveModificationTime) change {
            item.snapshot = item.snapshot.copy(metadataLosses = item.snapshot.metadataLosses + "Symlink mode/mtime preservation is unsupported without following the link")
        }
        // There is no raw-link readback+durability contract equivalent to the required move gate.
        if (move) reject(FailureCode.UNSUPPORTED, "Link copied; link move durability/readback unsupported; source retained", node.source.location)
        finishDirect(item, created, receipt.durability)
    }
    private suspend fun finalizeDirectory(job: WorkJob, item: WorkItem, node: PlannedNode, options: TransferOptions, move: Boolean) {
        val binding = createdBinding(item)
        validateBinding(binding)
        checkDestinationDirectory(job, node, item)
        var current = backend(binding.parent.location).inspect(binding.parent.location).value()
        val desiredMode=node.targetMetadata?.archiveMetadata?.mode?:node.mode
        val desiredModified=node.targetMetadata?.archiveMetadata?.modified?:node.modified
        val preserveStoredAttributes=node.targetMetadata?.syntheticDirectory!=true
        if (current.evidence.objectToken != item.result!!.evidence.objectToken) reject(FailureCode.CHANGED, "Created directory was replaced")
        suspend fun preserveDirectory(label: String, confirmed: (DirectoryEntry) -> Boolean, action: suspend (SourceObject) -> Outcome<DirectoryEntry>) {
            if (job.guarantee != MutationGuarantee.CHECKED) {
                change { item.snapshot = item.snapshot.copy(metadataLosses = item.snapshot.metadataLosses + "$label requires explicit CHECKED policy") }; return
            }
            beginDirect(job, item, "DIRECTORY_METADATA")
            when (val result = action(SourceObject(current.location, current.evidence))) {
                is Outcome.Success -> { sameIdentity(result.value, SourceObject(current.location, current.evidence));
                    if (!confirmed(result.value)) reject(FailureCode.AMBIGUOUS_OUTCOME, "Directory metadata setter did not confirm requested value")
                    current = result.value
                    change { item.intent = null; item.result = ObservedObject(current.location, current.evidence) } }
                is Outcome.Failed -> if (result.failure.code in setOf(FailureCode.UNSUPPORTED, FailureCode.DENIED))
                    change { item.intent = null; item.snapshot = item.snapshot.copy(metadataLosses = item.snapshot.metadataLosses + label) }
                    else throw Rejected(result.failure)
            }
        }
        if (preserveStoredAttributes && options.preserveModificationTime) (desiredModified as? Metadata.Reported)?.let { time -> preserveDirectory("Directory mtime could not be preserved", { it.metadata.modified == Metadata.Reported(time.value) }) { backend(it.location).setModified(it, time.value) } }
        if (preserveStoredAttributes && options.preservePosixMode) (desiredMode as? Metadata.Reported)?.let { mode -> preserveDirectory("Directory mode could not be preserved", { it.metadata.mode == Metadata.Reported(mode.value) }) { backend(it.location).setMode(it, mode.value) } }
        if (preserveStoredAttributes && options.preservePosixMode && desiredMode !is Metadata.Reported) change {
            item.snapshot = item.snapshot.copy(metadataLosses = item.snapshot.metadataLosses + "Directory mode unavailable or synthetic")
        }
        if (preserveStoredAttributes && options.preserveModificationTime && desiredModified !is Metadata.Reported) change {
            item.snapshot = item.snapshot.copy(metadataLosses = item.snapshot.metadataLosses + "Directory modification time unavailable or synthetic")
        }
        // A new sync receipt is required AFTER children and final metadata; create's receipt is stale.
        beginDirect(job, item, "SYNC_DIRECTORY")
        when (val synced = backend(current.location).syncDirectory(binding)) {
            is Outcome.Failed -> {
                throw Rejected(synced.failure)
            }
            is Outcome.Success -> {
                val result = synced.value.observed ?: reject(FailureCode.AMBIGUOUS_OUTCOME, "Directory sync has no observed identity")
                if (result.location != current.location || result.metadata.type.valueOrNull() != EntryType.DIRECTORY ||
                    result.metadata.mode != current.metadata.mode || result.metadata.modified != current.metadata.modified)
                    reject(FailureCode.AMBIGUOUS_OUTCOME, "Synced directory is not the intended final state")
                strong(result.evidence, current.evidence, current.location)
                if (synced.value.durability != PublicationDurability.DATA_AND_NAMESPACE_SYNCED)
                    reject(FailureCode.UNSUPPORTED, "Final directory durability not acknowledged; source retained")
                change { item.intent = null; item.finalDirectory = ObservedObject(result.location, result.evidence); item.finalDirectoryDurability = synced.value.durability
                    item.finalDirectoryMetadata = DirectoryFinalMetadata(result.metadata.mode, result.metadata.modified, result.metadata.owner, result.metadata.group) }
            }
        }
        if (move) {
            if (job.plan!!.nodes.any { it.parent == node.index && !job.items[it.index].sourceDeleted })
                reject(FailureCode.CHANGED, "Skipped/retained child keeps source directory", node.source.location)
            checkDestinationDirectory(job, node, item)
            sourceDirectory(job, node)
            delete(job, item, plannedSource(job, node))
        } else change { item.snapshot = item.snapshot.copy(state = ItemState.COMPLETED) }
    }

    private suspend fun checkDestinationDirectory(job: WorkJob, node: PlannedNode, item: WorkItem) {
        val binding = createdBinding(item); validateBinding(binding)
        validateFinalDirectory(item)
        val expected = HashMap<Location, ObjectEvidence>()
        for (child in job.plan!!.nodes.filter { it.parent == node.index }) {
            val work = job.items[child.index]
            if (work.snapshot.state == ItemState.SKIPPED) continue
            val observed = work.finalDirectory ?: work.result ?: work.snapshot.checkpoint?.publishedObject
                ?: reject(FailureCode.AMBIGUOUS_OUTCOME, "Planned child has no confirmed destination")
            expected[observed.location] = observed.evidence
            if (work.snapshot.checkpoint?.publishedObject != null && work.stageCleanup != StageCleanupState.DONE)
                reject(FailureCode.AMBIGUOUS_OUTCOME, "Child publication still has unknown/unfinished owned-stage cleanup")
            if (work.abandoned.isNotEmpty()) reject(FailureCode.UNSUPPORTED, "Abandoned stages prevent exact directory namespace acceptance")
        }
        val seen = HashSet<Location>()
        backend(binding.parent.location).list(binding.parent.location) { event -> when (event) {
            is ListingEvent.Incomplete -> throw Rejected(event.failure)
            is ListingEvent.Entries -> for (entry in event.entries) {
                running(job)
                val fact = expected[entry.location] ?: reject(FailureCode.CHANGED, "Unplanned destination child; directory retained", entry.location)
                if (!seen.add(entry.location)) reject(FailureCode.CHANGED, "Duplicate destination child", entry.location)
                strong(entry.evidence, fact, entry.location)
            }
            else -> Unit
        } }.value()
        // Only exact planned user children are accepted. No .partial/retained alias whitelist.
        // Historical completed work is never retroactively adopted or cleaned by pathname.
        if (expected.keys.any { it !in seen }) reject(FailureCode.CHANGED, "Completed destination child disappeared")
        validateBinding(binding)
        validateFinalDirectory(item)
    }

    private fun freezeRequest(request: OperationRequest, capturedPolicy: JobPolicy = policy): OperationRequest {
        fun binding(value: DirectoryBinding?) = value?.copy(descendants = value.descendants.toList())
        fun sources(values: List<SourceObject>): List<SourceObject> {
            if (values.size > capturedPolicy.recursiveLimits.maxItems) reject(FailureCode.INVALID_INPUT, "Request item budget exhausted")
            return values.toList()
        }
        return when (request) {
            is OperationRequest.Copy -> request.copy(sources = sources(request.sources), expectedDestinationDirectory = binding(request.expectedDestinationDirectory))
            is OperationRequest.Move -> request.copy(sources = sources(request.sources), expectedDestinationDirectory = binding(request.expectedDestinationDirectory))
            is OperationRequest.Checksum -> request.copy(sources = sources(request.sources))
            is OperationRequest.Create -> request.copy(expectedParent = binding(request.expectedParent))
            is OperationRequest.CreateLink -> request.copy(expectedParent = binding(request.expectedParent))
            is OperationRequest.Rename -> request.copy(expectedParent = binding(request.expectedParent))
            is OperationRequest.Delete -> request.copy(consent = request.consent.copy(sources = sources(request.consent.sources), recursiveScope = request.consent.recursiveScope?.let(::sources)))
            else -> request
        }
    }

    private suspend fun validateFinalDirectory(item: WorkItem) {
        val final = item.finalDirectory ?: return
        val metadata = item.finalDirectoryMetadata ?: reject(FailureCode.AMBIGUOUS_OUTCOME, "Final directory metadata acknowledgement is missing")
        val actual = backend(final.location).inspect(final.location).value()
        strong(actual.evidence, final.evidence, final.location)
        if (actual.metadata.type.valueOrNull() != EntryType.DIRECTORY || actual.metadata.mode != metadata.mode ||
            actual.metadata.modified != metadata.modified || actual.metadata.owner != metadata.owner || actual.metadata.group != metadata.group)
            reject(FailureCode.CHANGED, "Directory metadata changed after final sync; source retained", final.location)
    }

}
