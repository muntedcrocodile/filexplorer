// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.terminal.ShellSession
import dev.muntedcrocodile.filexplorer.terminal.SshSessions
import dev.muntedcrocodile.filexplorer.terminal.TerminalPane
import dev.muntedcrocodile.filexplorer.terminal.TerminalRegistry
import dev.muntedcrocodile.filexplorer.terminal.changes
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import dev.muntedcrocodile.filexplorer.workspace.remoteOrigin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Entry points into feature packages (editor, remote, terminal). */
object FeatureScreens {
    @Composable
    fun Editor(location: Location, tabId: String?, onClose: () -> Unit) =
        dev.muntedcrocodile.filexplorer.editor.EditorScreen(location, tabId, onClose)

    @Composable
    fun Connections(screen: Overlay.Connections, onClose: () -> Unit) {
        dev.muntedcrocodile.filexplorer.remote.ConnectionsScreen(screen, onOpen = { loc ->
            onClose()
            val tab = Workspace.state.value.activeTab
            if (tab != null) Workspace.navigate(tab.id, loc) else Workspace.openTab(loc)
            AppState.leaveSettings()
        }, onClose = onClose)
    }

    @Composable
    fun Drafts(onClose: () -> Unit) = dev.muntedcrocodile.filexplorer.editor.DraftsScreen(
        onOpen = { loc -> onClose(); AppState.push(Overlay.Editor(loc)) }, onClose = onClose)

    @Composable
    fun GlobalHosts() {
        dev.muntedcrocodile.filexplorer.remote.RemotePromptHost()
        dev.muntedcrocodile.filexplorer.remote.LocalNetworkPromptHost()
        ConsentHost()
        dev.muntedcrocodile.filexplorer.archive.ArchiveJobPasswordHost()
    }

    /** Remote (SSH) terminals; local ones are handled by [Integration.shellDirectory]. */
    fun terminalAvailable(location: Location?): Boolean =
        location is Location.Remote && Remote.store.matches(location) &&
            Remote.shellAvailability(location.connectionId) != false

    /** The folder of the local shell that the terminal page shows for this location, or null if it shows none. */
    @Composable
    internal fun localShellDirectory(location: Location): String? =
        if (unavailable(location) || terminalAvailable(location)) null else Integration.shellDirectory(location).first

    /** One-line shell status for the tabs drawer. */
    fun terminalState(tabId: String): String? {
        val s = TerminalRegistry.get(tabId) ?: return null
        return if (s.exitCode.value != null) "Shell exited" else s.cwd.value?.let { "Shell in $it" } ?: "Shell open"
    }

    /** [low]: the terminal needs what little height there is. */
    @Composable
    fun Terminal(tabId: String, location: Location, low: Boolean) {
        if (unavailable(location)) {
            RebindLocation(location) { Workspace.rebind(tabId, location, it); AppState.page = Page.EXPLORE }
            return
        }
        if (location is Location.Remote && terminalAvailable(location)) {
            var asking by remember(tabId, location.connectionId, location.fingerprint) {
                mutableStateOf(SshSessions.endsLiveShell(SshSessions.get(tabId), location))
            }
            if (asking) ReplaceSshShellDialog(location, onCancel = { AppState.page = Page.EXPLORE }) {
                SshSessions.close(tabId)
                asking = false
            } else dev.muntedcrocodile.filexplorer.terminal.SshTerminalPane(tabId, location, Modifier.fillMaxSize(), low)
            return
        }
        val (dir, reason) = Integration.shellDirectory(location)
        if (dir == null) {
            // Never show another location's interpreter here; a shell started earlier keeps running.
            Column(Modifier.fillMaxSize().background(Fx.bg).padding(12.dp)) {
                Text("Terminal unavailable for this location", color = Fx.warn, fontSize = 13.sp, modifier = Modifier.semantics { heading() })
                Text(reason ?: "", color = Fx.muted, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
                if (liveShells(tabId).local) Text("This tab's shell is still running and will reappear when the tab is back in a local folder.",
                    color = Fx.muted, fontSize = 11.sp, modifier = Modifier.padding(top = 8.dp))
            }
            return
        }
        TerminalPane(tabId, dir, onCwdChanged = {}, modifier = Modifier.fillMaxSize(), low = low, onShown = { observe(it, tabId) })
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val observers = mutableMapOf<String, Pair<ShellSession, Job>>()

    private fun observe(session: ShellSession, id: String) {
        if (observers[id]?.first === session) return
        observers.remove(id)?.second?.cancel()
        val job = scope.launch {
            session.changes().collect {
                if (TerminalRegistry.get(id) === session) report(id, session)
            }
        }
        observers[id] = session to job
    }

    // Re-read the latest snapshot on Main. A queued emission may predate another request.
    private fun report(id: String, session: ShellSession) {
        val waiting = session.pendingCd.value != null
        val connected = session.syncAvailable.value && session.exitCode.value == null
        Workspace.shellReport(id, waiting, session.cwd.value, connected)
    }

    /** The local path each tab last asked its shell for. A rejection is always about that one. */
    private val requested = mutableMapOf<String, String>()

    fun wireTerminal() {
        // Start on the next Main dispatch, after feature registration. SSH sessions
        // outlive their pane and are keyed by tab, even after a tab changes folders.
        scope.launch {
            var previous = Remote.store.connections.value.associate { it.id to it.fingerprint }
            Remote.store.connections.collect { profiles ->
                val current = profiles.associate { it.id to it.fingerprint }
                if (current != previous) {
                    AppState.forgetSearches { previous[it] != current[it] }
                    // The profile is already saved or removed, so there is nothing left to ask.
                    val ended = mutableListOf<String>()
                    for (tab in Workspace.state.value.tabs) {
                        val ssh = SshSessions.get(tab.id)
                        if (ssh != null && previous[ssh.connectionId] != current[ssh.connectionId]) {
                            if (ssh.isLive) ended += tab.location.name
                            SshSessions.close(tab.id)
                        }
                        val origin = tab.location.remoteOrigin() ?: continue
                        if (previous[origin.connectionId] != current[origin.connectionId]) {
                            AppState.clearSelection(tab.id)
                            Integration.cancelAdmission(tab.id)
                            Workspace.refresh(tab.id)
                        }
                    }
                    if (ended.isNotEmpty()) AppState.show(endedShellsMessage(ended))
                    previous = current
                }
            }
        }

        Workspace.requestShell = { id, path ->
            val session = TerminalRegistry.get(id)
            if (session == null || session.exitCode.value != null || !session.syncAvailable.value) false
            else {
                observe(session, id)
                requested[id] = path
                session.requestCd(path)
                // An immediate rejection or an already-confirmed cwd may emit nothing.
                report(id, session)
                true
            }
        }
        Workspace.onRejected = { AppState.show(shellStayedMessage(requested.remove(it), TerminalRegistry.get(it)?.lastCdError?.value)) }
        Workspace.onNavigate = { Integration.cancelAdmission(it); AppState.clearSelection(it) }
        Workspace.closeListeners += { id ->
            observers.remove(id)?.second?.cancel()
            requested.remove(id)
            Integration.cancelAdmission(id)
            AppState.closed(id)
            TerminalRegistry.close(id)
            SshSessions.close(id)
            dev.muntedcrocodile.filexplorer.archive.ArchivePasswords.closeTab(id)
        }
    }

    @Composable
    private fun Placeholder(title: String, text: String, onClose: () -> Unit) {
        Column(Modifier.fillMaxSize().background(Fx.bg)) {
            OverlayHeader(title, onClose)
            Text(text, color = Fx.muted, fontSize = 12.sp, modifier = Modifier.padding(12.dp))
        }
    }
}
