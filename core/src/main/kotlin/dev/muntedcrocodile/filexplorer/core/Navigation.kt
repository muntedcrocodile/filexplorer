package dev.muntedcrocodile.filexplorer.core

@JvmInline value class TabId(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class NavigationRequestId(val value: String) { init { require(value.isNotBlank()) } }
data class Selection(val locations: Set<Location> = emptySet())
data class PendingNavigation(val id: NavigationRequestId, val target: Location, val sessionId: SessionId?)
data class NavigationState(
    val current: Location,
    val history: List<Location> = listOf(current),
    val pending: PendingNavigation? = null,
    val lastFailure: Failure? = null,
    val lastShellSequence: Long = -1,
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
        val pending = PendingNavigation(id, target, if (shellRequired) live!!.id else null)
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

    /** requestId=null is a genuine shell-originated directory change. A newer such change
     * invalidates pending explorer navigation; the transport must cancel its queued request.
     * A mismatched/stale acknowledgement cannot move the explorer or clear a newer request.
     */
    fun shellConfirmed(
        tab: TabState, sessionId: SessionId, sequence: Long, actual: Location,
        requestId: NavigationRequestId? = null,
        mappedBinding: ShellBinding? = null,
    ): NavigationTransition {
        val live = tab.shell as? ShellSessionState.Live ?: return NavigationTransition(tab)
        if (tab.terminal !is TerminalAvailability.Available || live.id != sessionId || sequence <= tab.navigation.lastShellSequence) return NavigationTransition(tab)
        val oldBinding = tab.terminal.binding
        val binding = if (mappedBinding != null) {
            val sameContext = (oldBinding is ShellBinding.Local && mappedBinding is ShellBinding.Local) ||
                (oldBinding is ShellBinding.Ssh && mappedBinding is ShellBinding.Ssh &&
                    oldBinding.directory.endpoint == mappedBinding.directory.endpoint)
            if (!sameContext || bindingDirectory(mappedBinding) != actual) return NavigationTransition(tab)
            mappedBinding
        } else relocateBinding(oldBinding, actual) ?: return NavigationTransition(tab)
        if (requestId != null) {
            val pending = tab.navigation.pending ?: return NavigationTransition(tab)
            if (pending.id != requestId || pending.sessionId != sessionId || pending.target != actual) return NavigationTransition(tab)
        }
        val cancelled = if (requestId == null) tab.navigation.pending?.let { listOf(NavigationEffect.CancelPending(it)) } ?: emptyList() else emptyList()
        val committed = commit(tab.copy(
            terminal = TerminalAvailability.Available(binding),
            shell = live.copy(boundary = ShellBoundary.SAFE),
            navigation = tab.navigation.copy(lastShellSequence = sequence),
        ), actual)
        return committed.copy(effects = cancelled + committed.effects)
    }

    /** A cross-context coordinator supplies the old shell's authenticated safe-boundary
     * sequence and a fully probed destination. It must cancel the old queued request before
     * detaching. This is an integration acknowledgement, never permission to synthesize a shell.
     * An unavailable destination must have no active session. Other live sessions are retained
     * by their owner outside this tab state, rather than shown under the wrong location.
     */
    fun contextConfirmed(
        tab: TabState, id: NavigationRequestId, previousSessionId: SessionId, boundarySequence: Long,
        terminal: TerminalAvailability, shell: ShellSessionState,
    ): NavigationTransition {
        val pending = tab.navigation.pending ?: return NavigationTransition(tab)
        val live = tab.shell as? ShellSessionState.Live ?: return NavigationTransition(tab)
        if (pending.id != id || pending.sessionId != previousSessionId || live.id != previousSessionId || boundarySequence <= tab.navigation.lastShellSequence) return NavigationTransition(tab)
        when (terminal) {
            is TerminalAvailability.Available -> {
                if (shell !is ShellSessionState.Live || bindingDirectory(terminal.binding) != pending.target) return NavigationTransition(tab)
            }
            is TerminalAvailability.Unavailable -> if (shell != ShellSessionState.Absent) return NavigationTransition(tab)
        }
        val nextSequence = if ((shell as? ShellSessionState.Live)?.id == previousSessionId) boundarySequence else -1
        return commit(tab.copy(terminal = terminal, shell = shell,
            navigation = tab.navigation.copy(lastShellSequence = nextSequence)), pending.target)
    }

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
            is TerminalAvailability.Available -> if (bindingDirectory(terminal.binding) != tab.navigation.current || shell !is ShellSessionState.Live) return NavigationTransition(tab)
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
