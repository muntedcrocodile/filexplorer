package dev.muntedcrocodile.filexplorer.core

@JvmInline value class TabId(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class NavigationRequestId(val value: String) { init { require(value.isNotBlank()) } }
data class Selection(val locations: Set<Location> = emptySet())
data class PendingNavigation(val id: NavigationRequestId, val target: Location, val sessionId: SessionId?,
    val sourceOwner: ShellOwner? = null, val sourceIntentGeneration: Long? = null)
data class NavigationState(
    val current: Location,
    val history: List<Location> = listOf(current),
    val pending: PendingNavigation? = null,
    val lastFailure: Failure? = null,
    val lastShellSequence: Long = -1,
    val lastObservedShell: CwdObservation? = null,
)
data class TabState(
    val id: TabId,
    val navigation: NavigationState,
    val selection: Selection = Selection(),
    val viewOverrides: ViewOverrides = ViewOverrides(),
    val terminal: TerminalAvailability,
    val shell: ShellSessionState = ShellSessionState.Absent,
)
sealed interface NavigationEffect {
    data class ValidateExplorerDirectory(val request: PendingNavigation) : NavigationEffect
    /** Same-context: request real shell cwd change. Cross-context: wait for the old shell's
     * safe boundary, then probe/attach the destination or disable Terminal. No stdin injection.
     */
    data class CoordinateAtShellBoundary(val request: PendingNavigation) : NavigationEffect
    data class CancelPending(val request: PendingNavigation) : NavigationEffect
    data class RefreshTerminalAvailability(val location: Location) : NavigationEffect
}
data class NavigationTransition(val tab: TabState, val effects: List<NavigationEffect> = emptyList())

/** Pure application state machine. Integrations supply validated directory results and
 * authenticated, monotonically sequenced parent-shell boundary reports, never parsed prompts.
 * IDs must be unique per tab. A failed request preserves location/history/selection.
 */
object TabNavigation {
    fun request(tab: TabState, id: NavigationRequestId, target: Location): NavigationTransition {
        if (tab.navigation.pending != null) return NavigationTransition(tab) // one request at a time
        if (target == tab.navigation.current) return NavigationTransition(tab)
        val live = tab.shell as? ShellSessionState.Live
        val shellRequired = tab.terminal is TerminalAvailability.Available
        if (shellRequired && live == null) {
            return NavigationTransition(tab.copy(navigation = tab.navigation.copy(
                lastFailure = Failure(FailureCode.DISCONNECTED, "A live shell must acknowledge navigation", target),
            )))
        }
        val pending = PendingNavigation(id, target, if (shellRequired) live!!.id else null, live?.owner)
        val effect = if (shellRequired) NavigationEffect.CoordinateAtShellBoundary(pending)
            else NavigationEffect.ValidateExplorerDirectory(pending)
        return NavigationTransition(tab.copy(navigation = tab.navigation.copy(pending = pending, lastFailure = null)), listOf(effect))
    }

    /** Explorer-only confirmation is valid solely for requests made without an available shell. */
    fun explorerConfirmed(tab: TabState, id: NavigationRequestId, actual: Location): NavigationTransition {
        val pending = tab.navigation.pending ?: return NavigationTransition(tab)
        if (pending.id != id || pending.sessionId != null || actual != pending.target) return NavigationTransition(tab)
        // Until the platform probe finishes, disable Terminal rather than expose a stale session.
        return commit(tab.copy(terminal = TerminalAvailability.Unavailable(
            ShellUnavailableReason.INTEGRATION_UNAVAILABLE, "Checking terminal availability",
        ), shell = ShellSessionState.Absent), actual)
    }

    fun failed(tab: TabState, id: NavigationRequestId, failure: Failure): NavigationTransition {
        if (tab.navigation.pending?.id != id) return NavigationTransition(tab)
        return NavigationTransition(tab.copy(navigation = tab.navigation.copy(pending = null, lastFailure = failure)))
    }

    /** Legacy public facts are intentionally not commit authority. */
    @Deprecated("Use the injected TerminalNavigationIngress and issuer token")
    fun shellConfirmed(tab: TabState, sessionId: SessionId, sequence: Long, actual: Location,
        requestId: NavigationRequestId? = null, mappedBinding: ShellBinding? = null): NavigationTransition = NavigationTransition(tab)

    @Deprecated("Use the injected TerminalNavigationIngress and issuer token")
    fun contextConfirmed(tab: TabState, id: NavigationRequestId, previousSessionId: SessionId, boundarySequence: Long,
        terminal: TerminalAvailability, shell: ShellSessionState): NavigationTransition = NavigationTransition(tab)

    /** Process replacement/disconnect invalidates acknowledgements and preserves confirmed cwd. */
    fun sessionChanged(tab: TabState, session: ShellSessionState): NavigationTransition {
        if (session is ShellSessionState.Live && (tab.shell as? ShellSessionState.Live)?.id == session.id) {
            return NavigationTransition(tab.copy(shell = session))
        }
        val pending = tab.navigation.pending
        val sameSession = sessionIdentity(tab.shell) != null && sessionIdentity(tab.shell) == sessionIdentity(session)
        return NavigationTransition(tab.copy(shell = session, navigation = tab.navigation.copy(
            pending = null, lastShellSequence = if (sameSession) tab.navigation.lastShellSequence else -1,
        )), pending?.let { listOf(NavigationEffect.CancelPending(it)) } ?: emptyList())
    }

    private fun sessionIdentity(state: ShellSessionState): SessionId? = when (state) {
        is ShellSessionState.Live -> state.id
        is ShellSessionState.Disconnected -> state.id
        is ShellSessionState.Exited -> state.id
        else -> null
    }

    /** Apply a platform probe only to the current confirmed directory, never to pending UI
     * location text. A real available terminal must already own a live, mapped session.
     */
    fun terminalProbed(tab: TabState, terminal: TerminalAvailability, shell: ShellSessionState): NavigationTransition {
        if (tab.navigation.pending != null) return NavigationTransition(tab)
        when (terminal) {
            is TerminalAvailability.Available -> return NavigationTransition(tab) // requires issuer-backed ingress
            is TerminalAvailability.Unavailable -> if (shell != ShellSessionState.Absent) return NavigationTransition(tab)
        }
        val changed = sessionChanged(tab, shell).tab
        return NavigationTransition(changed.copy(terminal = terminal))
    }

    private fun bindingDirectory(binding: ShellBinding): Location = when (binding) {
        is ShellBinding.Local -> binding.directory
        is ShellBinding.Ssh -> binding.directory
    }

    private fun relocateBinding(binding: ShellBinding, location: Location): ShellBinding? = when {
        binding is ShellBinding.Local && location is Location.Local -> ShellBinding.Local(location)
        // Remote shell path mapping is not necessarily an identity transform. A coordinator
        // must provide a freshly validated mappedBinding or contextConfirmed instead.
        binding is ShellBinding.Ssh && location == binding.directory -> binding
        else -> null
    }

    private fun commit(tab: TabState, location: Location): NavigationTransition {
        val changed = tab.navigation.current != location
        val history = if (changed) tab.navigation.history + location else tab.navigation.history
        return NavigationTransition(tab.copy(
            navigation = tab.navigation.copy(current = location, history = history, pending = null, lastFailure = null),
            selection = if (changed) Selection() else tab.selection,
        ), listOf(NavigationEffect.RefreshTerminalAvailability(location)))
    }
}

/** This instance is injected once by the actual owner/coordinator, never supplied by a UI event.
 * Public facts or tokens from another issuer cannot bypass that retained authority's ledger. */
class TerminalNavigationIngress(private val navigation: NavigationAuthority, private val owner: OwnerAuthority) {
    fun attached(tab: TabState, token: InitialAttachmentToken): NavigationTransition {
        if (tab.navigation.pending != null || tab.shell != ShellSessionState.Absent && tab.shell != ShellSessionState.Starting) return NavigationTransition(tab)
        val issuer = owner as? InitialAttachmentAuthority ?: return NavigationTransition(tab)
        val facts = (issuer.resolveInitial(token, tab.id, tab.navigation.current) as? Outcome.Success)?.value ?: return NavigationTransition(tab)
        val known = facts.observation.address as? AddressEvidence.Known ?: return NavigationTransition(tab)
        val nativeOwner = facts.observation.at.owner
        if (facts.tab != tab.id || directory(known.binding) != tab.navigation.current ||
            facts.shell.owner != nativeOwner || facts.shell.id != nativeOwner.session || nativeOwner.role == OwnerRole.RETAINED) return NavigationTransition(tab)
        return NavigationTransition(tab.copy(terminal = TerminalAvailability.Available(known.binding),
            shell = facts.shell.copy(boundary = ShellBoundary.BUSY),
            navigation = tab.navigation.copy(lastShellSequence = facts.observation.at.sequence, lastObservedShell = facts.observation)))
    }
    fun confirmed(tab: TabState, token: NavigationCommitToken): NavigationTransition {
        val pending = tab.navigation.pending ?: return NavigationTransition(tab)
        val facts = (navigation.resolve(token, tab.id, pending.id) as? Outcome.Success)?.value ?: return NavigationTransition(tab)
        val live = tab.shell as? ShellSessionState.Live ?: return NavigationTransition(tab)
        if (facts.tab != tab.id || facts.request != pending.id || facts.source.session != live.id ||
            live.owner != facts.source || pending.sourceOwner != facts.source || facts.target != pending.target ||
            pending.sourceIntentGeneration?.let { it != facts.sourceIntentGeneration } == true) return NavigationTransition(tab)
        val observation = facts.lastObserved
        if (observation?.at?.owner == live.owner) {
            if (observation.at.sequence < tab.navigation.lastShellSequence) return NavigationTransition(tab)
            // Native CD reports CWD before its final outcome. Resolving the final
            // may reuse that exact tagged observation, never a conflicting peer
            // at the same cursor or a stale observation behind newer evidence.
            if (observation.at.sequence == tab.navigation.lastShellSequence &&
                (observation.operationId == null || observation != tab.navigation.lastObservedShell)) return NavigationTransition(tab)
        }
        when (val terminal = facts.terminal) {
            is TerminalAvailability.Available -> {
                val next = facts.shell as? ShellSessionState.Live ?: return NavigationTransition(tab)
                val known = observation?.address as? AddressEvidence.Known ?: return NavigationTransition(tab)
                if (next.owner != observation.at.owner || known.binding != terminal.binding || directory(known.binding) != facts.target) return NavigationTransition(tab)
            }
            is TerminalAvailability.Unavailable -> if (facts.shell != ShellSessionState.Absent) return NavigationTransition(tab)
        }
        val changed = tab.navigation.current != facts.target
        return NavigationTransition(tab.copy(terminal = facts.terminal, shell = facts.shell,
            navigation = tab.navigation.copy(current = facts.target, pending = null, lastFailure = null,
                history = if (changed) tab.navigation.history + facts.target else tab.navigation.history,
                lastShellSequence = observation?.at?.sequence ?: -1, lastObservedShell = observation),
            selection = if (changed) Selection() else tab.selection))
    }
    fun observed(tab: TabState, token: ObservationToken): NavigationTransition {
        val observation = (owner.resolve(token) as? Outcome.Success)?.value ?: return NavigationTransition(tab)
        val live = tab.shell as? ShellSessionState.Live ?: return NavigationTransition(tab)
        if (observation.at.owner != live.owner || observation.at.owner.session != live.id ||
            observation.at.sequence <= tab.navigation.lastShellSequence) return NavigationTransition(tab)
        val recorded = tab.copy(navigation = tab.navigation.copy(lastShellSequence = observation.at.sequence, lastObservedShell = observation))
        // A CD-tagged observation never settles its pending operation or mints SAFE.
        if (observation.operationId != null) return NavigationTransition(recorded)
        val known = observation.address as? AddressEvidence.Known ?: return NavigationTransition(recorded)
        val binding = (tab.terminal as? TerminalAvailability.Available)?.binding ?: return NavigationTransition(recorded)
        val actual = directory(known.binding)
        val sameContext = binding is ShellBinding.Local && known.binding is ShellBinding.Local ||
            binding is ShellBinding.Ssh && known.binding is ShellBinding.Ssh && binding.directory.endpoint == known.binding.directory.endpoint
        if (!sameContext) return NavigationTransition(tab)
        val changed = actual != tab.navigation.current
        val previous = tab.navigation.lastObservedShell?.address as? AddressEvidence.Known
        val mappingChanged = previous != null && previous != known
        if (!changed && !mappingChanged) return NavigationTransition(recorded.copy(terminal = TerminalAvailability.Available(known.binding)))
        val cancelled = tab.navigation.pending?.let { listOf(NavigationEffect.CancelPending(it)) } ?: emptyList()
        return NavigationTransition(recorded.copy(terminal = TerminalAvailability.Available(known.binding),
            navigation = recorded.navigation.copy(current = actual, pending = null,
                history = if (changed) tab.navigation.history + actual else tab.navigation.history),
            selection = Selection()), cancelled)
    }
    private fun directory(binding: ShellBinding): Location = when (binding) {
        is ShellBinding.Local -> binding.directory
        is ShellBinding.Ssh -> binding.directory
    }
}
