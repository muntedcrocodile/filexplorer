// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.sp
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.terminal.ShellSession
import dev.muntedcrocodile.filexplorer.terminal.SshSession
import dev.muntedcrocodile.filexplorer.terminal.SshSessions
import dev.muntedcrocodile.filexplorer.terminal.TerminalRegistry
import dev.muntedcrocodile.filexplorer.workspace.Workspace

/**
 * The shells that would end with a tab. A tab can hold a local and an SSH shell at once. One that
 * has exited, was ended from the notification, never started or is still connecting does not count.
 */
internal data class LiveShells(val local: Boolean, val ssh: Boolean)

internal fun liveShells(local: ShellSession?, ssh: SshSession?) =
    LiveShells(local = local?.terminal?.isRunning == true, ssh = ssh?.isLive == true)

internal fun liveShells(tabId: String) = liveShells(null, SshSessions.get(tabId)).copy(local = TerminalRegistry.isRunning(tabId))

internal data class EndShellQuestion(val title: String, val text: String)

private const val TMUX_NOTE = " Programs in tmux on the server keep running."

/** What to ask before closing a tab, or null when nothing would be lost. */
internal fun closeTabQuestion(shells: LiveShells): EndShellQuestion? = when {
    shells.local && shells.ssh -> EndShellQuestion("Close tab and end its shells?",
        "Anything still running in these shells will stop.$TMUX_NOTE")
    shells.ssh -> EndShellQuestion("Close tab and end its shell?", "Anything still running in this shell will stop.$TMUX_NOTE")
    shells.local -> EndShellQuestion("Close tab and end its shell?", "Anything still running in this shell will stop.")
    else -> null
}

/** Closes tabs, asking first when that would end a live shell. */
internal object CloseTab {
    class Pending(val tabId: String)
    var pending by mutableStateOf<Pending?>(null)
        private set

    fun request(tabId: String) {
        if (closeTabQuestion(liveShells(tabId)) == null) Workspace.closeTab(tabId) else pending = Pending(tabId)
    }

    fun answer(close: Boolean) {
        val tabId = pending?.tabId ?: return
        pending = null
        if (close) Workspace.closeTab(tabId)
    }
}

@Composable
internal fun CloseTabHost() {
    val pending = CloseTab.pending ?: return
    val ws by Workspace.state.collectAsState()
    val tab = ws.tab(pending.tabId)
    if (tab == null) {
        LaunchedEffect(pending) { CloseTab.answer(false) }
        return
    }
    // A shell can connect or exit while the question is open. Reading these states asks again then.
    TerminalRegistry.all(tab.id).forEach { key(it) { it.exitCode.collectAsState().value } }
    SshSessions.get(tab.id)?.let { ssh -> ssh.connected.collectAsState().value; ssh.exitCode.collectAsState().value }
    val question = closeTabQuestion(liveShells(tab.id)) ?: EndShellQuestion("Close tab?", "Its shell has ended.")
    EndShellDialog(question, tab.location.display, "Close tab", onCancel = { CloseTab.answer(false) }) { CloseTab.answer(true) }
}

/**
 * Asked before the terminal page connects [location] while the tab's one SSH shell is live on
 * another connection, because connecting ends that shell.
 */
@Composable
internal fun ReplaceSshShellDialog(location: Location.Remote, onCancel: () -> Unit, onConfirm: () -> Unit) =
    EndShellDialog(EndShellQuestion("End this tab's other SSH shell?",
        "This tab has a shell on another connection and can hold only one. Anything still running in it will stop.$TMUX_NOTE"),
        "New terminal: ${location.label}", "End and connect", onCancel, onConfirm)

@Composable
private fun EndShellDialog(question: EndShellQuestion, detail: String, confirm: String, onCancel: () -> Unit, onConfirm: () -> Unit) {
    // Another shell can start or end meanwhile, and then the question says something else.
    val asked = remember(question, detail) { Any() }
    val answers = remember { PromptGuard<Any>() }
    val cancel: () -> Unit = { answers.answer(asked, onCancel) }
    AlertDialog(onDismissRequest = cancel,
        title = { ReadInFront(answers, asked); Text(question.title, fontSize = 14.sp) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(visibleName(detail), color = Fx.muted, fontSize = 10.sp)
                Text(question.text, fontSize = 12.sp)
            }
        },
        confirmButton = { TextButton({ answers.answer(asked, onConfirm) }) { Text(confirm) } },
        dismissButton = { TextButton(cancel) { Text("Cancel") } })
}
