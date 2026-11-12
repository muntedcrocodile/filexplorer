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
    private val draftFactory: suspend (Path, (DraftStoreOpening) -> Unit) -> FileDraftStore = { path, retain -> FileDraftStore.open(path, retain) }) : RuntimeAssembler {
    override val jobCustody = ApplicationJobCustody()
    override val ioCustody = ApplicationIoCustody()
    private val draftOpeningLock = Any()
    @Volatile private var draftOpening: DraftStoreOpening? = null
    @Volatile private var rootOpening: RuntimeRootOpening? = null
    override val editorOpeningSnapshot: EditorOpeningSnapshot? get() = draftOpening?.snapshot()
    override val rootOpeningSnapshot: RuntimeRootOpeningSnapshot? get() = rootOpening?.snapshot()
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
            val app = context.applicationContext
            return RuntimeAssembly({ app.noBackupFilesDir.toPath().resolve("runtime-v1") },
                { listOf(LocalStorageBackend(), DocumentStorageBackend(app.contentResolver)) }, { directory ->
                    val file = directory.resolve("jobs.sqlite")
                    val ownerExisted = Files.exists(directory.resolve("jobs.sqlite.owner"), LinkOption.NOFOLLOW_LINKS)
                    val fileExisted = Files.exists(file, LinkOption.NOFOLLOW_LINKS)
                    require(!ownerExisted || fileExisted) { "Existing SQLite journal missing" }
                    val opened = SQLiteJobJournal(file.toFile())
                    try { if (ownerExisted || fileExisted) require(opened.load() != null); opened }
                    catch (failure: Throwable) { opened.close(); throw failure }
                }, terminals = ApplicationTerminals.get(app))
        }
    }
    override suspend fun assemble(configuration: RuntimeConfiguration): ApplicationRuntime {
        var opened: ApplicationRuntime? = null
        try {
            return withContext(Dispatchers.IO) {
                val owned = ResourceStack(beforeClose)
                try {
                    requireReleasedDraftOpening() // Before a new global root/factory can have effects.
                    requireReleasedRootOpening()
                    val ioLease = ioCustody.reserve().value()
                    owned.add("backend-io") { ioCustody.releaseIfEmpty(ioLease).value() }
                    val private = PrivateRuntimeRoot.open(root) { opening ->
                        requireReleasedRootOpening()
                        rootOpening = opening
                        owned.add("root-opening") { opening.close() }
                    }
                    owned.add("root") { private.close() }
                    owned.remove("root-opening")
                    checkpoint("root")
                    val connectionStore = when (val result = Connections.open(private.directory("connections"), keys)) {
                        is ConnectionResult.Success -> result.value
                        is ConnectionResult.Failed -> error("Connection state unavailable")
                    }
                    owned.add("connections") { connectionStore.close() }; checkpoint("connections")
                    val remotes = RuntimeRemotes(connectionStore)
                    owned.add("remotes") { remotes.shutdown() }
                    val actualBackends = backends() + remotes.backends
                    ioCustody.capture(ioLease, actualBackends)
                    val registry = BackendRegistry(actualBackends)
                    val jobs = AttachedJobs(configuration.jobs)
                    val files = BackendFileWorkspace(registry, jobs)
                    val drafts = draftFactory(private.directory("drafts")) { opening ->
                        captureDraftOpening(opening) // Actual holder before draft constructor IO.
                        owned.add("drafts-opening") {
                            if (opening.closeAndJoin() !is Outcome.Success) throw RuntimeUnavailable()
                        }
                    }
                    owned.add("drafts") { drafts.close() }
                    owned.remove("drafts-opening") // Completed-store closer is registered first.
                    val editor = EditorService(files, drafts, configuration.editor)
                    owned.remove("drafts"); owned.add("editor") { editor.close() }; checkpoint("editor")
                    val ids = editor.drafts().value(); require(ids.size <= 256)
                    for (id in ids) editor.snapshot(id).value() // validate existing private state, never user content or a save
                    val store = FileWorkspaceStore(private.directory("workspace")); owned.add("workspace-store") { store.close() }
                    val workspace = WorkspaceController.open(files, store, configuration.workspace, terminal = terminals?.driver).value()
                    owned.remove("workspace-store"); owned.add("workspace") { workspace.shutdown() }; checkpoint("workspace")
                    val archives = RuntimeArchives(files, private.directory("archives"), configuration.archives, admissionFault, configuration.jobs)
                    owned.add("archives") { archives.shutdown() }; checkpoint("archives")
                    val lease = jobCustody.reserve().value()
                    var durable: OwnedJobJournal? = null
                    // Reserve cleanup BEFORE journal construction/factory recovery can have effects.
                    owned.add("jobs") {
                        val result = if (jobCustody.captured(lease)) jobCustody.quiesce(lease)
                            else jobCustody.finishUnopened(lease) { durable?.close() }
                        if (result is Outcome.Failed && !jobCustody.knownClosed(lease)) throw RuntimeUnavailable()
                    }
                    durable = OwnedJobJournal(journal(private.directory("jobs")))
                    val engine = DurableJobEngine.open(registry, durable, configuration.jobs) { jobCustody.capture(lease, it) }
                    jobs.attach(engine); checkpoint("jobs")
                    jobCustody.activate(lease)
                    jobCustody.ready(lease).value()
                    val operations = dev.muntedcrocodile.filexplorer.operations.ApplicationOperations(jobCustody, lease, files, configuration.jobs)
                    owned.add("operations") { operations.shutdown() }
                    ApplicationRuntime(RuntimeServices(files, workspace, editor, SearchService(files), archives, connectionStore, configuration.jobs, jobs::policy, terminals, remotes, jobCustody, lease, operations)) { owned.close() }
                        .also { opened = it }
                } catch (failure: Throwable) {
                    withContext(NonCancellable) {
                        try { owned.close() } catch (_: Throwable) { retainCleanupFailure(failure, owned) }
                    }
                    throw failure
                }
            }
        } catch (failure: Throwable) {
            // Covers a completed assembly discarded during return dispatch. Ownership has not yet
            // transferred to the Application owner, so the entire runtime must be quiesced here.
            withContext(NonCancellable + Dispatchers.IO) {
                try { opened?.shutdown() } catch (_: Throwable) { retainCleanupFailure(failure, opened!!) }
            }
            throw failure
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
        val order = listOf("operations", "workspace", "workspace-store", "editor", "drafts", "drafts-opening", "jobs", "archives", "remotes", "backend-io", "connections", "journal", "root", "root-opening")
        for (name in order) {
            val close = closers[name] ?: continue
            if (name in setOf("root", "root-opening") && failed) continue // retain global exclusion if some ownership is uncertain
            try { beforeClose(name); close(); closers.remove(name) } catch (_: Throwable) { failed = true }
        }
        if (failed) throw RuntimeUnavailable()
    }
}

private fun retainCleanupFailure(primary: Throwable, ownership: Any): Nothing {
    val retained = RetainedRuntimeFailure(ownership)
    if (primary is CancellationException) { primary.addSuppressed(retained); throw primary }
    throw retained
}
