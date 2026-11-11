// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.runtime

import android.content.Context
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.terminal.*
import dev.muntedcrocodile.filexplorer.workspace.*

sealed interface TerminalSelection {
    data class Active(val tab: TabId) : TerminalSelection
    data class Held(val originalTab: TabId, val session: SessionId) : TerminalSelection
}
data class TerminalRoute(val selection: TerminalSelection, val originalTab: TabId,
    val session: SessionId, val binding: ShellBinding, val owner: ShellOwner?,
    val observedAt: NativePosition?, val held: Boolean, val custody: String)

/** Application-lifetime custody. Construction does no filesystem IO or shell launch.
 * No View, Activity, caller-provided lease, shutdown, replacement or generic kill API. */
class ApplicationTerminals internal constructor(val driver: SameShellWorkspaceDriver,
    private val engines: (SessionId) -> TerminalEngine?) {
    companion object {
        @Volatile private var instance: ApplicationTerminals? = null
        fun get(context: Context): ApplicationTerminals = instance ?: synchronized(this) {
            instance ?: run {
                val t = LocalTerminalSessions.get(context.applicationContext)
                ApplicationTerminals(SameShellWorkspaceDriver(t, t::latest, t::nextNativeId,
                    t::directoryCommit, t::resumeAttachment), t::engine).also { instance = it }
            }
        }
    }
    private fun <T> refused(reason: String): Outcome<T> = Outcome.Failed(Failure(FailureCode.UNSUPPORTED, reason))
    /** Private model supplies its actual controller snapshot; public facts are not new ownership. */
    internal fun route(workspace: WorkspaceSnapshot?, selection: TerminalSelection): Outcome<TerminalRoute> {
        if (selection is TerminalSelection.Active) {
            val tab = workspace?.tabs?.firstOrNull { it.state.id == selection.tab }
                ?: return refused("No active confirmed tab")
            tab.heldTerminal?.let { return refused("Original source retained: ${it.reason}; explicitly view held source") }
            val unavailable = tab.state.terminal as? TerminalAvailability.Unavailable
            if (unavailable != null) {
                val reason = when(tab.state.navigation.current) {
                    is Location.Document -> "Document providers cannot serve a genuine shell"
                    is Location.Archive -> "Archive members cannot serve a genuine shell"
                    is Location.Remote -> "No admitted SSH PTY/shell and path mapping; file access is not terminal access"
                    is Location.Local -> if(tab.state.shell==ShellSessionState.Absent) "Local terminal is not enabled; use Enable local terminal" else unavailable.explanation
                }
                return refused(reason)
            }
        }
        val original = when (selection) { is TerminalSelection.Active -> selection.tab; is TerminalSelection.Held -> selection.originalTab }
        val session = when (val value = driver.sourceSession(original)) { is Outcome.Success -> value.value; is Outcome.Failed -> return value }
        val source = driver.heldSource(original) ?: return refused("Source mapping unknown; retained owner requires attention")
        if (source.session != session.id) return refused("Original source registry identity changed")
        if (selection is TerminalSelection.Held) {
            if (selection.session != session.id) return refused("Held session no longer matches original tab")
            return Outcome.Success(TerminalRoute(selection, original, session.id, source.binding, source.owner, source.observedAt, true, source.reason))
        }
        if (workspace?.unavailable != null) return refused("File runtime unavailable; explicitly view retained source instead")
        val tab = workspace?.tabs?.firstOrNull { it.state.id == original } ?: return refused("Current tab unavailable")
        if (workspace.active != original || tab.heldTerminal != null) return refused("Source is not attached to the active explorer location")
        val live = tab.state.shell as? ShellSessionState.Live ?: return refused("No issuer-confirmed live attachment")
        val available = tab.state.terminal as? TerminalAvailability.Available ?: return refused((tab.state.terminal as TerminalAvailability.Unavailable).explanation)
        val location = when (val binding = available.binding) { is ShellBinding.Local -> binding.directory; is ShellBinding.Ssh -> binding.directory }
        if (live.id != session.id || live.owner != source.owner || location != tab.state.navigation.current)
            return refused("Source observation differs from confirmed explorer; awaiting ordered reconciliation")
        return Outcome.Success(TerminalRoute(selection, original, session.id, available.binding, live.owner, tab.state.navigation.lastObservedShell?.takeIf { (it.address as? AddressEvidence.Known)?.binding == available.binding }?.at, false, "Issuer-confirmed attachment; cwd is last ordered observation, never SAFE"))
    }
    /** Main thread only. Lookup is repeated against the exact registry before every bind/action. */
    internal fun engine(workspace: WorkspaceSnapshot?, selection: TerminalSelection): Outcome<Pair<TerminalRoute, TerminalEngine>> =
        when (val route = route(workspace, selection)) {
            is Outcome.Failed -> route
            is Outcome.Success -> engines(route.value.session)?.takeIf { it.session.id == route.value.session }?.let { Outcome.Success(route.value to it) }
                ?: refused("Original retained emulator is unavailable; no replacement shell")
        }
}
