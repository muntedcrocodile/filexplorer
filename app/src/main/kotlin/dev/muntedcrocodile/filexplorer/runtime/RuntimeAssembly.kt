package dev.muntedcrocodile.filexplorer.runtime

import android.content.Context
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.editor.*
import dev.muntedcrocodile.filexplorer.search.SearchService
import dev.muntedcrocodile.filexplorer.workspace.*
import dev.muntedcrocodile.filexplorer.connections.*
import kotlinx.coroutines.*
import java.nio.file.*

/** Internal injection is for host stores/backends only, never a production SQLite or keystore fallback. */
internal class RuntimeAssembly(private val root: () -> Path, private val backends: () -> List<StorageBackend>,
    private val journal: (Path) -> JobJournal, private val keys: CredentialKeys = AndroidKeyStoreKeys(),
    private val checkpoint: suspend (String) -> Unit = {}, private val admissionFault: (String) -> Unit = {},
    private val beforeClose: suspend (String) -> Unit = {}, override val terminals: ApplicationTerminals? = null,
    private val draftFactory: suspend (Path, (DraftStoreOpening) -> Unit) -> FileDraftStore = { path, retain -> FileDraftStore.open(path, retain) },
    private val connectionFactory: suspend (ConnectionsOwner, Path, CredentialKeys) -> ConnectionsOwnedOpen = { owner, path, keys -> owner.open(path, keys) },
    override val infrastructure: ApplicationInfrastructure? = null,
    private val privateJournal: ((PrivateIoMember, (OwnedFileJobJournalOpening) -> Unit) -> OwnedFileJobJournal)? = null,
    private val privateWorkspace: ((PrivateIoMember,(GateWorkspaceOpening)->Unit)->GateWorkspaceStore)?=null,
    private val residentManagedJobs:Boolean=false) : RuntimeAssembler {
    override val jobCustody = ApplicationJobCustody()
    override val ioCustody = ApplicationIoCustody()
    private val draftOpeningLock = Any()
    @Volatile private var draftOpening: DraftStoreOpening? = null
    @Volatile private var rootOpening: RuntimeRootOpening? = null
    @Volatile private var jobJournalOpening: OwnedFileJobJournalOpening? = null
    @Volatile private var workspaceOpening:GateWorkspaceOpening?=null
    override val workspaceOpeningSnapshot:GateWorkspaceOpeningSnapshot? get()=if(residentManagedJobs)infrastructure?.residentWorkspace?.snapshot()else workspaceOpening?.snapshot()
    @Volatile private var migrationProbe: PrivateIoProbeOpening? = null
    override val jobJournalOpeningSnapshot: OwnedFileJournalFacts? get() = if(residentManagedJobs)infrastructure?.residentJobs?.openingSnapshot()else jobJournalOpening?.snapshot()
    @Volatile private var connectionsOpening: Pair<String, ConnectionsOwner>? = null
    @Volatile override var retainedCleanupOwnership: Any? = null
        private set
    override val privateDraftOpeningSnapshot:GateDraftOpeningSnapshot? get()=if(residentManagedJobs)infrastructure?.residentDrafts?.snapshot()else null
    override val editorOpeningSnapshot: EditorOpeningSnapshot? get() = draftOpening?.snapshot()
    override val rootOpeningSnapshot: RuntimeRootOpeningSnapshot? get() = infrastructure?.snapshot()?.root ?: rootOpening?.snapshot()
    override val connectionsOpeningSnapshot: RuntimeConnectionsOpeningSnapshot? get() = infrastructure?.snapshot()?.connections ?: connectionsOpening?.let { RuntimeConnectionsOpeningSnapshot(it.first, it.second.inspect()) }
    private fun requireReleasedRootOpening() {
        if (rootOpening?.snapshot()?.state?.let { it != RuntimeRootOpeningState.CLOSED } == true) throw RuntimeUnavailable()
    }
    private fun requireReleasedDraftOpening() = synchronized(draftOpeningLock) {
        if (draftOpening?.snapshot()?.state?.let { it != EditorOpeningState.CLOSED } == true) throw RuntimeUnavailable()
    }
    private fun captureDraftOpening(actual: DraftStoreOpening) = synchronized(draftOpeningLock) {
        requireReleasedDraftOpening()
        draftOpening = actual
    }
    companion object {
        fun android(context: Context): RuntimeAssembly {
            val app = context as? android.app.Application ?: throw RuntimeUnavailable()
            val privateContext = ApplicationPrivateContext.capture(app) // pure actual Application capture
            return RuntimeAssembly({ privateContext.originalNoBackupPath().resolve("runtime-v1") },
                { listOf(LocalStorageBackend(), DocumentStorageBackend(app.contentResolver)) }, {
                    throw RuntimeUnavailable() // Android never falls back to a plain-FD/SQLite factory.
                }, terminals = ApplicationTerminals.get(app), infrastructure = ApplicationInfrastructure(
                    { privateContext.originalNoBackupPath().resolve("runtime-v1") }, AndroidKeyStoreKeys(),
                    androidContext = privateContext), privateJournal = OwnedFileJobJournal::open, privateWorkspace=GateWorkspaceStore::open,residentManagedJobs=true)
        }
    }
    override suspend fun assemble(configuration: RuntimeConfiguration): ApplicationRuntime {
        var opened: ApplicationRuntime? = null
        try {
            return withContext(Dispatchers.IO) {
                val owned = ResourceStack(beforeClose)
                try {
                    if(!residentManagedJobs)requireReleasedDraftOpening() // Before a new global root/factory can have effects.
                    if(!residentManagedJobs)requireReleasedJobJournalOpening()
                    if(!residentManagedJobs)requireReleasedWorkspaceOpening()
                    if (infrastructure == null) requireReleasedRootOpening()
                    if (retainedCleanupOwnership != null) throw RuntimeUnavailable()
                    if (infrastructure == null && connectionsOpening?.second?.inspect()?.isNotEmpty() == true) throw RuntimeUnavailable()
                    val ioLease = ioCustody.reserve().value()
                    owned.add("backend-io") { ioCustody.releaseIfEmpty(ioLease).value() }
                    val infrastructureBorrow = infrastructure?.borrow { actual ->
                        owned.add("infrastructure") { infrastructure.release(actual) }
                    }
                    val resources = if (infrastructureBorrow != null) {
                        Triple(infrastructureBorrow.root, infrastructureBorrow.connections, infrastructureBorrow.remotes)
                    } else {
                        val private = PrivateRuntimeRoot.open(root) { opening ->
                            requireReleasedRootOpening()
                            rootOpening = opening
                            owned.add("root-opening") { opening.close() }
                        }
                        owned.add("root") { private.close() }
                        owned.remove("root-opening")
                        checkpoint("root")
                        val connectionOwner = ConnectionsOwner()
                        connectionsOpening = java.util.UUID.randomUUID().toString() to connectionOwner
                        var connectionLease: ConnectionServiceLease? = null
                        val closeConnections:suspend()->Unit = {
                            val actual = connectionLease
                            if (actual == null) {
                                // No scalar lease was delivered. The SAME pre-IO owner still knows
                                // whether a partial/late service or native resource remains held.
                                if (connectionOwner.inspect().isNotEmpty()) throw RuntimeUnavailable()
                            } else when (connectionOwner.release(actual)) {
                                ConnectionServiceRelease.ReleasedService -> connectionLease = null
                                ConnectionServiceRelease.ReleasedReference -> {
                                    connectionLease = null
                                    throw RuntimeUnavailable() // Other actual service ownership remains.
                                }
                                is ConnectionServiceRelease.HeldReferences,
                                is ConnectionServiceRelease.HeldUnconfirmed -> throw RuntimeUnavailable()
                            }
                        }
                        owned.add("connections-opening", closeConnections) // BEFORE child-directory/factory IO.
                        val connectionStore = when (val result = connectionFactory(connectionOwner, private.directory("connections"), keys)) {
                            is ConnectionsOwnedOpen.Ready -> { connectionLease = result.lease; result.service }
                            is ConnectionsOwnedOpen.Held, is ConnectionsOwnedOpen.Refused -> throw RuntimeUnavailable()
                        }
                        owned.add("connections", closeConnections)
                        owned.remove("connections-opening") // Completed closer registered BEFORE transfer.
                        checkpoint("connections")
                        val remotes = RuntimeRemotes(connectionStore)
                        owned.add("remotes") { remotes.shutdown() }
                        Triple(private, connectionStore, remotes)
                    }
                    val (private, connectionStore, remotes) = resources
                    val resident=if(residentManagedJobs)checkNotNull(infrastructure).residentJobs else null
                    if(resident!=null){
                        val original=checkNotNull(infrastructure);val actual=checkNotNull(infrastructureBorrow)
                        val workspaceFactory=checkNotNull(privateWorkspace)
                        original.residentDrafts.preparePrimary(actual)
                        original.residentWorkspace.preparePrimary(actual,workspaceFactory)
                        original.residentArchives.preparePrimary(actual)
                        checkpoint("native-control-primaries") // Outside owner monitors, BEFORE any resident Engine/NativeSession factory.
                        // Revalidate actual live OFDs after the foreign checkpoint; no
                        // phase/list/callback success is a store continuity authority.
                        original.residentDrafts.preparePrimary(actual)
                        original.residentWorkspace.preparePrimary(actual,workspaceFactory)
                        original.residentArchives.preparePrimary(actual)
                    }
                    val generationJobs=resident?.borrow(checkNotNull(infrastructureBorrow),configuration.jobs,jobCustody,
                        {backends().filterNot{it is LocalStorageBackend}}){actual->
                        owned.add("job-generation"){resident.release(actual)}
                    }
                    val actualBackends=resident?.backends()?: (backends()+remotes.backends)
                    ioCustody.capture(ioLease,actualBackends)
                    val registry=resident?.registry()?:BackendRegistry(actualBackends)
                    val attached=if(generationJobs==null)AttachedJobs(configuration.jobs)else null
                    val jobs:JobControlPort=generationJobs?:checkNotNull(attached)
                    val policy:(JobId)->Outcome<JobPolicy> = generationJobs?.let{it::policy}?:checkNotNull(attached)::policy
                    val files = generationJobs?.files?:BackendFileWorkspace(registry, jobs)
                    val drafts:DraftStore = if(residentManagedJobs){
                        checkNotNull(infrastructure).residentDrafts.borrow(checkNotNull(infrastructureBorrow),checkNotNull(generationJobs)){view->
                            owned.add("drafts"){view.close()}
                        }
                    }else draftFactory(private.directory("drafts")) { opening ->
                        captureDraftOpening(opening) // Actual holder before draft constructor IO.
                        owned.add("drafts-opening") {
                            if (opening.closeAndJoin() !is Outcome.Success) throw RuntimeUnavailable()
                        }
                    }
                    if(!residentManagedJobs)owned.add("drafts") { drafts.close() }
                    owned.remove("drafts-opening") // Completed-store closer is registered first.
                    val editor = if(generationJobs!=null)
                        EditorService.withOwnedInputReservations(files,drafts,configuration.editor)
                    else EditorService(files,drafts,configuration.editor) // static legacy construction only; never a refusal fallback
                    owned.remove("drafts"); owned.add("editor") { editor.close() }; checkpoint("editor")
                    val ids = editor.drafts().value(); require(ids.size <= 256)
                    for (id in ids) editor.snapshot(id).value() // validate existing private state, never user content or a save
                    val store:WorkspaceStore = if(residentManagedJobs){
                        checkNotNull(infrastructure).residentWorkspace.borrow(checkNotNull(infrastructureBorrow),checkNotNull(privateWorkspace)){view->
                            owned.add("workspace-store"){view.close()}
                        }
                    }else privateWorkspace?.let{factory->
                        val actualBorrow=checkNotNull(infrastructureBorrow)
                        val selected=checkNotNull(actualBorrow.privateDirectories["workspace"])
                        val actual=factory(selected){opening->
                            if(!residentManagedJobs)requireReleasedWorkspaceOpening();workspaceOpening=opening
                            owned.add("workspace-opening"){if(opening.close() !is Outcome.Success)throw RuntimeUnavailable()}
                        }
                        // Register actual completed closer before any binding validation/callback.
                        owned.add("workspace-store"){actual.close()}
                        checkNotNull(infrastructure).verifyStore(actualBorrow.generation,actual.binding,actual)
                        owned.remove("workspace-opening")
                        actual
                    }?:FileWorkspaceStore(private.directory("workspace")).also{actual->owned.add("workspace-store"){actual.close()}}
                    val workspace = WorkspaceController.open(files, store, configuration.workspace, terminal = terminals?.driver).value()
                    owned.remove("workspace-store"); owned.add("workspace") { workspace.shutdown() }; checkpoint("workspace")
                    val archives = if(residentManagedJobs){
                        val rootOwner=checkNotNull(infrastructure)
                        rootOwner.residentArchives.open(checkNotNull(infrastructureBorrow),checkNotNull(generationJobs),configuration.archives,configuration.jobs){actual->
                            owned.add("archives"){actual.shutdown();rootOwner.residentArchives.retire(actual)}
                        }
                    }else RuntimeArchives(files,private.directory("archives"),configuration.archives,admissionFault,configuration.jobs).also{actual->owned.add("archives"){actual.shutdown()}}
                    checkpoint("archives")
                    val lease:JobCustodyLease
                    if(resident!=null){
                        lease=resident.primaryLease();checkpoint("jobs")
                    }else{
                    lease = jobCustody.reserve().value()
                    var durable: OwnedJobJournal? = null
                    // Reserve cleanup BEFORE journal construction/factory recovery can have effects.
                    owned.add("jobs") {
                        val result = if (jobCustody.captured(lease)) jobCustody.quiesce(lease)
                            else jobCustody.finishUnopened(lease) { durable?.close() }
                        if (result is Outcome.Failed && !jobCustody.knownClosed(lease)) throw RuntimeUnavailable()
                    }
                    val privateFactory = privateJournal
                    if (privateFactory == null) durable = OwnedJobJournal(journal(private.directory("jobs")))
                    else {
                        val activeBorrow = checkNotNull(infrastructureBorrow)
                        val member = checkNotNull(activeBorrow.privateDirectories["jobs"])
                        refuseUnimportedSQLite(member, owned)
                        val actual = privateFactory(member) { opening ->
                            if(!residentManagedJobs)requireReleasedJobJournalOpening()
                            jobJournalOpening = opening // SAME partial store BEFORE any journal IO.
                            owned.add("job-journal-opening") {
                                if (opening.closeAndJoin() !is Outcome.Success) throw RuntimeUnavailable()
                            }
                        }
                        checkNotNull(infrastructure).verifyStore(activeBorrow.generation, actual.binding, actual)
                        durable = OwnedJobJournal(actual) // completed closer is already registered in jobs.
                        owned.remove("job-journal-opening")
                    }
                    val engine = DurableJobEngine.open(registry, durable, configuration.jobs) { jobCustody.capture(lease, it) }
                    checkNotNull(attached).attach(engine); checkpoint("jobs")
                    jobCustody.activate(lease)
                    jobCustody.ready(lease).value()
                    }
                    val operations = dev.muntedcrocodile.filexplorer.operations.ApplicationOperations(jobCustody, lease, files, configuration.jobs)
                    owned.add("operations") { operations.shutdown() }
                    ApplicationRuntime(RuntimeServices(files, workspace, editor, SearchService(files), archives, connectionStore, configuration.jobs, policy, terminals, remotes, jobCustody, lease, operations)) { owned.close() }
                        .also { opened = it }
                } catch (failure: Throwable) {
                    withContext(NonCancellable) {
                        try { owned.close() } catch (_: Throwable) {
                            retainedCleanupOwnership = owned // Independent of cancellable exception delivery.
                            retainCleanupFailure(failure, owned)
                        }
                    }
                    throw failure
                }
            }
        } catch (failure: Throwable) {
            // Covers a completed assembly discarded during return dispatch. Ownership has not yet
            // transferred to the Application owner, so the entire runtime must be quiesced here.
            withContext(NonCancellable + Dispatchers.IO) {
                try { opened?.shutdown() } catch (_: Throwable) {
                    retainedCleanupOwnership = opened
                    retainCleanupFailure(failure, opened!!)
                }
            }
            throw failure
        }
    }
    /** Concrete actual original custody is retained intentionally by the resident engine.
     * This never excuses held file-generation tasks, IO or failed partial initialization. */
    internal fun permitsResidentReopen()=residentManagedJobs&&infrastructure?.let{
        it.permitsBorrow()&&it.residentJobs.reopenReady(jobCustody)&&it.residentWorkspace.reopenReady()&&it.residentDrafts.reopenReady()&&it.residentArchives.reopenReady()
    }==true
    private fun requireReleasedWorkspaceOpening(){
        if(workspaceOpening?.snapshot()?.phase?.let{it!="CLOSED"}==true)throw RuntimeUnavailable()
    }
    private fun requireReleasedJobJournalOpening() {
        if(jobJournalOpening?.snapshot()?.phase?.let{it!=OwnedFileJournalPhase.CLOSED}==true)throw RuntimeUnavailable()
    }
    /** Explicit legacy import is a separate same-capsule maintenance operation. Never
     * initialize an empty new journal alongside unreconciled SQLite/history. */
    private fun refuseUnimportedSQLite(member:PrivateIoMember,owned:ResourceStack) {
        check(migrationProbe==null)
        for(name in listOf("jobs.sqlite","jobs.sqlite.owner","jobs.sqlite-wal","jobs.sqlite-shm","jobs.sqlite-journal")){
            val present=member.probe(name){actual->
                check(migrationProbe==null);migrationProbe=actual
                owned.add("jobs-migration-probe"){
                    if(actual.closeAndJoin() !is Outcome.Success)throw RuntimeUnavailable()
                    if(migrationProbe===actual)migrationProbe=null
                }
            }
            // Native probe returns only after actual close success, never isClosed.
            owned.remove("jobs-migration-probe");migrationProbe=null
            if(present !is PrivateIoProbe.Missing)throw RuntimeUnavailable()
        }
    }
    private fun <T> Outcome<T>.value(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error("Private runtime store unavailable") }
}

private class AttachedJobs(private val configured: JobPolicy) : JobControlPort {
    private val observed = java.util.concurrent.ConcurrentHashMap<JobId, JobPolicy>()
    fun policy(id: JobId): Outcome<JobPolicy> = observed[id]?.let { Outcome.Success(it) } ?: Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Restored job policy is journal-owned; not exposed by this facade"))
    @Volatile private var engine: DurableJobEngine? = null
    fun attach(value: DurableJobEngine) { check(engine == null); engine = value }
    override suspend fun submit(request: OperationRequest): Outcome<JobId> {
        val result = engine?.submit(request) ?: unavailable()
        if (result is Outcome.Success) observed[result.value] = configured
        return result
    }
    override suspend fun observe(id: JobId, emit: suspend (JobSnapshot) -> Unit) = engine?.observe(id, emit) ?: unavailable()
    override suspend fun jobs() = engine?.jobs() ?: unavailable()
    override suspend fun control(id: JobId, control: JobControl) = engine?.control(id, control) ?: unavailable()
    private fun unavailable() = Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Durable runtime port is not attached"))
}
/** Internal cleanup seam also permits host tests to inspect retained ownership after failure. */
internal class ResourceStack(private val beforeClose: suspend (String) -> Unit = {}) {
    private val closers = linkedMapOf<String, suspend () -> Unit>()
    fun add(name: String, close: suspend () -> Unit) { check(closers.put(name, close) == null) }
    fun remove(name: String) { closers.remove(name) }
    suspend fun close() {
        var failed = false
        var primary:Throwable?=null
        val order = listOf("operations", "workspace", "workspace-store", "workspace-opening", "editor", "drafts", "drafts-opening", "jobs", "job-journal-opening", "jobs-migration-probe", "archives", "job-generation", "remotes", "backend-io", "connections", "connections-opening", "journal", "root", "root-opening", "infrastructure")
        for (name in order) {
            val close = closers[name] ?: continue
            if (name in setOf("root", "root-opening", "infrastructure") && failed) continue // retain global exclusion if some ownership is uncertain
            try { beforeClose(name); close(); closers.remove(name) } catch (failure: Throwable) { failed = true;if(primary==null)primary=failure }
        }
        if (failed) throw RuntimeUnavailable().also{it.initCause(primary)}
    }
}

private fun retainCleanupFailure(primary: Throwable, ownership: Any): Nothing {
    val retained = RetainedRuntimeFailure(ownership)
    if (primary is CancellationException) { primary.addSuppressed(retained); throw primary }
    retained.initCause(primary) // Keep the original private failure; user-facing error stays sanitized.
    throw retained
}
