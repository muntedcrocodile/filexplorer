// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.workspace

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Application-lifetime adapter around the ACTUAL issuer. Never owned by file-runtime shutdown.
 * Callbacks supply capabilities, not authority: every returned token is issuer-resolved again. */
class SameShellWorkspaceDriver(
    val owner: TerminalOwner,
    private val latest: (SessionLease) -> Outcome<CwdObservation>,
    private val nextId: (SessionLease) -> Outcome<Long>,
    private val commit: (TabId, DirectoryOperationToken) -> Outcome<NavigationCommitToken>,
    private val resumeAttachment: suspend (TabId, SessionLease, Location) -> Outcome<InitialAttachmentToken>,
) {
    private val gate = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bindings = mutableMapOf<TabId, Binding>()
    private val openings = mutableSetOf<TabId>()
    private val closedOpenings = mutableSetOf<TabId>()
    private val ingress = TerminalNavigationIngress(owner, owner)
    private val custodyView = MutableStateFlow<List<HeldTerminalSource>>(emptyList())
    /** Display facts only. This conflated view is never receipt/navigation authority. */
    val custody: StateFlow<List<HeldTerminalSource>> = custodyView.asStateFlow()
    private fun publishCustody() { custodyView.value = heldSources() }
    internal class Operation(val request: DirectoryRequestFacts) {
        val admitted = CompletableDeferred<DirectoryOperationToken>()
        var token: DirectoryOperationToken? = null
        var status: DirectoryStatus = DirectoryStatus.Sent
        var accepted = false
        var ackSent = false
        var cancelRequested = false
        var cancelSent = false
    }
    private class Subscriber(val identity: Any, val receive: suspend (OwnerEvent) -> Boolean, val unavailable: suspend (String) -> Unit)
    private class Binding(val tab: TabId, val lease: SessionLease, val session: TerminalSession) {
        var subscriber: Subscriber? = null
        var operation: Operation? = null
        var shadow: TabState? = null // established only by the injected issuer ingress
        var cursor = 0L
        var failure: String? = null
        var closedTab = false
        var job: Job? = null
    }
    private fun <T> refused(message: String): Outcome<T> = Outcome.Failed(Failure(FailureCode.UNSUPPORTED, message))
    private fun binding(tab: TabId) = synchronized(gate) { bindings[tab] }
    internal fun hasSource(tab: TabId) = synchronized(gate) { tab in bindings || tab in openings }
    internal fun pending(tab: TabId): Boolean = synchronized(gate) { bindings[tab]?.operation != null }
    /** Display facts identify the original session; they are never input/navigation authority. */
    fun heldSource(tab: TabId, reason: String = "Actual source retained; destination is not attached"): HeldTerminalSource? {
        val b = binding(tab) ?: return null
        val observed = (latest(b.lease) as? Outcome.Success)?.value
        val known = observed?.address as? AddressEvidence.Known
        val mapped = known?.binding ?: (b.shadow?.terminal as? TerminalAvailability.Available)?.binding ?: return null
        return synchronized(gate) { HeldTerminalSource(tab, b.session.id, mapped, observed?.at?.owner, b.operation?.request?.navigation, b.failure ?: reason, observed?.at) }
    }
    fun heldSources(): List<HeldTerminalSource> = synchronized(gate) { bindings.keys.toList() }.mapNotNull { heldSource(it) }
    /** Actual session identity for a future visible held-source surface, never route by explorer path. */
    fun sourceSession(tab: TabId): Outcome<TerminalSession> = binding(tab)?.let { owner.session(it.lease) } ?: refused("No source lease")

    internal suspend fun attach(tab: TabId, location: Location, size: TerminalSize, consumer: Any,
        receive: suspend (OwnerEvent) -> Boolean, unavailable: suspend (String) -> Unit): Outcome<InitialAttachmentToken> {
        if (location !is Location.Local) return refused("No genuine document/remote shell integration")
        val existing = synchronized(gate) {
            val b = bindings[tab]
            if (b?.subscriber?.identity?.let { it !== consumer } == true || b?.closedTab == true || tab in openings)
                return refused("Tab already held by another controller/close/open operation")
            if (b == null) {
                if (bindings.size + openings.size >= 64) return refused("Terminal tab capacity; retained contexts never evicted")
                openings.add(tab)
            }
            b
        }
        // Owner registration/open is application-owned even if caller loses returned result.
        return withContext(NonCancellable) {
            try {
                val b = existing ?: when (val opened = owner.openLease(ShellBinding.Local(location), size)) {
                    is Outcome.Failed -> return@withContext opened
                    is Outcome.Success -> {
                        val session = when (val result = owner.session(opened.value)) {
                            is Outcome.Failed -> return@withContext result
                            is Outcome.Success -> result.value
                        }
                        Binding(tab, opened.value, session).also { synchronized(gate) { it.closedTab = tab in closedOpenings; bindings[tab] = it } }
                    }
                }
                synchronized(gate) { if (!b.closedTab) b.subscriber = Subscriber(consumer, receive, unavailable) }
                val token = if (b.closedTab || b.failure != null) refused("Source custody retained; bootstrap/recovery unavailable")
                    else if (existing == null) owner.initialAttachment(tab, b.lease, location)
                    else if (pending(tab)) refused("Pending/UNKNOWN/final outcome held; no implicit reattachment")
                    else resumeAttachment(tab, b.lease, location)
                synchronized(gate) { if (b.job == null) b.job = scope.launch { observe(b) } }
                publishCustody()
                token
            } finally { synchronized(gate) { openings.remove(tab); closedOpenings.remove(tab) } }
        }
    }
    internal fun attached(tab: TabState, token: InitialAttachmentToken): TabState {
        if (synchronized(gate) { bindings[tab.id]?.failure != null || bindings[tab.id]?.closedTab == true }) return tab
        val result = ingress.attached(tab, token).tab
        if (result.shell is ShellSessionState.Live) synchronized(gate) { bindings[tab.id]?.shadow = result }
        return result
    }
    internal fun observed(tab: TabState, token: ObservationToken, held: Boolean): TabState {
        val b = binding(tab.id) ?: return tab
        val source = if (held) synchronized(gate) { b.shadow } ?: return tab else tab
        val result = ingress.observed(source, token).tab
        synchronized(gate) { b.shadow = result }
        return if (held) tab else result
    }
    internal fun confirmed(tab: TabState): TabState {
        val b = binding(tab.id) ?: return tab
        val operation = synchronized(gate) { b.operation } ?: return tab
        val token = operation.token ?: return tab
        val capability = (commit(tab.id, token) as? Outcome.Success)?.value ?: return tab
        val result = ingress.confirmed(tab, capability).tab
        if (result.navigation.pending == null && result.navigation.current == Location.Local(operation.request.target))
            synchronized(gate) { b.shadow = result }
        return result
    }
    internal fun operation(tab: TabId): Operation? = synchronized(gate) { bindings[tab]?.operation }
    internal suspend fun navigate(tab: TabId, navigation: NavigationRequestId, target: Location): Outcome<Unit> {
        val b = binding(tab) ?: return refused("No actual source lease")
        if (target !is Location.Local) return refused("Cross-context saga unsupported")
        val observation = when (val result = latest(b.lease)) { is Outcome.Success -> result.value; is Outcome.Failed -> return result }
        val known = observation.address as? AddressEvidence.Known ?: return refused("Unknown source mapping")
        val expected = synchronized(gate) { (b.shadow?.shell as? ShellSessionState.Live)?.owner }
        if (observation.at.owner != expected || observation.at.owner.role == OwnerRole.RETAINED) return refused("Source owner changed; explicit reconciliation required")
        val id = when (val result = nextId(b.lease)) { is Outcome.Success -> result.value; is Outcome.Failed -> return result }
        val op = Operation(DirectoryRequestFacts(navigation, id, observation.at, known, target.navigationPath))
        synchronized(gate) {
            if (b.operation != null || b.closedTab || b.failure != null) return refused("Unsettled/UNKNOWN source outcome held")
            b.operation = op
        }
        return try {
            when (val result = owner.enqueue(b.lease, op.request)) {
                is Outcome.Success -> {
                    synchronized(gate) { op.token = result.value }; op.admitted.complete(result.value)
                    val cancel = synchronized(gate) { if (op.cancelRequested && !op.cancelSent) { op.cancelSent = true; true } else false }
                    if (cancel) owner.cancel(result.value)
                    Outcome.Success(Unit)
                }
                is Outcome.Failed -> {
                    op.admitted.completeExceptionally(IllegalStateException("No admitted operation"))
                    synchronized(gate) { op.status = DirectoryStatus.Unknown("Admission failed; send/effect may be uncertain"); b.failure = "Admission failed; actual owner knowledge retained" }; result
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { synchronized(gate) { b.failure = "Admission delivery uncertain; source held" }; refused("Admission uncertain; no replay") }
    }
    internal fun requestCancel(tab: TabId) {
        val op = operation(tab) ?: return
        val token = synchronized(gate) {
            if (op.status is DirectoryStatus.Final || op.status is DirectoryStatus.Refused) return
            op.cancelRequested = true
            if (op.cancelSent) null else op.token?.also { op.cancelSent = true }
        }
        if (token != null) scope.launch { owner.cancel(token) }
    }
    /** Call only after controller publication/durability, or explicit no-effect outcome handling. */
    internal fun accepted(tab: TabId, navigation: NavigationRequestId) {
        val b = binding(tab) ?: return
        val op = synchronized(gate) { b.operation?.takeIf { it.request.navigation == navigation }?.also { it.accepted = true } } ?: return
        scope.launch { acknowledge(b, op) }
    }
    internal fun reconcile(tab: TabId) { binding(tab)?.let { b -> scope.launch { owner.refresh(b.lease) } } }
    private suspend fun acknowledge(b: Binding, op: Operation) {
        val token = synchronized(gate) {
            if (b.operation !== op || !op.accepted || op.ackSent) return
            val final = op.status as? DirectoryStatus.Final ?: return
            if (owner.resolve(final.receipt, op.request) !is Outcome.Success) return
            op.ackSent = true; final.receipt
        }
        // Journalled final remains in owner even if ACK is lost. No closed-channel retry.
        owner.consume(token)
    }
    private suspend fun observe(b: Binding) {
        try {
            val result = owner.observeOwner(b.lease, b.cursor) { event ->
                val op = synchronized(gate) { b.operation }
                if (event is OwnerEvent.Directory && op != null) {
                    val admitted = op.admitted.await()
                    if (event.operation !== admitted) throw IllegalStateException("Unadmitted directory event")
                    synchronized(gate) { op.status = event.status }
                    // Preserve actual event order; final authority is resolved separately.
                }
                if (event is OwnerEvent.ControlLost) synchronized(gate) { b.failure = event.reason; if (op != null && op.status !is DirectoryStatus.Final && op.status !is DirectoryStatus.Refused) op.status = DirectoryStatus.Unknown(event.reason) }
                if (event is OwnerEvent.ParentExited) synchronized(gate) { b.failure = "Parent exited; descendant custody retained" }
                val subscriber = synchronized(gate) { b.subscriber }
                var handled = false
                try { if (subscriber != null) handled = subscriber.receive(event) } catch (_: Exception) {
                    synchronized(gate) { b.failure = "Controller publication failed; outcomes retained" }
                }
                if (event is OwnerEvent.Observed) owner.retireObservation(event.token)
                synchronized(gate) { b.cursor = event.cursor }
                if (event is OwnerEvent.Directory && op != null && handled) {
                    synchronized(gate) { op.accepted = true }
                    when (op.status) {
                        is DirectoryStatus.Final -> acknowledge(b, op)
                        is DirectoryStatus.Refused -> if (owner.retire(op.admitted.await()) is Outcome.Success)
                            synchronized(gate) { if (b.operation === op) b.operation = null }
                        else -> Unit
                    }
                }
                if (event is OwnerEvent.ConsumeReported && op?.request?.nativeId == event.nativeId && op.accepted) {
                    if (owner.retire(op.admitted.await()) is Outcome.Success) synchronized(gate) { if (b.operation === op) b.operation = null }
                }
                publishCustody()
            }
            if (result is Outcome.Failed) deliveryLost(b, "Owner observer unavailable: ${result.failure.message}")
        } catch (_: Exception) { deliveryLost(b, "Ordered owner delivery lost; source/outcomes retained") }
    }
    private suspend fun deliveryLost(b: Binding, reason: String) {
        val subscriber = synchronized(gate) {
            b.failure = reason
            b.operation?.let { if (it.status !is DirectoryStatus.Final && it.status !is DirectoryStatus.Refused) it.status = DirectoryStatus.Unknown(reason) }
            b.subscriber
        }
        publishCustody()
        try { subscriber?.unavailable?.invoke(reason) } catch (_: Exception) { /* custody and final remain held */ }
    }
    internal fun detach(consumer: Any, tab: TabId? = null, close: Boolean = false) {
        synchronized(gate) {
            if (close && tab in openings) closedOpenings.add(tab!!)
            bindings.values.filter { (tab == null || it.tab == tab) && it.subscriber?.identity === consumer }.forEach {
            it.subscriber = null; if (close) it.closedTab = true
        } }
        if (tab != null && close) requestCancel(tab)
        publishCustody()
    }
}
