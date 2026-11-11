package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.runtime.*
import dev.muntedcrocodile.filexplorer.storage.MutationGuarantee
import dev.muntedcrocodile.filexplorer.workspace.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Application-retained actions/snapshots only; no Activity, View, shell, direct content IO or
 * persisted pending command. Rotating/detaching a collector cannot replay an admitted action. */
enum class WorkspacePage { EXPLORE, TERMINAL, JOBS, VIEW }
data class ScreenSnapshot(
    val workspace: WorkspaceSnapshot? = null,
    val rows: Map<TabId, List<ListingRow>> = emptyMap(),
    val opening: DirectoryListing? = null,
    val jobs: List<JobSnapshot> = emptyList(),
    val jobsLoaded: Boolean = false, val jobsFailure: Failure? = null,
    val page: WorkspacePage = WorkspacePage.EXPLORE,
    val terminalSelection: TerminalSelection? = null,
    val busy: Int = 0, val starting: Boolean = false,
    val failure: Failure? = null, val notice: String? = null,
    val deletion: DeletePreview? = null,
    val policy: MutationGuarantee = MutationGuarantee.CONDITIONAL,
)
sealed interface ScreenAction {
    data class EnableTerminal(val tab: TabId, val size: TerminalSize) : ScreenAction
    data class Open(val location: Location) : ScreenAction
    data class Navigate(val tab: TabId, val location: Location) : ScreenAction
    data class Parent(val tab: TabId) : ScreenAction
    data class Refresh(val tab: TabId) : ScreenAction
    data class CancelScan(val tab: TabId) : ScreenAction
    data class Show(val active: TabId, val visible: List<TabId>) : ScreenAction
    data class Close(val tab: TabId) : ScreenAction
    data class History(val tab: TabId, val index: Int) : ScreenAction
    data class Select(val tab: TabId, val row: ListingRow, val selected: Boolean) : ScreenAction
    data class Clear(val tab: TabId) : ScreenAction
    data class BookmarkCurrent(val location: Location, val name: String) : ScreenAction
    data class RemoveBookmark(val id: String) : ScreenAction
    data class Defaults(val settings: ViewSettings) : ScreenAction
    data class Overrides(val tab: TabId, val settings: ViewSettings) : ScreenAction
    data class Sort(val tab: TabId, val order: SortOrder) : ScreenAction
    data class Reset(val tab: TabId) : ScreenAction
    data class PresetSave(val name: String, val tab: TabId?) : ScreenAction
    data class PresetApply(val tab: TabId, val name: String) : ScreenAction
    data class PresetRemove(val name: String) : ScreenAction
    data class Create(val parent: DirectoryIdentity, val rawName: String, val kind: CreationKind) : ScreenAction
    data class Rename(val tab: TabId, val sources: List<SourceObject>, val parent: DirectoryIdentity, val rawName: String) : ScreenAction
    data class Transfer(val tab: TabId, val sources: List<SourceObject>, val destination: DirectoryIdentity, val move: Boolean, val options: TransferOptions) : ScreenAction
    data class Checksum(val tab: TabId, val sources: List<SourceObject>, val algorithm: ChecksumAlgorithm) : ScreenAction
    data class SetMode(val tab: TabId, val sources: List<SourceObject>, val mode: PosixMode) : ScreenAction
    data class SetOwner(val tab: TabId, val sources: List<SourceObject>, val owner: Principal?, val group: Principal?) : ScreenAction
    data class SymbolicLink(val parent: DirectoryIdentity, val rawName: String, val rawTarget: String) : ScreenAction
    data class HardLink(val tab: TabId, val sources: List<SourceObject>, val parent: DirectoryIdentity, val rawName: String) : ScreenAction
    data class PreviewDelete(val tab: TabId, val sources: List<SourceObject>, val recursive: Boolean) : ScreenAction
    data class ConfirmDelete(val preview: DeletePreview) : ScreenAction
    data object DismissDelete : ScreenAction
    data class Control(val job: JobId, val control: JobControl) : ScreenAction
}
class WorkspaceScreenModel internal constructor(private val owner: ApplicationRuntimeOwner, private val beforeDeletePreview: suspend () -> Unit = {}) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutable = MutableStateFlow(ScreenSnapshot())
    val state: StateFlow<ScreenSnapshot> = mutable.asStateFlow()
    private val started = AtomicBoolean()
    private val clients = AtomicInteger()
    private val maintenance = Mutex()
    @Volatile private var runtime: ApplicationRuntime? = null
    private var workspaceObserver: Job? = null
    private var jobObserver: Job? = null
    fun attach() { clients.incrementAndGet(); start() }
    fun detach() { clients.updateAndGet { (it - 1).coerceAtLeast(0) } }
    fun start(): Job = scope.launch {
        if (!started.compareAndSet(false, true)) return@launch
        maintenance.withLock { acquire(owner.state.value.configuration ?: RuntimeConfiguration()) }
    }
    private suspend fun acquire(configuration: RuntimeConfiguration) {
        mutable.update { it.copy(starting = true, failure = null) }
        when (val result = owner.open(configuration)) {
            is Outcome.Failed -> mutable.update { it.copy(starting = false, failure = result.failure) }
            is Outcome.Success -> {
                val opened = result.value; runtime = opened
                val initial = opened.withServices { workspace.state.value }
                mutable.update { it.copy(starting = false, policy = configuration.jobs.mutationGuarantee, workspace = initial, rows = projectedRows(initial)) }
                workspaceObserver = scope.launch {
                    try { opened.withServices { workspace.state.collectLatest { next ->
                        val rows = projectedRows(next)
                        if (runtime === opened) mutable.update { reconcileTerminal(it.copy(workspace = next, rows = rows)) }
                    } } } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { report(Failure(FailureCode.IO, "Workspace observation unavailable")) }
                }
                jobObserver = scope.launch {
                    while (isActive && runtime === opened) {
                        if (clients.get() > 0) refreshJobs()
                        delay(750)
                    }
                }
                refreshJobs()
            }
        }
    }
    /** Explicit configuration restart for NEW admissions only. Existing job policy remains
     * journal-owned; restored tabs require explicit refresh to regain destination authority. */
    fun choosePolicy(policy: MutationGuarantee): Job = scope.launch {
        maintenance.withLock {
            if (policy == mutable.value.policy || mutable.value.starting) return@withLock
            val configured = owner.state.value.configuration ?: RuntimeConfiguration()
            val next = configured.copy(jobs = configured.jobs.copy(mutationGuarantee = policy))
            mutable.update { it.copy(starting = true, deletion = null, workspace = null, rows = emptyMap(), opening = null, jobsLoaded = false, jobsFailure = null) }
            runtime = null; workspaceObserver?.cancelAndJoin(); jobObserver?.cancelAndJoin()
            when (val closed = owner.shutdown()) {
                is Outcome.Failed -> { mutable.update { it.copy(starting = false) }; report(closed.failure) }
                is Outcome.Success -> acquire(next)
            }
        }
    }
    fun page(value: WorkspacePage) {
        if (value == WorkspacePage.TERMINAL) { showActiveTerminal(); return }
        mutable.update { it.copy(page = value, terminalSelection = null) }
    }
    fun activeTerminalRoute(): Outcome<TerminalRoute> {
        val current = mutable.value
        val active = current.workspace?.active ?: return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "No active tab"))
        return owner.terminals?.route(current.workspace, TerminalSelection.Active(active))
            ?: Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Terminal driver unavailable"))
    }
    fun showActiveTerminal() {
        when (val route = activeTerminalRoute()) {
            is Outcome.Success -> mutable.update { it.copy(page = WorkspacePage.TERMINAL, terminalSelection = route.value.selection) }
            is Outcome.Failed -> report(route.failure)
        }
    }
    fun showHeldTerminal(tab: TabId, session: SessionId) {
        val selection = TerminalSelection.Held(tab, session)
        when (val result = owner.terminals?.route(mutable.value.workspace, selection)) {
            is Outcome.Success -> mutable.update { it.copy(page = WorkspacePage.TERMINAL, terminalSelection = selection, failure = null) }
            is Outcome.Failed -> report(result.failure)
            null -> report(Failure(FailureCode.UNSUPPORTED, "No actual retained source registry"))
        }
    }
    fun heldTerminals(): List<HeldTerminalSource> = owner.terminals?.driver?.heldSources().orEmpty()
    /** Main only. No route/session/engine capability is accepted from the UI. */
    fun terminalEngine(expected: TerminalSelection): Outcome<Pair<TerminalRoute, dev.muntedcrocodile.filexplorer.terminal.TerminalEngine>> {
        val current = mutable.value
        if (current.page != WorkspacePage.TERMINAL || current.terminalSelection != expected)
            return Outcome.Failed(Failure(FailureCode.CHANGED, "Terminal selection changed; input stays with original source"))
        return owner.terminals?.engine(current.workspace, expected)
            ?: Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Terminal owner unavailable"))
    }
    private fun reconcileTerminal(next: ScreenSnapshot): ScreenSnapshot {
        val selection = next.terminalSelection ?: return next
        if (selection is TerminalSelection.Active && owner.terminals?.route(next.workspace, selection) !is Outcome.Success)
            return next.copy(page = WorkspacePage.EXPLORE, terminalSelection = null)
        return next
    }
    fun dismissMessage() { mutable.update { it.copy(failure = null, notice = null, opening = null) } }
    fun report(failure: Failure) { mutable.update { it.copy(failure = failure, notice = null) } }
    fun notice(message: String) { mutable.update { it.copy(notice = message, failure = null) } }
    suspend fun refreshJobs() {
        val opened = runtime ?: return
        try { when (val jobs = opened.withServices { files.jobs() }) {
            is Outcome.Success -> if (runtime === opened) mutable.update { it.copy(jobs = jobs.value, jobsLoaded = true, jobsFailure = null) }
            is Outcome.Failed -> if (runtime === opened) { mutable.update { it.copy(jobsFailure = jobs.failure) }; report(jobs.failure) }
        } } catch (e: CancellationException) { currentCoroutineContext().ensureActive() }
        catch (_: Exception) { if (runtime === opened) {
            val failure = Failure(FailureCode.IO, "Job snapshots unavailable; previous snapshots may be stale")
            mutable.update { it.copy(jobsFailure = failure) }; report(failure)
        } }
    }
    suspend fun ancestors(location: Location): List<Ancestor> = runtime?.withServices { observedAncestors(files, location) } ?: emptyList()
    private fun projectedRows(next: WorkspaceSnapshot) = next.visible.mapNotNull { id ->
        next.tabs.find { it.state.id == id }?.let { tab -> id to tab.rows(next.defaults) }
    }.toMap()
    private fun <T> Outcome<T>.required(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> throw ScreenFailure(failure) }
    private suspend fun WorkspaceController.selected(tab: TabId, expected: List<SourceObject>): List<SourceObject> {
        require(expected.isNotEmpty())
        val actual = revalidateSelection(tab).required()
        if (actual != expected) throw ScreenFailure(Failure(FailureCode.CHANGED, "Selection changed after the action was opened; choose again"))
        return expected.toList()
    }
    fun dispatch(offered: ScreenAction): Job {
        val action = when (offered) {
            is ScreenAction.Transfer -> offered.copy(sources = offered.sources.toList())
            is ScreenAction.Rename -> offered.copy(sources = offered.sources.toList())
            is ScreenAction.Checksum -> offered.copy(sources = offered.sources.toList())
            is ScreenAction.SetMode -> offered.copy(sources = offered.sources.toList())
            is ScreenAction.SetOwner -> offered.copy(sources = offered.sources.toList())
            is ScreenAction.HardLink -> offered.copy(sources = offered.sources.toList())
            is ScreenAction.PreviewDelete -> offered.copy(sources = offered.sources.toList())
            is ScreenAction.ConfirmDelete -> offered.copy(preview = offered.preview.copy(sources = offered.preview.sources.toList(), recursiveScope = offered.preview.recursiveScope?.toList()))
            is ScreenAction.Show -> offered.copy(visible = offered.visible.toList())
            is ScreenAction.Defaults -> offered.copy(settings = offered.settings.copy(fields = offered.settings.fields.toSet()))
            is ScreenAction.Overrides -> offered.copy(settings = offered.settings.copy(fields = offered.settings.fields.toSet()))
            else -> offered
        }
        val offeredRuntime = runtime
        return scope.launch {
            val opened = offeredRuntime
            if (opened == null || opened !== runtime || mutable.value.starting) { report(Failure(FailureCode.IO, "Application runtime is unavailable")); return@launch }
            mutable.update { it.copy(busy = it.busy + 1, failure = null, notice = null) }
            try {
                opened.withServices {
                    suspend fun admitted(result: Outcome<JobId>) {
                        val id = result.required()
                        mutable.update { it.copy(page = WorkspacePage.JOBS, notice = "Job admitted: ${id.value}; inspect actual results") }
                    }
                    when (action) {
                        is ScreenAction.EnableTerminal -> {
                            workspace.enableTerminal(action.tab, action.size).required()
                            if (runtime === opened) {
                                mutable.update { reconcileTerminal(it.copy(workspace = workspace.state.value)) }
                                if (workspace.state.value.active == action.tab) showActiveTerminal()
                            }
                        }
                        is ScreenAction.Open -> workspace.openTab(action.location) { progress -> mutable.update { it.copy(opening = progress) } }.required()
                        is ScreenAction.Navigate -> workspace.navigate(action.tab, action.location).required()
                        is ScreenAction.Parent -> workspace.navigateParent(action.tab).required()
                        is ScreenAction.Refresh -> workspace.refresh(action.tab).required()
                        is ScreenAction.CancelScan -> workspace.cancelScan(action.tab).required()
                        is ScreenAction.Show -> {
                            workspace.show(action.active, action.visible).required()
                            mutable.update { it.copy(page = WorkspacePage.EXPLORE, terminalSelection = null) }
                        }
                        is ScreenAction.Close -> workspace.closeTab(action.tab).required()
                        is ScreenAction.History -> workspace.visitHistory(action.tab, action.index).required()
                        is ScreenAction.Select -> workspace.select(action.tab, action.row, action.selected).required()
                        is ScreenAction.Clear -> workspace.clearSelection(action.tab).required()
                        is ScreenAction.BookmarkCurrent -> {
                            workspace.putBookmark(Bookmark(UUID.randomUUID().toString(), action.name, action.location)).required()
                        }
                        is ScreenAction.RemoveBookmark -> workspace.removeBookmark(action.id).required()
                        is ScreenAction.Defaults -> workspace.setDefaults(action.settings).required()
                        is ScreenAction.Overrides -> workspace.setOverrides(action.tab, ViewOverrides.from(action.settings)).required()
                        is ScreenAction.Sort -> {
                            val tab = workspace.state.value.tabs.single { it.state.id == action.tab }
                            workspace.setOverrides(action.tab, tab.state.viewOverrides.copy(sort = action.order)).required()
                        }
                        is ScreenAction.Reset -> workspace.resetOverrides(action.tab).required()
                        is ScreenAction.PresetSave -> workspace.savePreset(action.name, action.tab).required()
                        is ScreenAction.PresetApply -> workspace.applyPreset(action.tab, action.name).required()
                        is ScreenAction.PresetRemove -> workspace.removePreset(action.name).required()
                        is ScreenAction.Create -> admitted(workspace.submit(OperationRequest.Create(action.parent.location, action.rawName, action.kind, DirectoryBinding(action.parent))))
                        is ScreenAction.Rename -> {
                            val sources = workspace.selected(action.tab, action.sources); require(sources.size == 1)
                            admitted(workspace.submit(OperationRequest.Rename(sources.single(), action.rawName, DirectoryBinding(action.parent))))
                        }
                        is ScreenAction.Transfer -> {
                            val sources = workspace.selected(action.tab, action.sources)
                            val binding = DirectoryBinding(action.destination)
                            admitted(workspace.submit(if (action.move) OperationRequest.Move(sources, binding.parent.location, action.options, binding)
                                else OperationRequest.Copy(sources, binding.parent.location, action.options, binding)))
                        }
                        is ScreenAction.Checksum -> admitted(workspace.submit(OperationRequest.Checksum(workspace.selected(action.tab, action.sources), action.algorithm)))
                        is ScreenAction.SetMode -> admitted(workspace.submit(OperationRequest.SetMode(workspace.selected(action.tab, action.sources).single(), action.mode)))
                        is ScreenAction.SetOwner -> admitted(workspace.submit(OperationRequest.SetOwner(workspace.selected(action.tab, action.sources).single(), action.owner, action.group)))
                        is ScreenAction.SymbolicLink -> admitted(workspace.submit(OperationRequest.CreateLink(action.parent.location, action.rawName, LinkTarget.Symbolic(action.rawTarget), DirectoryBinding(action.parent))))
                        is ScreenAction.HardLink -> admitted(workspace.submit(OperationRequest.CreateLink(action.parent.location, action.rawName, LinkTarget.Hard(workspace.selected(action.tab, action.sources).single()), DirectoryBinding(action.parent))))
                        is ScreenAction.PreviewDelete -> {
                            workspace.selected(action.tab, action.sources)
                            beforeDeletePreview()
                            val result = workspace.prepareDelete(action.tab, action.recursive).required()
                            val preview = result.copy(sources = result.sources.toList(), recursiveScope = result.recursiveScope?.toList())
                            if (preview.sources != action.sources) throw ScreenFailure(Failure(FailureCode.CHANGED, "Selection changed while preparing deletion preview; choose again"))
                            mutable.update { it.copy(deletion = preview) }
                        }
                        is ScreenAction.ConfirmDelete -> {
                            if (mutable.value.deletion != action.preview) throw ScreenFailure(Failure(FailureCode.CHANGED, "Deletion preview expired"))
                            mutable.update { it.copy(deletion = null) }
                            admitted(workspace.confirmPermanentDelete(action.preview))
                        }
                        ScreenAction.DismissDelete -> mutable.update { it.copy(deletion = null) }
                        is ScreenAction.Control -> workspace.controlJob(action.job, action.control).required()
                    }
                }
                refreshJobs()
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                report(Failure(FailureCode.CANCELLED, "Action interrupted; inspect jobs before repeating any submission"))
            } catch (e: ScreenFailure) { report(e.failure) }
            catch (_: Exception) { report(Failure(FailureCode.IO, "Action unavailable; inspect confirmed state and jobs before retrying")) }
            finally { mutable.update { it.copy(busy = (it.busy - 1).coerceAtLeast(0)) } }
        }
    }
    /** Test/explicit application adapter teardown only; Activity detachment never calls this.
     * Does not close the runtime, its scans, jobs or independently owned terminal work. */
    internal suspend fun stopObserving() { scope.coroutineContext[Job]!!.cancelAndJoin() }
}
private class ScreenFailure(val failure: Failure) : Exception()
data class Ancestor(val location: Location)
suspend fun observedAncestors(files: FileWorkspace, location: Location, maximum: Int = 64): List<Ancestor> {
    val result = ArrayList<Ancestor>(); val visited = hashSetOf(location); var current = location
    repeat(maximum) {
        currentCoroutineContext().ensureActive()
        val parent = (files.parent(current) as? Outcome.Success)?.value as? ParentNavigation.Available ?: return result
        if (!visited.add(parent.location)) return result
        result += Ancestor(parent.location); current = parent.location
    }
    return result // bounded actual parents only, never parse document IDs or infer a mount
}
