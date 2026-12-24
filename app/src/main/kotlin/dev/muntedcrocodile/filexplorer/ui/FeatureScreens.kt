// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.terminal.TerminalPane
import dev.muntedcrocodile.filexplorer.terminal.TerminalRegistry
import dev.muntedcrocodile.filexplorer.workspace.Workspace

/** Entry points into feature packages (editor, remote, terminal). */
object FeatureScreens {
    @Composable
    fun Editor(location: Location, tabId: String?, onClose: () -> Unit) =
        dev.muntedcrocodile.filexplorer.editor.EditorScreen(location, tabId, onClose)

    @Composable
    fun Connections(onClose: () -> Unit) {
        dev.muntedcrocodile.filexplorer.remote.ConnectionsScreen(onOpen = { loc ->
            onClose()
            val tab = Workspace.state.value.activeTab
            if (tab != null) Workspace.navigate(tab.id, loc) else Workspace.openTab(loc)
        }, onClose = onClose)
    }

    @Composable
    fun Drafts(onClose: () -> Unit) = dev.muntedcrocodile.filexplorer.editor.DraftsScreen(
        onOpen = { loc -> onClose(); AppState.push(Overlay.Editor(loc)) }, onClose = onClose)

    @Composable
    fun GlobalHosts() { dev.muntedcrocodile.filexplorer.remote.RemotePromptHost(); ConsentHost() }

    /** Remote (SSH) terminals; local ones are handled by [Integration.shellDirectory]. */
    fun terminalAvailable(location: Location?): Boolean =
        location is Location.Remote && dev.muntedcrocodile.filexplorer.remote.Remote.shellAvailability(location.connectionId) != false

    /** One-line shell status for the tabs drawer. */
    fun terminalState(tabId: String): String? {
        val s = TerminalRegistry.get(tabId) ?: return null
        return if (s.exitCode.value != null) "shell exited" else "shell in " + (s.cwd.value ?: "?")
    }

    @Composable
    fun Terminal(tabId: String, location: Location) {
        if (location is Location.Remote && terminalAvailable(location)) {
            dev.muntedcrocodile.filexplorer.terminal.SshTerminalPane(tabId, location, Modifier.fillMaxSize())
            return
        }
        val (dir, reason) = if (location is Location.Remote)
            null to (dev.muntedcrocodile.filexplorer.remote.Remote.shellUnavailableReason(location.connectionId) ?: "No terminal for this connection")
            else Integration.shellDirectory(location)
        if (dir == null) {
            // Never show another location's interpreter here; a shell started earlier keeps running.
            Column(Modifier.fillMaxSize().background(Fx.bg).padding(12.dp)) {
                Text("Terminal unavailable for this location", color = Fx.warn, fontSize = 13.sp)
                Text(reason ?: "", color = Fx.muted, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
                if (TerminalRegistry.get(tabId) != null) Text("This tab's shell is still running and will reappear when the tab is back in a local folder.",
                    color = Fx.muted, fontSize = 11.sp, modifier = Modifier.padding(top = 8.dp))
            }
            return
        }
        TerminalPane(tabId, dir, onCwdChanged = { cwd ->
            // While an explorer request is pending the shell has not reached it yet; don't snap back.
            if (TerminalRegistry.get(tabId)?.pendingCd?.value == null) {
                val current = Workspace.state.value.tab(tabId)?.location
                if (current !is Location.Local || current.path != cwd) Workspace.navigate(tabId, Location.Local(cwd), fromShell = true)
            }
        }, modifier = Modifier.fillMaxSize())
    }

    /** Explorer navigation and tab lifecycle drive the tab's shell. */
    fun wireTerminal() {
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        Workspace.navigationListeners += { tabId, location ->
            if (location is Location.Local) main.post { TerminalRegistry.get(tabId)?.requestCd(location.path) }
        }
        Workspace.closeListeners += { tabId -> main.post { TerminalRegistry.close(tabId); dev.muntedcrocodile.filexplorer.terminal.SshSessions.close(tabId) } }
    }

    @Composable
    private fun Placeholder(title: String, text: String, onClose: () -> Unit) {
        Column(Modifier.fillMaxSize().background(Fx.bg)) {
            OverlayHeader(title, onClose)
            Text(text, color = Fx.muted, fontSize = 12.sp, modifier = Modifier.padding(12.dp))
        }
    }
}
