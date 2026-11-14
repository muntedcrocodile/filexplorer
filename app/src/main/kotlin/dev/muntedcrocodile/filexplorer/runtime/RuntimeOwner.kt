package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.remote.hasRemoteRetirementDependencyOnCurrentThread
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import dev.muntedcrocodile.filexplorer.jobs.JobPolicy
import dev.muntedcrocodile.filexplorer.jobs.OwnedFileJournalFacts
import dev.muntedcrocodile.filexplorer.jobs.OwnedFileJournalPhase
import dev.muntedcrocodile.filexplorer.editor.*
import dev.muntedcrocodile.filexplorer.search.SearchService
import dev.muntedcrocodile.filexplorer.connections.Connections
import dev.muntedcrocodile.filexplorer.connections.ConnectionsOpeningFacts
import dev.muntedcrocodile.filexplorer.archives.ArchiveLimits
import dev.muntedcrocodile.filexplorer.archives.hasArchiveRetirementDependencyOnCurrentThread
import dev.muntedcrocodile.filexplorer.terminal.hasTerminalRetirementDependencyOnCurrentThread
import dev.muntedcrocodile.filexplorer.workspace.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Original runtime task's outer-owner denial marker. Normal in-service resource
 * disposal remains permitted; this private marker concerns Application/root shutdown.
 * Independent tasks receive no caller Job or positive service capability. */
private class RuntimeServiceOperation:ThreadContextElement<RuntimeServiceOperation?>,
    AbstractCoroutineContextElement(Key) {
    companion object Key:CoroutineContext.Key<RuntimeServiceOperation>{
        private val current=ThreadLocal<RuntimeServiceOperation?>()
        fun onThread()=current.get()
    }
    override fun updateThreadContext(context:CoroutineContext)=current.get().also{current.set(this)}
    override fun restoreThreadContext(context:CoroutineContext,oldState:RuntimeServiceOperation?){current.set(oldState)}
}
internal suspend fun runtimeRetirementDependency():Boolean =
    currentCoroutineContext().negativeRetirementContext()!=EmptyCoroutineContext||currentCoroutineContext()[RuntimeServiceOperation]!=null||
        RuntimeServiceOperation.onThread()!=null||hasGateInputRetirementDependencyOnCurrentThread()||ResidentRecoveryOperation.onThread()!=null||ApplicationHelperOperation.onThread()!=null||hasRemoteRetirementDependencyOnCurrentThread()||hasArchiveRetirementDependencyOnCurrentThread()||hasTerminalRetirementDependencyOnCurrentThread()

/** Configuration applies to NEW submissions. Existing journaled job guarantees never change. */
data class RuntimeConfiguration(val jobs: JobPolicy = JobPolicy(), val editor: EditorLimits = EditorLimits(),
    val workspace: WorkspaceLimits = WorkspaceLimits(), val archives: ArchiveLimits = ArchiveLimits())
enum class RuntimePhase { CLOSED, OPENING, OPEN, STOPPING, FAILED }
data class RuntimeStatus(val phase: RuntimePhase, val configuration: RuntimeConfiguration? = null, val failure: Failure? = null)
class RuntimeUnavailable : IllegalStateException("Application runtime is unavailable")
/** Exact private early refusal; no shutdown effect has begun. Never generic close recovery. */
private class RuntimeGenerationHeld(val original:ApplicationRuntime,val refusal:Failure):IllegalStateException("Original editor preparation requires attention")

/** Borrow services only inside ApplicationRuntime.withServices. Do not retain raw services/readers
 * beyond that operation; readers still require use/close. The optional terminal facade has
 * independent Application custody; no genuine remote terminal route is supplied. */
class RuntimeServices internal constructor(val files: FileWorkspace, val workspace: WorkspaceController,
    val editor: EditorService, val search: SearchService, val archives: RuntimeArchives, val connections: Connections, val newJobPolicy: JobPolicy,
    private val knownPolicy: (JobId) -> Outcome<JobPolicy>, val terminals: ApplicationTerminals? = null, val remotes: RuntimeRemotes? = null,
    val jobCustody: ApplicationJobCustody? = null, internal val custodyLease: JobCustodyLease? = null,
    val operations: dev.muntedcrocodile.filexplorer.operations.ApplicationOperations? = null) {
    /** Only actual IDs observed at admission in this runtime have a known policy here. Never
     * relabel restored jobs with the current default: their guarantee remains journal-owned. */
    fun submittedPolicy(id: JobId): Outcome<JobPolicy> = knownPolicy(id)
    val terminal: TerminalAvailability = TerminalAvailability.Unavailable(ShellUnavailableReason.INTEGRATION_UNAVAILABLE, "Enable an actual local shell explicitly; availability belongs to the confirmed tab")
    val remoteBackends: CapabilitySupport get() = remotes?.availability ?: CapabilitySupport.Unavailable("Explicit remote routing unavailable")
}
internal class RetainedRuntimeFailure(val ownership: Any) : IllegalStateException("Runtime cleanup retained uncertain ownership")
/** Coroutine stack recovery may wrap the cancellation while preserving it as cause. */
internal fun retainedOwnership(failure: Throwable): RetainedRuntimeFailure? {
    var current: Throwable? = failure
    repeat(16) {
        val value = current ?: return null
        if (value is RetainedRuntimeFailure) return value
        value.suppressed.filterIsInstance<RetainedRuntimeFailure>().firstOrNull()?.let { return it }
        current = value.cause?.takeUnless { it === value }
    }
    return null
}
/** Pure facts from one actual Application assembly generation; IDs grant no store authority. */
class RuntimeConnectionsOpeningSnapshot(val generation:String,openings:List<ConnectionsOpeningFacts>) {
    val openings:List<ConnectionsOpeningFacts> = java.util.Collections.unmodifiableList(ArrayList(openings))
}
internal fun interface RuntimeAssembler {
    val terminals: ApplicationTerminals? get() = null
    val infrastructure: ApplicationInfrastructure? get() = null
    val jobCustody: ApplicationJobCustody? get() = null
    val ioCustody: ApplicationIoCustody? get() = null
    val editorOpeningSnapshot: EditorOpeningSnapshot? get() = null
    val privateDraftOpeningSnapshot:GateDraftOpeningSnapshot? get()=null
    val jobJournalOpeningSnapshot: OwnedFileJournalFacts? get() = null
    val workspaceOpeningSnapshot:GateWorkspaceOpeningSnapshot? get()=null
    val rootOpeningSnapshot: RuntimeRootOpeningSnapshot? get() = null
    val connectionsOpeningSnapshot: RuntimeConnectionsOpeningSnapshot? get() = null
    val retainedCleanupOwnership: Any? get() = null
    suspend fun assemble(configuration: RuntimeConfiguration): ApplicationRuntime
}

/** One owner per Application, independent of Activity collectors. Opening is explicitly requested:
 * constructing this object starts no store, listing, command, download, client or job. */
class ApplicationRuntimeOwner internal constructor(private val assembler: RuntimeAssembler) {
    val terminals: ApplicationTerminals? get() = assembler.terminals
    private val mutex = Mutex()
    private val mutable = MutableStateFlow(RuntimeStatus(RuntimePhase.CLOSED))
    val state: StateFlow<RuntimeStatus> = mutable.asStateFlow()
    @Volatile private var current: ApplicationRuntime? = null
    private var retainedFailure: Throwable? = null
    private var custodyOnlyFailure = false
    /** Available even after poison, cancelled opening, closed services or failed shutdown. */
    suspend fun inspectJobCustody(limit: Int = 128): Outcome<ApplicationJobInspection> =
        assembler.jobCustody?.inspect(limit) ?: Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Job custody integration unavailable"))
    fun inspectOwnedIo(limit: Int = 128): Outcome<ApplicationIoInspection> =
        assembler.ioCustody?.inspect(limit) ?: Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Backend IO custody integration unavailable"))
    /** Actual original factory facts remain accessible after failed assembly or shutdown.
     * No private path, close/retry capability or reconstructed store is exposed. */
    fun inspectEditorOpening(): EditorOpeningSnapshot? = assembler.editorOpeningSnapshot
    fun inspectPrivateDraftOpening():GateDraftOpeningSnapshot?=assembler.privateDraftOpeningSnapshot
    fun inspectRootOpening(): RuntimeRootOpeningSnapshot? = assembler.rootOpeningSnapshot
    fun inspectConnectionsOpening(): RuntimeConnectionsOpeningSnapshot? = assembler.connectionsOpeningSnapshot
    fun inspectInfrastructure(): InfrastructureSnapshot? = assembler.infrastructure?.snapshot()
    fun inspectNativeArchiveTree():dev.muntedcrocodile.filexplorer.archives.ArchiveTreeCustodySnapshot?=assembler.infrastructure?.residentJobs?.treeSnapshot()
    fun inspectArchiveRecoveryInputs(limit:Int=64):Outcome<List<ArchiveRecoveryInputFacts>> =
        assembler.infrastructure?.residentJobs?.archiveInputs?.inspect(limit)
            ?:Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original archive recovery ownership unavailable"))
    fun inspectRetainedArchiveTrees():List<ArchiveTreeRuntimeFacts> = assembler.infrastructure?.residentJobs?.archiveTreeInputs?.facts()?:emptyList()
    suspend fun reviewRetainedArchiveTree(id:String):Outcome<ArchiveTreeDiscardReview> =
        assembler.infrastructure?.residentJobs?.archiveTreeInputs?.reviewOriginal(id)?:Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original retained tree owner unavailable"))
    suspend fun closeRetainedArchiveTreeReview(id:String,review:ArchiveTreeDiscardReview):Outcome<Unit> =
        assembler.infrastructure?.residentJobs?.archiveTreeInputs?.closeOriginalReview(id,review)?:Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original retained tree owner unavailable"))
    suspend fun discardRetainedArchiveTree(id:String,review:ArchiveTreeDiscardReview,choice:dev.muntedcrocodile.filexplorer.jobs.ManagedTreeDiscardChoice):Outcome<dev.muntedcrocodile.filexplorer.jobs.ManagedTreeDiscardReceipt> =
        assembler.infrastructure?.residentJobs?.archiveTreeInputs?.discardOriginal(id,review,choice)?:Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original retained tree owner unavailable"))
    fun inspectArchiveAdmissionOpening():GateArchiveAdmissionFacts?=assembler.infrastructure?.residentArchives?.snapshot()
    fun inspectNativeArchives(limit:Int=100):Outcome<List<NativeArchiveRuntimeFacts>> {
        if(limit !in 1..1000)return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Invalid archive inspection limit"))
        val owner=assembler.infrastructure?:return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Native archive ownership unavailable"))
        return Outcome.Success(java.util.Collections.unmodifiableList(owner.residentArchives.inspectActors().map{it.nativeFacts(limit)}))
    }
    fun inspectTerminalPrivateStores():dev.muntedcrocodile.filexplorer.terminal.TerminalPrivateStoreFacts?=assembler.infrastructure?.terminalOpeningSnapshot()
    fun inspectHelperJournalOpening():dev.muntedcrocodile.filexplorer.terminal.ssh.HelperMemberJournalFacts?=assembler.infrastructure?.helperOpeningSnapshot()
    fun inspectPrivateContext():ApplicationPrivateContextSnapshot? = assembler.infrastructure?.contextSnapshot()
    fun inspectJobJournalOpening(): OwnedFileJournalFacts? = assembler.jobJournalOpeningSnapshot
    fun inspectWorkspaceOpening():GateWorkspaceOpeningSnapshot?=assembler.workspaceOpeningSnapshot
    suspend fun acknowledgeJobAddressFacts(inspection: ApplicationJobInspection, disposition: AddressFactDisposition): Outcome<JobCustodyDispositionReceipt> =
        assembler.jobCustody?.acknowledgeFacts(inspection, disposition) ?: Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Job custody integration unavailable"))
    /** Metadata/read-only reconciliation from the ORIGINAL retained model, even after services close. */
    fun operationAdmissions(): Outcome<List<dev.muntedcrocodile.filexplorer.operations.OperationAdmission>> =
        current?.operationAdmissions() ?: Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "No original operation model retained"))
    suspend fun reconcileOperationAdmission(attempt: String): Outcome<JobId> =
        current?.reconcileOperationAdmission(attempt) ?: Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "No original operation model retained"))
    /** Borrow only the already-open actual instance. This never opens, reconstructs, changes
     * policy, or binds an old screen/review to a later runtime generation. */
    suspend fun currentRuntime(): Outcome<ApplicationRuntime> = mutex.withLock {
        val actual = current
        if (mutable.value.phase == RuntimePhase.OPEN && actual != null) Outcome.Success(actual)
        else Outcome.Failed(Failure(FailureCode.DISCONNECTED, "Original requested runtime is not open"))
    }
    suspend fun open(configuration: RuntimeConfiguration = RuntimeConfiguration()): Outcome<ApplicationRuntime> = try {
        withContext(Dispatchers.IO) { mutex.withLock {
            if (mutable.value.phase == RuntimePhase.FAILED) return@withLock Outcome.Failed(mutable.value.failure!!)
            current?.let {
                return@withLock if (mutable.value.configuration == configuration) Outcome.Success(it)
                else Outcome.Failed(Failure(FailureCode.CONFLICT, "Shutdown and await the current owner before choosing a new configuration"))
            }
            if (assembler.jobCustody?.holdsOwner() == true && (assembler as? RuntimeAssembly)?.permitsResidentReopen()!=true) return@withLock Outcome.Failed(Failure(FailureCode.CONFLICT, "Prior job owner/address custody is retained"))
            if (assembler.ioCustody?.holdsOwner() == true) return@withLock Outcome.Failed(Failure(FailureCode.CONFLICT, "Prior actual backend IO ownership is retained"))
            if (assembler.jobJournalOpeningSnapshot?.phase?.let { it != OwnedFileJournalPhase.CLOSED } == true && (assembler as? RuntimeAssembly)?.permitsResidentReopen()!=true)
                return@withLock Outcome.Failed(Failure(FailureCode.CONFLICT, "Original private job journal opening remains retained"))
            if(assembler.workspaceOpeningSnapshot?.phase?.let{it!="CLOSED"}==true && (assembler as? RuntimeAssembly)?.permitsResidentReopen()!=true)
                return@withLock Outcome.Failed(Failure(FailureCode.CONFLICT,"Original private workspace opening remains retained"))
            if(assembler.privateDraftOpeningSnapshot?.phase?.let{it!="CLOSED"}==true && (assembler as? RuntimeAssembly)?.permitsResidentReopen()!=true)
                return@withLock Outcome.Failed(Failure(FailureCode.CONFLICT,"Original native draft opening remains retained"))
            if (assembler.editorOpeningSnapshot?.state?.let { it != EditorOpeningState.CLOSED } == true)
                return@withLock Outcome.Failed(Failure(FailureCode.CONFLICT, "Original private draft opening remains retained"))
            if (assembler.rootOpeningSnapshot?.state?.let { it != RuntimeRootOpeningState.CLOSED } == true && assembler.infrastructure?.permitsBorrow() != true)
                return@withLock Outcome.Failed(Failure(FailureCode.CONFLICT, "Original private runtime root remains retained"))
            if (assembler.connectionsOpeningSnapshot?.openings?.isNotEmpty() == true && assembler.infrastructure?.permitsBorrow() != true)
                return@withLock Outcome.Failed(Failure(FailureCode.CONFLICT, "Original Connections opening remains retained"))
            mutable.value = RuntimeStatus(RuntimePhase.OPENING, configuration)
            try {
                val runtime = assembler.assemble(configuration)
                // Synchronous publication transfers ownership to this Application owner. A screen
                // losing return delivery cannot orphan the now-inspectable owned instance.
                current = runtime; mutable.value = RuntimeStatus(RuntimePhase.OPEN, configuration)
                Outcome.Success(runtime)
            } catch (e: CancellationException) {
                if (retainedOwnership(e) != null || assembler.retainedCleanupOwnership != null) {
                    retainedFailure = e
                    mutable.value = RuntimeStatus(RuntimePhase.FAILED, configuration,
                        Failure(FailureCode.IO, "Cancelled runtime opening retained uncertain ownership; replacement refused"))
                } else if (assembler.jobCustody?.holdsOwner() == true && (assembler as? RuntimeAssembly)?.permitsResidentReopen()!=true) {
                    custodyOnlyFailure = true
                    mutable.value = RuntimeStatus(RuntimePhase.FAILED, configuration,
                        Failure(FailureCode.AMBIGUOUS_OUTCOME, "Cancelled opening retained process-only job custody; inspect original owner"))
                } else mutable.value = RuntimeStatus(RuntimePhase.CLOSED)
                throw e
            }
              catch (failureOwner: Throwable) {
                retainedFailure = failureOwner
                val failure = Failure(FailureCode.IO, "Private application runtime could not be opened; state retained")
                mutable.value = RuntimeStatus(RuntimePhase.FAILED, configuration, failure); Outcome.Failed(failure)
            }
        } }
    } catch (e: CancellationException) { throw e }
    suspend fun shutdown(): Outcome<Unit> {
      if(runtimeRetirementDependency())return Outcome.Failed(Failure(FailureCode.CONFLICT,"An active operation cannot shut down its own resource owner"))
      return withContext(NonCancellable + Dispatchers.IO) { mutex.withLock {
        val runtime = current ?: return@withLock if (custodyOnlyFailure && assembler.jobCustody?.holdsOwner() != true) {
            custodyOnlyFailure = false; mutable.value = RuntimeStatus(RuntimePhase.CLOSED); Outcome.Success(Unit)
        } else if (mutable.value.phase == RuntimePhase.FAILED) Outcome.Failed(mutable.value.failure!!) else Outcome.Success(Unit)
        try {
            runtime.shutdown{mutable.value = mutable.value.copy(phase = RuntimePhase.STOPPING)}
            if (assembler.jobCustody?.holdsOwner() == true && (assembler as? RuntimeAssembly)?.permitsResidentReopen()!=true) {
                custodyOnlyFailure = true
                val failure = Failure(FailureCode.AMBIGUOUS_OUTCOME, "Closed runtime retains unaccounted process-only job custody; replacement refused")
                mutable.value = RuntimeStatus(RuntimePhase.FAILED, failure = failure); Outcome.Failed(failure)
            } else {
                custodyOnlyFailure = false; current = null; mutable.value = RuntimeStatus(RuntimePhase.CLOSED); Outcome.Success(Unit)
            }
        } catch (primary:Throwable) {
            if(primary is RuntimeGenerationHeld&&primary.original===runtime){
                // This SAME runtime's exact refusal precedes STOPPING/closed/cancel/resource effects.
                // Keep the original current runtime/service usable for explicit recovery.
                Outcome.Failed(primary.refusal)
            }else{
                val failure = Failure(FailureCode.IO, "Runtime shutdown needs attention; replacement refused")
                mutable.value = RuntimeStatus(RuntimePhase.FAILED, failure = failure); Outcome.Failed(failure)
            }
        }
    } }
    }
}

class ApplicationRuntime internal constructor(private val services: RuntimeServices,
    private val closeResources: suspend () -> Unit) {
    private val operations = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private var closed = false
    private var fullyClosed = false
    private var shutdownFailed = false
    private val shutdownMutex = Mutex()
    /** Caller cancellation cancels and joins this operation; owner shutdown does the same for ALL
     * operations. UI recreation alone does not close the owner or workspace-owned scans/jobs. */
    suspend fun <T> withServices(action: suspend RuntimeServices.() -> T): T {
        currentCoroutineContext().ensureActive()
        val negative=currentCoroutineContext().negativeRetirementContext()
        val task = mutex.withLock {
            if (closed) throw RuntimeUnavailable()
            operations.async(context=negative+RuntimeServiceOperation()) { action(services) }
        }
        try { return task.await() }
        catch (failure: Throwable) { withContext(NonCancellable) { task.cancelAndJoin() }; throw failure }
    }
    internal fun operationAdmissions(): Outcome<List<dev.muntedcrocodile.filexplorer.operations.OperationAdmission>> =
        services.operations?.let { Outcome.Success(it.snapshots()) } ?: Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Operation model unavailable"))
    internal suspend fun reconcileOperationAdmission(attempt: String): Outcome<JobId> =
        services.operations?.reconcile(attempt) ?: Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Operation model unavailable"))
    internal suspend fun shutdown(onStopping:()->Unit={}) {
      if(runtimeRetirementDependency())throw RuntimeUnavailable()
      withContext(NonCancellable + Dispatchers.IO) {
        shutdownMutex.withLock {
            if (shutdownFailed) throw RuntimeUnavailable()
            if (fullyClosed) return@withLock
            when(val fence=services.editor.beginRetirement()){
                is Outcome.Failed->throw RuntimeGenerationHeld(this@ApplicationRuntime,fence.failure)
                is Outcome.Success->Unit // Negative future-ingress fence, not a resource-close proof.
            }
            onStopping()
            mutex.withLock { closed = true; operations.cancel() }
            try {
                operations.coroutineContext[Job]!!.join()
                closeResources(); fullyClosed = true
            } catch (failure: Throwable) { shutdownFailed = true; throw failure }
        }
    }
    }
}
