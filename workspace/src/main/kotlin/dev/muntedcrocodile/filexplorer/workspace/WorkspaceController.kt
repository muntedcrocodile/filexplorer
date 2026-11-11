package dev.muntedcrocodile.filexplorer.workspace

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.RecursiveDeletePreviewer
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.util.UUID

/** Application-owned, non-visual controller. UI collectors do not own its lifetime. All user
 * content/operations go through FileWorkspace. Optional issuer-owned same-shell integration
 * preserves terminal-absent behavior without injection; no cross-context saga. */
class WorkspaceController private constructor(
    private val files: FileWorkspace, private val store: WorkspaceStore,
    private val limits: WorkspaceLimits, initial: WorkspaceRecord,
    private val terminal: SameShellWorkspaceDriver? = null,
) {
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutable = MutableStateFlow(WorkspaceSnapshot(initial.tabs.map { it.restore().copy(heldTerminal = terminal?.heldSource(it.id, "Surviving source needs explicit resume")) }, initial.active,
        initial.visible, initial.bookmarks, initial.defaults, initial.presets, retainedTerminals = terminal?.heldSources().orEmpty()))
    val state: StateFlow<WorkspaceSnapshot> = mutable.asStateFlow()
    private var closed = false
    private var opening = 0
    private val terminalOpenings = mutableSetOf<TabId>()
    private val runs = mutableMapOf<TabId, Run>()
    private val previews = mutableMapOf<String, DeletePreview>()
    private class Run(val id: String, val tab: TabId, val target: Location, val navigation: NavigationRequestId?) {
        val completion = CompletableDeferred<ScanResult>()
        var native = false
        var locationCommitted = false
        var cancelled = false
        val directoryReady = CompletableDeferred<Unit>()
        lateinit var job: Job
        var listing = DirectoryListing(target, ListingStatus.LOADING)
    }
    init {
        // Closed/held source display continues to follow its actual ordered driver custody.
        // StateFlow is display only; authoritative observations still use owner event ingress.
        if (terminal != null) scope.launch { terminal.custody.collect { sources -> mutex.withLock {
            if (!closed && mutable.value.unavailable == null) {
                val old = mutable.value; val byTab = sources.associateBy { it.tab }
                val detached = sources.filter { source -> old.tabs.none { it.state.id == source.tab } || old.retainedTerminals.any { it.session == source.session } }
                mutable.value = old.copy(tabs = old.tabs.map { t -> if (t.heldTerminal == null) t else t.copy(heldTerminal = byTab[t.state.id] ?: t.heldTerminal) },
                    retainedTerminals = detached)
            }
        } } }
    }
    companion object {
        /** Transfers store ownership, including on failure. Restoration does no content IO,
         * command replay, listing, job submission or terminal attachment. Explicit refresh needed. */
        suspend fun open(files: FileWorkspace, store: WorkspaceStore, limits: WorkspaceLimits = WorkspaceLimits(), terminal: SameShellWorkspaceDriver? = null): Outcome<WorkspaceController> {
            var created: WorkspaceController? = null
            return try {
                withContext(Dispatchers.IO) {
                    val record = store.load() ?: WorkspaceRecord().also(store::commit)
                    WorkspaceCodec.validate(record)
                    require(record.tabs.size <= limits.maxTabs && record.tabs.all {
                        it.history.size <= limits.maxHistory && it.selection.size <= limits.maxSelection
                    } && record.bookmarks.size <= limits.maxBookmarks && record.presets.size <= limits.maxPresets)
                    WorkspaceController(files, store, limits, record, terminal).also { created = it }.let { Outcome.Success(it) }
                }
            } catch (e: CancellationException) {
                created?.scope?.cancel(); withContext(NonCancellable + Dispatchers.IO) { store.close() }; throw e
            } catch (_: Exception) {
                created?.scope?.cancel(); withContext(NonCancellable + Dispatchers.IO) { store.close() }
                Outcome.Failed(Failure(FailureCode.IO, "Workspace state could not be opened; no empty-state fallback"))
            }
        }
    }
    private fun requireUsable() { if (closed || mutable.value.unavailable != null) fail(FailureCode.IO, "Workspace owner unavailable; reopen required") }
    private fun tab(id: TabId): WorkspaceTab = mutable.value.tabs.find { it.state.id == id } ?: fail(FailureCode.NOT_FOUND, "Tab not found")
    private fun replace(snapshot: WorkspaceSnapshot, tab: WorkspaceTab) = snapshot.copy(tabs = snapshot.tabs.map { if (it.state.id == tab.state.id) tab else it })
    private suspend fun <T> guarded(action: suspend () -> T): Outcome<T> = try { withContext(Dispatchers.IO) { mutex.withLock { requireUsable(); Outcome.Success(action()) } } }
        catch (e: CancellationException) { throw e }
        catch (e: WorkspaceError) { Outcome.Failed(e.failure) }
        catch (_: Exception) { Outcome.Failed(Failure(FailureCode.IO, "Workspace action failed")) }

    /** Commit before announcing confirmed state. Cancellation cannot split disk and memory.
     * An ambiguous commit poisons ALL mutation paths, including concurrent job submission. */
    private suspend fun persist(next: WorkspaceSnapshot) = withContext(NonCancellable + Dispatchers.IO) {
        try { store.commit(next.record()); mutable.value = next }
        catch (_: Exception) {
            mutable.value = mutable.value.copy(unavailable = Failure(FailureCode.IO, "Workspace persistence failed; reopen required"))
            previews.clear(); scope.cancel()
            fail(FailureCode.IO, "Workspace persistence failed; reopen required")
        }
    }
    private fun invalidate(id: TabId) { previews.entries.removeAll { it.value.tab == id } }

    /** Confirms a new tab only after complete enumeration. This application-owned operation
     * survives cancellation of its awaiter; shutdown cancels it. onProgress receives terminal
     * failure/partial status as well as batches. No unvalidated initial location is persisted. */
    suspend fun openTab(location: Location, onProgress: suspend (DirectoryListing) -> Unit = {}): Outcome<TabId> =
        openTab(location, null, onProgress)

    /** Preserve an available chosen directory identity through the initial scan. */
    suspend fun openTab(location: Location, expectedDirectory: DirectoryIdentity?, onProgress: suspend (DirectoryListing) -> Unit = {}): Outcome<TabId> {
        if (expectedDirectory != null && expectedDirectory.location != location)
            return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Chosen directory address differs", location))
        val allowed = guarded { Unit }; if (allowed is Outcome.Failed) return allowed
        return try {
            scope.async {
                mutex.withLock {
                    requireUsable()
                    if (mutable.value.tabs.size + opening >= limits.maxTabs) fail(FailureCode.INVALID_INPUT, "Tab/opening limit reached")
                    opening++
                }
                try {
                    onProgress(DirectoryListing(location, ListingStatus.LOADING))
                    val listing = enumerate(location, expectedDirectory = expectedDirectory) { progress ->
                        mutex.withLock { requireUsable() }
                        onProgress(progress)
                    }
                    onProgress(listing)
                    if (listing.status != ListingStatus.COMPLETE) throw WorkspaceError(listing.failures.firstOrNull()
                        ?: Failure(FailureCode.IO, "Directory was not completely enumerated", location))
                    mutex.withLock {
                        requireUsable()
                        val id = TabId(UUID.randomUUID().toString())
                        val t = WorkspaceTab(TabState(id, NavigationState(location), terminal = unavailableTerminal()), listing = listing)
                        val old = mutable.value
                        val visible = if (old.visible.size < 2) old.visible + id else old.visible.map { if (it == old.active) id else it }
                        persist(old.copy(tabs = old.tabs + t, active = id, visible = visible))
                        id
                    }
                } finally { withContext(NonCancellable) { mutex.withLock { opening-- } } }
            }.await().let { Outcome.Success(it) }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            val failure = mutable.value.unavailable
            if (failure != null) Outcome.Failed(failure) else throw e
        } catch (e: WorkspaceError) { Outcome.Failed(e.failure) }
          catch (_: Exception) { Outcome.Failed(Failure(FailureCode.IO, "Opening directory failed")) }
    }

    /** Explicit bootstrap through the actual injected issuer, never caller-created Live. */
    @OptIn(DelicateCoroutinesApi::class)
    suspend fun enableTerminal(id: TabId, size: TerminalSize): Outcome<Unit> {
        val driver = terminal ?: return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "No terminal driver injected"))
        val captured = guarded {
            val t = tab(id)
            if (id in terminalOpenings || t.state.navigation.pending != null || runs[id] != null || t.state.shell != ShellSessionState.Absent && t.state.shell != ShellSessionState.Starting)
                fail(FailureCode.CONFLICT, "Tab already attached or has active navigation")
            terminalOpenings.add(id)
            t.state.navigation.current
        }
        if (captured is Outcome.Failed) return captured
        val location = (captured as Outcome.Success).value
        // Controller-owned operation survives cancellation of a UI awaiter.
        return scope.async(start = CoroutineStart.ATOMIC) {
            try {
            val token = driver.attach(id, location, size, this@WorkspaceController, { terminalEvent(id, it) }, { terminalDeliveryLost(id, it) })
            guarded {
                val t = tab(id)
                if (t.state.navigation.current != location || t.state.navigation.pending != null)
                    fail(FailureCode.CHANGED, "Tab changed during bootstrap; source retained")
                if (token is Outcome.Failed) {
                    mutable.value = replace(mutable.value, t.copy(heldTerminal = driver.heldSource(id, "Attachment refused; actual source retained")))
                    throw WorkspaceError(token.failure)
                }
                val attached = driver.attached(t.state, (token as Outcome.Success).value)
                if (attached.shell !is ShellSessionState.Live) {
                    mutable.value = replace(mutable.value, t.copy(heldTerminal = driver.heldSource(id, "Initial attachment refused; source retained")))
                    fail(FailureCode.CHANGED, "Initial issuer token no longer applicable")
                }
                mutable.value = replace(mutable.value, t.copy(state = attached, heldTerminal = null)).let { it.copy(retainedTerminals = it.retainedTerminals.filterNot { held -> held.session == (attached.shell as ShellSessionState.Live).id }) }
            }
            } finally { withContext(NonCancellable) { mutex.withLock {
                terminalOpenings.remove(id)
                val held = driver.heldSource(id)
                if (held != null && (closed || mutable.value.tabs.none { it.state.id == id })) {
                    driver.detach(this@WorkspaceController, id, close = mutable.value.tabs.none { it.state.id == id })
                    mutable.value = mutable.value.copy(retainedTerminals = (mutable.value.retainedTerminals + held).distinctBy { it.session })
                }
            } } }
        }.await()
    }

    /** Local ingress failure is explicit workspace state, not a fabricated native event/cursor. */
    private suspend fun terminalDeliveryLost(id: TabId, reason: String) = mutex.withLock {
        val t = mutable.value.tabs.firstOrNull { it.state.id == id } ?: return@withLock
        if (closed || mutable.value.unavailable != null) return@withLock
        val driver = terminal ?: return@withLock
        mutable.value = replace(mutable.value, t.terminalHeldState(reason, driver, id))
        runs[id]?.takeIf { it.native && !it.locationCommitted }?.directoryReady?.completeExceptionally(
            WorkspaceError(Failure(FailureCode.AMBIGUOUS_OUTCOME, reason)))
    }
    /** Invoked only by the injected driver's continuous authenticated ordered observer. */
    private suspend fun terminalEvent(id: TabId, event: OwnerEvent): Boolean = mutex.withLock {
        if (closed || mutable.value.unavailable != null) return@withLock false
        val driver = terminal ?: return@withLock false
        val t = mutable.value.tabs.firstOrNull { it.state.id == id } ?: return@withLock false
        when (event) {
            is OwnerEvent.Observed -> {
                val observed = (driver.owner.resolve(event.token) as? Outcome.Success)?.value ?: return@withLock false
                val reduced = driver.observed(t.state, event.token, t.heldTerminal != null)
                if (observed.address is AddressEvidence.Unknown) {
                    mutable.value = replace(mutable.value, t.copy(state = reduced).terminalHeldState("Native cwd mapping unknown; source retained", driver, id))
                    return@withLock false
                }
                if (t.heldTerminal != null) {
                    mutable.value = replace(mutable.value, t.copy(heldTerminal = driver.heldSource(id)))
                    return@withLock false
                }
                val mappingChanged = observed.operationId == null && observed.address is AddressEvidence.Known &&
                    (t.state.navigation.lastObservedShell?.address as? AddressEvidence.Known) != observed.address
                val changed = mappingChanged || reduced.navigation.current != t.state.navigation.current || reduced.selection != t.state.selection ||
                    reduced.navigation.pending != t.state.navigation.pending
                if (changed) {
                    if (reduced.navigation.history.size > limits.maxHistory) {
                        mutable.value = replace(mutable.value, t.terminalHeldState("History capacity; actual shell cwd retained", driver, id))
                        return@withLock false
                    }
                    val previousRequest = t.state.navigation.pending?.id
                    persist(replace(mutable.value, t.copy(state = reduced, selected = if (reduced.selection != t.state.selection) emptyList() else t.selected,
                        listing = DirectoryListing(reduced.navigation.current, ListingStatus.LOADING), navigationAttempt = null)))
                    invalidate(id)
                    if (previousRequest != null && reduced.navigation.pending == null) {
                        driver.requestCancel(id); driver.accepted(id, previousRequest)
                    }
                    startLocked(id, reduced.navigation.current, false, {}, observed = true)
                } else mutable.value = replace(mutable.value, t.copy(state = reduced))
                false
            }
            is OwnerEvent.Directory -> {
                val op = driver.operation(id) ?: return@withLock false
                val request = op.request.navigation
                val pending = t.state.navigation.pending
                val status = event.status
                if (status is DirectoryStatus.Final) {
                    if (driver.owner.resolve(status.receipt, op.request) !is Outcome.Success) return@withLock false
                    if (status.facts.effect == DirectoryEffect.APPLIED) {
                        if (pending?.id != request) return@withLock op.accepted
                        val reduced = driver.confirmed(t.state)
                        if (reduced.navigation.pending != null) { driver.reconcile(id); return@withLock false }
                        val run = runs[id]
                        persist(replace(mutable.value, t.copy(state = reduced, selected = emptyList(),
                            listing = DirectoryListing(reduced.navigation.current, ListingStatus.LOADING), navigationAttempt = null)))
                        invalidate(id)
                        if (run?.navigation == request) { run.locationCommitted = true; run.directoryReady.complete(Unit) }
                        else startLocked(id, reduced.navigation.current, false, {}, observed = true)
                        true
                    } else {
                        val failure = Failure(if (status.facts.effect == DirectoryEffect.CANCELLED) FailureCode.CANCELLED else FailureCode.IO,
                            "Native directory outcome: ${status.facts.reason}", pending?.target)
                        if (pending?.id == request) mutable.value = replace(mutable.value, t.copy(state = TabNavigation.failed(t.state, request, failure).tab))
                        runs[id]?.takeIf { it.navigation == request }?.directoryReady?.completeExceptionally(WorkspaceError(failure))
                        true
                    }
                } else if (status is DirectoryStatus.Refused) {
                    val failure = Failure(if (status.reason == "LOCAL_CANCELLED_BEFORE_SEND") FailureCode.CANCELLED else FailureCode.CHANGED, "Directory submission refused: ${status.reason}", pending?.target)
                    if (pending?.id == request) mutable.value = replace(mutable.value, t.copy(state = TabNavigation.failed(t.state, request, failure).tab))
                    runs[id]?.takeIf { it.navigation == request }?.directoryReady?.completeExceptionally(WorkspaceError(failure))
                    true
                } else false
            }
            is OwnerEvent.ControlLost, is OwnerEvent.ParentExited, is OwnerEvent.InputUnknown -> {
                val reason = when (event) { is OwnerEvent.ControlLost -> event.reason; is OwnerEvent.InputUnknown -> event.reason; else -> "Parent exited; descendant custody retained" }
                mutable.value = replace(mutable.value, t.terminalHeldState(reason, driver, id))
                runs[id]?.takeIf { it.native && !it.locationCommitted }?.directoryReady?.completeExceptionally(
                    WorkspaceError(Failure(FailureCode.AMBIGUOUS_OUTCOME, reason)))
                false
            }
            else -> false
        }
    }
    private fun WorkspaceTab.terminalHeldState(reason: String, driver: SameShellWorkspaceDriver, id: TabId): WorkspaceTab = copy(
        state = state.copy(terminal = TerminalAvailability.Unavailable(ShellUnavailableReason.INTEGRATION_UNAVAILABLE, reason)),
        heldTerminal = driver.heldSource(id, reason))

    suspend fun closeTab(id: TabId): Outcome<Unit> = guarded {
        tab(id)
        val old = mutable.value; val remaining = old.tabs.filter { it.state.id != id }
        val visible = old.visible.filter { it != id }
        val active = if (old.active == id) visible.firstOrNull() ?: remaining.firstOrNull()?.state?.id else old.active
        val held = terminal?.heldSource(id, "Tab closed; original source/outcomes remain owned")
        persist(old.copy(tabs = remaining, active = active, visible = if (visible.isEmpty() && active != null) listOf(active) else visible,
            retainedTerminals = if (held == null) old.retainedTerminals else (old.retainedTerminals + held).distinctBy { it.session }))
        invalidate(id); runs.remove(id)?.job?.cancel(); terminal?.detach(this, id, close = true)
        // No session/job cancellation: this owner has no authority to kill retained terminal work.
    }
    suspend fun show(active: TabId, visible: List<TabId>): Outcome<Unit> = guarded {
        tab(active)
        if (visible.size !in 1..2 || visible.distinct().size != visible.size || active !in visible)
            fail(FailureCode.INVALID_INPUT, "Choose one or two distinct visible tabs including the active tab")
        visible.forEach { tab(it) }
        persist(mutable.value.copy(active = active, visible = visible.toList()))
    }

    /** Ordered suspend batches apply backpressure directly to FileWorkspace.list. StateFlow is a
     * conflated view, not a guaranteed batch delivery channel. Cancelling an await/collector alone
     * does not cancel a controller-owned scan. Superseding navigation does cancel its scope. */
    suspend fun navigate(id: TabId, target: Location, onBatch: suspend (ListingEvent) -> Unit = {}): Outcome<ScanTask> =
        startScan(id, target, true, onBatch)
    suspend fun refresh(id: TabId, onBatch: suspend (ListingEvent) -> Unit = {}): Outcome<ScanTask> = guarded {
        startLocked(id, tab(id).state.navigation.current, false, onBatch)
    }
    private suspend fun startScan(id: TabId, target: Location, navigation: Boolean, sink: suspend (ListingEvent) -> Unit): Outcome<ScanTask> = guarded { startLocked(id, target, navigation, sink) }
    @OptIn(DelicateCoroutinesApi::class)
    private fun startLocked(id: TabId, target: Location, navigation: Boolean, sink: suspend (ListingEvent) -> Unit, observed: Boolean = false): ScanTask {
        var t = tab(id)
        if (!observed && (terminal?.pending(id) == true || t.state.navigation.pending != null && runs[id]?.native == true))
            fail(FailureCode.CONFLICT, "Native navigation is pending/unconsumed/UNKNOWN; explicitly cancel and settle first")
        if (navigation && terminal?.hasSource(id) == true && (target !is Location.Local || t.heldTerminal != null)) {
            t = t.terminalHeldState("Unsupported destination; original source retained and input stays there", terminal, id)
        }
        if (navigation && target != t.state.navigation.current && t.state.navigation.history.size >= limits.maxHistory)
            fail(FailureCode.INVALID_INPUT, "History limit reached")
        val oldRun = runs.remove(id); oldRun?.job?.cancel()
        t.state.navigation.pending?.let { pending ->
            val failure = Failure(FailureCode.CANCELLED, "Navigation superseded", pending.target)
            t = t.copy(state = TabNavigation.failed(t.state, pending.id, failure).tab,
                navigationAttempt = t.navigationAttempt?.let { failedListing(it, failure) })
        }
        val request = if (navigation && target != t.state.navigation.current) {
            NavigationRequestId(UUID.randomUUID().toString()).also { t = t.copy(state = TabNavigation.request(t.state, it, target).tab) }
        } else null
        val run = Run(UUID.randomUUID().toString(), id, target, request)
        run.native = request != null && t.state.terminal is TerminalAvailability.Available && terminal != null
        if (request == null) run.listing = run.listing.copy(directoryIdentity = t.listing.directoryIdentity)
        runs[id] = run
        mutable.value = replace(mutable.value, if (request == null) t.copy(listing = run.listing) else t.copy(navigationAttempt = run.listing))
        invalidate(id)
        // ATOMIC installs cleanup even when cancelled before dispatch. Dispatch separately:
        // synchronous/blocked provider inspection must never run under this mutex.
        run.job = scope.launch(start = CoroutineStart.ATOMIC) {
            try {
                if (run.native) {
                    val admission = terminal!!.navigate(id, request!!, target)
                    if (admission is Outcome.Failed) {
                        mutex.withLock {
                            if (runs[id] === run && !terminal.pending(id)) {
                                val current = tab(id)
                                mutable.value = replace(mutable.value, current.copy(state = TabNavigation.failed(current.state, request, admission.failure).tab))
                            } else if (runs[id] === run) {
                                mutable.value = replace(mutable.value, tab(id).terminalHeldState("Native admission outcome unknown; source retained", terminal, id))
                            }
                        }
                        throw WorkspaceError(admission.failure)
                    }
                    if (run.cancelled) terminal.requestCancel(id)
                    run.directoryReady.await()
                    if (run.cancelled) throw CancellationException("Listing cancelled after native outcome")
                }
                val listing = enumerate(target, sink, run.listing.directoryIdentity) { progress ->
                    currentCoroutineContext().ensureActive()
                    mutex.withLock {
                        requireUsable(); if (runs[id] !== run) throw CancellationException("Superseded")
                        run.listing = progress
                        val current = tab(id)
                        mutable.value = replace(mutable.value, if (request == null || run.locationCommitted) current.copy(listing = progress) else current.copy(navigationAttempt = progress))
                    }
                }
                finish(run, listing)
            } catch (e: CancellationException) {
                withContext(NonCancellable) { finish(run, run.listing.copy(status = ListingStatus.CANCELLED,
                    failures = run.listing.failures + Failure(FailureCode.CANCELLED, "Directory scan cancelled", target))) }
            } catch (e: WorkspaceError) {
                withContext(NonCancellable) { finish(run, failedListing(run.listing, e.failure)) }
            } catch (_: Exception) {
                withContext(NonCancellable) { finish(run, failedListing(run.listing, Failure(FailureCode.IO, "Directory scan failed", target))) }
            }
        }
        return ScanTask(run.id, run.completion)
    }

    private suspend fun finish(run: Run, listing: DirectoryListing) {
        mutex.withLock {
            var committed = false
            var failure: Failure? = null
            try {
                if (!closed && mutable.value.unavailable == null && runs[run.tab] === run) {
                    val current = tab(run.tab)
                    val observedEntries = listing.entries.associateBy { it.location }
                    val next = if (run.native) {
                        committed = run.locationCommitted
                        // UNKNOWN retains pending/held source. A successful CD cannot be rolled back
                        // because enumeration or its caller was cancelled or denied.
                        if (run.locationCommitted) current.copy(listing = listing, navigationAttempt = null)
                        else current.copy(navigationAttempt = listing)
                    } else if (run.navigation != null) {
                        if (listing.status == ListingStatus.COMPLETE) {
                            val confirmed = TabNavigation.explorerConfirmed(current.state, run.navigation, run.target).tab
                            if (confirmed.navigation.current != run.target || confirmed.navigation.pending != null)
                                fail(FailureCode.CHANGED, "Stale navigation result")
                            committed = true
                            current.copy(state = confirmed.copy(terminal = unavailableTerminal(), shell = if (current.heldTerminal != null) current.state.shell else confirmed.shell), selected = emptyList(), listing = listing, navigationAttempt = null)
                        } else current.copy(state = TabNavigation.failed(current.state, run.navigation,
                            listing.failures.firstOrNull() ?: Failure(FailureCode.IO, "Incomplete directory", run.target)).tab, navigationAttempt = listing)
                    } else current.copy(listing = listing, selected = current.selected.map { selected ->
                        val observed = observedEntries[selected.source.location]
                        // Incomplete listings cannot prove absence; they can still prove a changed row.
                        selected.copy(validity = when {
                            observed != null && observed.evidence != selected.source.expected -> SelectionValidity.STALE
                            observed == null && listing.status == ListingStatus.COMPLETE -> SelectionValidity.STALE
                            observed != null && selected.source.expected.objectToken != null && selected.source.expected.revisionToken != null -> SelectionValidity.OBSERVED
                            else -> SelectionValidity.UNVERIFIED
                        })
                    })
                    if (committed) persist(replace(mutable.value, next)) else mutable.value = replace(mutable.value, next)
                }
                else failure = mutable.value.unavailable ?: Failure(FailureCode.CANCELLED, "Scan superseded or tab closed", run.target)
            } catch (e: WorkspaceError) { committed = false; failure = e.failure }
            finally {
                if (runs[run.tab] === run) runs.remove(run.tab)
                run.completion.complete(ScanResult(listing, committed, failure))
            }
        }
    }
    suspend fun cancelScan(id: TabId): Outcome<Unit> = guarded {
        tab(id)
        val run = runs[id]
        if (run?.native == true && !run.locationCommitted) { run.cancelled = true; terminal?.requestCancel(id) }
        else run?.job?.cancel()
    }

    private fun failedListing(listing: DirectoryListing, failure: Failure) = listing.copy(
        status = when { failure.code == FailureCode.CANCELLED -> ListingStatus.CANCELLED
            listing.entries.isNotEmpty() || listing.failures.isNotEmpty() -> ListingStatus.PARTIAL
            failure.code == FailureCode.DENIED || failure.code == FailureCode.REVOKED_GRANT -> ListingStatus.DENIED
            else -> ListingStatus.FAILED }, failures = (listing.failures + failure).distinct())

    private suspend fun enumerate(location: Location, sink: suspend (ListingEvent) -> Unit = {}, expectedDirectory: DirectoryIdentity? = null, progress: suspend (DirectoryListing) -> Unit): DirectoryListing {
        currentCoroutineContext().ensureActive()
        val inspected = when (val inspected = files.inspect(location)) {
            is Outcome.Success -> inspected.value
            is Outcome.Failed -> return failedListing(DirectoryListing(location, directoryIdentity = expectedDirectory), inspected.failure)
        }
        if (expectedDirectory != null && inspected.evidence.objectToken != expectedDirectory.objectToken)
            return failedListing(DirectoryListing(location, directoryIdentity = expectedDirectory), Failure(FailureCode.CHANGED, "Chosen directory was replaced; explicitly open the new object", location))
        if (inspected.location != location || inspected.metadata.type.valueOrNull() != EntryType.DIRECTORY)
            return failedListing(DirectoryListing(location, directoryIdentity = expectedDirectory), Failure(FailureCode.UNSUPPORTED, "Not a confirmed browsable directory", location))
        val parent = files.parent(location)
        var listing = DirectoryListing(location, ListingStatus.LOADING,
            parent = (parent as? Outcome.Success)?.value ?: ParentNavigation.Boundary(BoundaryKind.ACCESS_LIMIT, "Backend did not establish a parent"),
            parentFailure = (parent as? Outcome.Failed)?.failure,
            directoryIdentity = inspected.evidence.objectToken?.takeIf { it.isNotBlank() }?.let { DirectoryIdentity(location, it) })
        progress(listing)
        val entries = ArrayList<DirectoryEntry>(); val seen = HashSet<Location>()
        val result = try { files.list(location) { event ->
            currentCoroutineContext().ensureActive()
            when (event) {
                is ListingEvent.Entries -> {
                    for (entry in event.entries) {
                        if (entries.size >= limits.maxEntries) throw WorkspaceError(Failure(FailureCode.UNSUPPORTED, "Listing entry budget exhausted", location))
                        if (!seen.add(entry.location)) throw WorkspaceError(Failure(FailureCode.CHANGED, "Duplicate object address in listing", location))
                        entries += entry
                    }
                    listing = listing.copy(entries = entries.toList(), status = if (listing.failures.isEmpty()) ListingStatus.STREAMING else ListingStatus.PARTIAL)
                }
                is ListingEvent.Totals -> listing = listing.copy(totals = event.allocatedBlocks)
                is ListingEvent.Incomplete -> listing = listing.copy(status = ListingStatus.PARTIAL, failures = (listing.failures + event.failure).distinct().take(64))
            }
            progress(listing)
            sink(event)
        } } catch (e: WorkspaceError) { return failedListing(listing.copy(entries = entries.toList()), e.failure) }
        currentCoroutineContext().ensureActive()
        if (result is Outcome.Failed) return failedListing(listing, result.failure)
        // No atomic directory-snapshot primitive exists. Detect changes where strong evidence is
        // available; a successful listing is an observed enumeration, not an immutable snapshot.
        when (val after = files.inspect(location)) {
            is Outcome.Failed -> return failedListing(listing, after.failure)
            is Outcome.Success -> if (after.value.location != location || after.value.evidence != inspected.evidence)
                return failedListing(listing, Failure(FailureCode.CHANGED, "Directory changed while enumerating", location))
        }
        return listing.copy(status = if (listing.failures.isEmpty()) ListingStatus.COMPLETE else ListingStatus.PARTIAL)
    }

    suspend fun navigateParent(id: TabId): Outcome<ScanTask> {
        val captured = guarded { tab(id).state.navigation }
        if (captured is Outcome.Failed) return captured
        val navigation = (captured as Outcome.Success).value
        val current = navigation.current
        val result = try { withContext(Dispatchers.IO) { files.parent(current) } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { return Outcome.Failed(Failure(FailureCode.IO, "Parent lookup failed", current)) }
        return when (val parent = result) {
            is Outcome.Failed -> parent
            is Outcome.Success -> when (val p = parent.value) {
                is ParentNavigation.Boundary -> Outcome.Failed(Failure(FailureCode.UNSUPPORTED, p.reason, current))
                is ParentNavigation.Available -> guarded {
                    if (tab(id).state.navigation != navigation) fail(FailureCode.CHANGED, "Tab changed during parent lookup")
                    startLocked(id, p.location, true, {})
                }
            }
        }
    }
    /** Core history is chronological visits. Revisit an exact saved entry; no display parsing. */
    suspend fun visitHistory(id: TabId, index: Int): Outcome<ScanTask> = guarded {
        val history = tab(id).state.navigation.history
        if (index !in history.indices) fail(FailureCode.INVALID_INPUT, "History entry not found")
        startLocked(id, history[index], true, {})
    }

    suspend fun select(id: TabId, row: ListingRow, selected: Boolean): Outcome<Unit> = guarded {
        if (row !is ListingRow.Item) fail(FailureCode.INVALID_INPUT, "Parent is navigation only")
        val t = tab(id)
        if (t.state.navigation.pending != null || t.listing.location != t.state.navigation.current ||
            t.listing.entries.none { it == row.entry }) fail(FailureCode.CHANGED, "Row is not from the confirmed directory listing")
        var values = t.selected.filter { it.source.location != row.entry.location }
        if (selected) {
            if (values.size >= limits.maxSelection) fail(FailureCode.INVALID_INPUT, "Selection limit reached")
            values = values + SelectedObject(SourceObject(row.entry.location, row.entry.evidence), SelectionValidity.OBSERVED)
        }
        persist(replace(mutable.value, t.copy(selected = values, state = t.state.copy(selection = Selection(values.map { it.source.location }.toSet())))))
        invalidate(id)
    }
    suspend fun clearSelection(id: TabId): Outcome<Unit> = guarded {
        val t = tab(id); persist(replace(mutable.value, t.copy(selected = emptyList(), state = t.state.copy(selection = Selection())))); invalidate(id)
    }
    private suspend fun validateSources(t: WorkspaceTab): List<SourceObject> {
        if (t.state.navigation.pending != null || t.selected.isEmpty()) fail(FailureCode.INVALID_INPUT, "Choose objects in a confirmed directory")
        for (binding in t.selected) {
            val source = binding.source
            if (source.expected.objectToken == null || source.expected.revisionToken == null)
                fail(FailureCode.UNSUPPORTED, "Selection lacks strong object/version evidence")
            val actual = when (val result = files.inspect(source.location)) {
                is Outcome.Success -> result.value
                is Outcome.Failed -> {
                    val current = tab(t.state.id)
                    mutable.value = replace(mutable.value, current.copy(selected = current.selected.map {
                        if (it.source == source) it.copy(validity = SelectionValidity.STALE) else it
                    }))
                    invalidate(t.state.id); throw WorkspaceError(result.failure)
                }
            }
            if (actual.location != source.location || actual.evidence != source.expected) {
                val current = tab(t.state.id)
                mutable.value = replace(mutable.value, current.copy(selected = current.selected.map {
                    if (it.source == source) it.copy(validity = SelectionValidity.STALE) else it
                }))
                invalidate(t.state.id); fail(FailureCode.CHANGED, "Selected object or version changed; select it explicitly again")
            }
        }
        val current = tab(t.state.id)
        mutable.value = replace(mutable.value, current.copy(selected = current.selected.map { it.copy(validity = SelectionValidity.VERIFIED) }))
        return t.selected.map { it.source }
    }
    suspend fun revalidateSelection(id: TabId): Outcome<List<SourceObject>> = guarded { validateSources(tab(id)) }
    suspend fun prepareDelete(id: TabId, recursive: Boolean = false): Outcome<DeletePreview> = guarded {
        val sources = validateSources(tab(id))
        // Only one outstanding preview per tab; all previews vanish on restore/selection/navigation.
        invalidate(id)
        val scope = if (!recursive) null else when (val result = RecursiveDeletePreviewer(files).prepare(sources)) {
            is Outcome.Success -> result.value.scope.toList()
            is Outcome.Failed -> throw WorkspaceError(result.failure)
        }
        DeletePreview(UUID.randomUUID().toString(), id, sources.toList(), scope?.toList()).also {
            previews[it.token] = it.copy(sources = it.sources.toList(), recursiveScope = it.recursiveScope?.toList())
        }
    }
    /** Calling this API is explicit permanent-deletion confirmation for exactly the preview. */
    suspend fun confirmPermanentDelete(preview: DeletePreview): Outcome<JobId> = guarded {
        val saved = previews.remove(preview.token)
        if (saved == null || saved != preview) fail(FailureCode.CHANGED, "Deletion preview expired or mismatched")
        val sources = validateSources(tab(preview.tab))
        if (sources != saved.sources) fail(FailureCode.CHANGED, "Selection changed after deletion preview")
        when (val submitted = files.submit(OperationRequest.Delete(PermanentDeletionConsent(sources, Instant.now(), saved.recursiveScope?.toList())))) {
            is Outcome.Success -> submitted.value
            is Outcome.Failed -> throw WorkspaceError(submitted.failure)
        }
    }
    /** The destination is another tab's confirmed directory, never its pending target. */
    suspend fun transferSelection(from: TabId, to: TabId, move: Boolean, options: TransferOptions = TransferOptions()): Outcome<JobId> = guarded {
        val sources = validateSources(tab(from)); val target = tab(to)
        val destination = target.state.navigation.current
        val identity = target.listing.directoryIdentity
        if (target.listing.location != destination || target.listing.status != ListingStatus.COMPLETE || identity == null)
            fail(FailureCode.UNSUPPORTED, "Refresh the chosen destination to obtain strong directory identity")
        val binding = DirectoryBinding(identity)
        val request = if (move) OperationRequest.Move(sources, destination, options, binding) else OperationRequest.Copy(sources, destination, options, binding)
        when (val submitted = files.submit(request)) { is Outcome.Success -> submitted.value; is Outcome.Failed -> throw WorkspaceError(submitted.failure) }
    }
    /** Stateless delegation: this controller has no fake queue, engine ownership or replay log.
     * Delete uses the evidence-bound preview API. Other callers must supply exact core requests. */
    suspend fun submit(request: OperationRequest): Outcome<JobId> = guarded {
        if (request is OperationRequest.Delete) fail(FailureCode.INVALID_INPUT, "Use explicit permanent-deletion preview")
        when (val submitted = files.submit(request)) { is Outcome.Success -> submitted.value; is Outcome.Failed -> throw WorkspaceError(submitted.failure) }
    }
    suspend fun jobs(): Outcome<List<JobSnapshot>> = guarded {
        when (val result = files.jobs()) { is Outcome.Success -> result.value; is Outcome.Failed -> throw WorkspaceError(result.failure) }
    }
    suspend fun controlJob(id: JobId, control: JobControl): Outcome<Unit> = guarded {
        when (val result = files.controlJob(id, control)) { is Outcome.Success -> result.value; is Outcome.Failed -> throw WorkspaceError(result.failure) }
    }
    /** Caller owns observation, not the job. No mutex is held over a long-lived observer. */
    suspend fun observeJob(id: JobId, emit: suspend (JobSnapshot) -> Unit): Outcome<Unit> {
        val usable = guarded { Unit }; if (usable is Outcome.Failed) return usable
        return files.observeJob(id, emit)
    }

    suspend fun putBookmark(bookmark: Bookmark): Outcome<Unit> = guarded {
        val values = mutable.value.bookmarks.filter { it.id != bookmark.id } + bookmark
        if (values.size > limits.maxBookmarks) fail(FailureCode.INVALID_INPUT, "Bookmark limit reached")
        persist(mutable.value.copy(bookmarks = values))
    }
    suspend fun removeBookmark(id: String): Outcome<Unit> = guarded { persist(mutable.value.copy(bookmarks = mutable.value.bookmarks.filter { it.id != id })) }
    suspend fun openBookmark(tab: TabId, id: String): Outcome<ScanTask> = guarded {
        val bookmark = mutable.value.bookmarks.find { it.id == id } ?: fail(FailureCode.NOT_FOUND, "Bookmark not found")
        startLocked(tab, bookmark.location, true, {})
    }
    suspend fun setDefaults(settings: ViewSettings): Outcome<Unit> = guarded { persist(mutable.value.copy(defaults = settings)) }
    suspend fun setOverrides(id: TabId, overrides: ViewOverrides): Outcome<Unit> = guarded {
        val t = tab(id); persist(replace(mutable.value, t.copy(state = t.state.copy(viewOverrides = overrides))))
    }
    suspend fun resetOverrides(id: TabId): Outcome<Unit> = setOverrides(id, ViewOverrides())
    /** null tab edits global defaults. Parse before mutation; malformed input retains the ACTUAL
     * previous format, including a tab's inherited/overridden value, not a default substitute. */
    suspend fun editTimestampFormat(id: TabId?, pattern: String): Outcome<Unit> = guarded {
        val format = when (val parsed = StrftimeFormat.parse(pattern)) {
            is Outcome.Success -> parsed.value; is Outcome.Failed -> throw WorkspaceError(parsed.failure)
        }
        if (id == null) persist(mutable.value.copy(defaults = mutable.value.defaults.copy(timestampFormat = format)))
        else { val t = tab(id); persist(replace(mutable.value, t.copy(state = t.state.copy(viewOverrides = t.state.viewOverrides.copy(timestampFormat = format))))) }
    }
    suspend fun savePreset(name: String, from: TabId? = null): Outcome<Unit> = guarded {
        if (name.isBlank()) fail(FailureCode.INVALID_INPUT, "Preset name required")
        val settings = if (from == null) mutable.value.defaults else tab(from).state.viewOverrides.resolve(mutable.value.defaults)
        val values = mutable.value.presets.filter { it.name != name } + ViewPreset(name, settings)
        if (values.size > limits.maxPresets) fail(FailureCode.INVALID_INPUT, "Preset limit reached")
        persist(mutable.value.copy(presets = values))
    }
    suspend fun applyPreset(id: TabId, name: String): Outcome<Unit> = guarded {
        val preset = mutable.value.presets.find { it.name == name } ?: fail(FailureCode.NOT_FOUND, "Preset not found")
        val t = tab(id); persist(replace(mutable.value, t.copy(state = t.state.copy(viewOverrides = preset.applyToTab()))))
    }
    suspend fun removePreset(name: String): Outcome<Unit> = guarded { persist(mutable.value.copy(presets = mutable.value.presets.filter { it.name != name })) }
    /** Cancels/joins only owned scans and releases the store. Injected jobs, FileWorkspace and any
     * independently retained terminal work remain under their actual owners. Idempotent. */
    suspend fun shutdown() = withContext(NonCancellable + Dispatchers.IO) {
        mutex.withLock {
            if (!closed) {
                closed = true; previews.clear()
                val failure = Failure(FailureCode.CANCELLED, "Workspace owner shut down")
                val tabs = mutable.value.tabs.map { t ->
                    val run = runs[t.state.id]
                    if (run == null) t else if (run.navigation == null) t.copy(listing = failedListing(run.listing, failure))
                    else t.copy(state = TabNavigation.failed(t.state, run.navigation, failure).tab,
                        navigationAttempt = failedListing(run.listing, failure))
                }
                mutable.value = mutable.value.copy(tabs = tabs, unavailable = failure)
                terminal?.detach(this@WorkspaceController)
                scope.cancel()
            }
        }
        scope.coroutineContext[Job]!!.join()
        mutex.withLock { store.close() }
    }
}
