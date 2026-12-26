// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.fs.visibleText
import dev.muntedcrocodile.filexplorer.ops.NotedItems
import dev.muntedcrocodile.filexplorer.workspace.Format
import dev.muntedcrocodile.filexplorer.workspace.Workspace

// The lists behind the bar: what is selected, what waits to be pasted, and what Paste asks. They can
// hold a whole folder, so only the rows on screen are drawn.

@Composable
private fun ColumnScope.Rows(content: LazyListScope.() -> Unit) =
    // A weight has no meaning in a dialog that scrolls as a whole.
    LazyColumn((if (LocalScrollingDialog.current != null) Modifier else Modifier.weight(1f, fill = false)).dialogList(480.dp).fillMaxWidth(), content = content)

private fun shownName(e: Entry) = visibleName(e.name) + if (e.isDirectory) "/" else ""

@Composable
private fun NameAndNote(e: Entry, note: String?, modifier: Modifier = Modifier, warn: Boolean = false) {
    Column(modifier) {
        Text(shownName(e), fontSize = 12.sp, lineHeight = 15.sp)
        if (note != null) Text(note, color = if (warn) Fx.warn else Fx.muted, fontSize = 10.sp, lineHeight = 13.sp)
    }
}

@Composable
private fun size(e: Entry): String? {
    val format = Workspace.state.collectAsState().value.defaults.sizeFormat
    return if (e.isDirectory || e.size == null) null else Format.size(e.size, format)
}

/** Items stay listed after they are unticked, so that a slip can be undone while the list is open. */
@Composable
internal fun SelectionDialog(req: DialogRequest.Selection, close: () -> Unit) {
    val selected = AppState.selected(req.tabId)
    // A `cd` in the tab's shell can take it to another folder, where these items can't be selected.
    val here = Workspace.state.collectAsState().value.tab(req.tabId)?.location == req.folder
    LaunchedEffect(here) { if (!here) close() }
    // Read at the tap, which can come before the dialog has closed.
    fun ifHere(change: () -> Unit) { if (Workspace.state.value.tab(req.tabId)?.location == req.folder) change() }
    AppDialog(onDismissRequest = close,
        title = { Text("Selection ${req.items.count { it.location in selected }}", fontSize = 14.sp) },
        text = {
            Column {
                Rows {
                    item { Text("In ${visibleName(req.folder.display)}", color = Fx.muted, fontSize = 10.sp, modifier = Modifier.padding(bottom = 4.dp)) }
                    items(req.items) { e ->
                        CheckRow(e.location in selected, { ifHere { AppState.toggle(req.tabId, e.location) } }, Modifier.fillMaxWidth()) { NameAndNote(e, size(e)) }
                    }
                }
            }
        },
        confirmButton = { TextButton(close) { Text("Close") } },
        dismissButton = { TextButton({ ifHere { AppState.clearSelection(req.tabId) }; close() }) { Text("Deselect all") } })
}

/** What Copy or Cut noted, with the options for these items only. */
@Composable
internal fun WaitingDialog(close: () -> Unit) {
    val noted by NotedItems.noted.collectAsState()
    val now = noted
    if (now == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val ws by Workspace.state.collectAsState()
    val dirs by Workspace.dirs.collectAsState()
    val problem = ws.activeTab?.let { rememberPasteReason(now, it.location, rememberReadOnly(it.location, dirs[it.id])) }
    val options = now.options
    AppDialog(onDismissRequest = close,
        title = { Text(waitingTitle(now), fontSize = 14.sp) },
        text = {
            Column {
                Rows {
                    item { Text(waitingHint(now), fontSize = 11.sp, lineHeight = 15.sp) }
                    if (problem != null) item { Text("In the folder on screen: $problem", color = Fx.warn, fontSize = 11.sp, lineHeight = 15.sp) }
                    item {
                        CheckRow("Keep modification times where supported", options.keepTimes, Modifier.fillMaxWidth()) {
                            NotedItems.setOptions(now.id, options.copy(keepTimes = it))
                        }
                    }
                    item {
                        CheckRow("Keep permissions where possible", options.keepPermissions, Modifier.fillMaxWidth()) {
                            NotedItems.setOptions(now.id, options.copy(keepPermissions = it))
                        }
                    }
                    item {
                        if (now.cut) CheckRow("Verify by SHA-256: a move always verifies what it copies", true, Modifier.fillMaxWidth(), enabled = false) {}
                        else CheckRow("Verify copies by SHA-256 read-back", options.verify, Modifier.fillMaxWidth()) {
                            NotedItems.setOptions(now.id, options.copy(verify = it))
                        }
                    }
                    item { Text("For these items only. Settings has the defaults.", color = Fx.muted, fontSize = 10.sp, modifier = Modifier.padding(bottom = 4.dp)) }
                    items(now.items) { e ->
                        NameAndNote(e, listOfNotNull(visibleName(e.location.display), size(e)).joinToString(" · "),
                            Modifier.fillMaxWidth().padding(vertical = 4.dp).semantics(mergeDescendants = true) {})
                    }
                }
            }
        },
        confirmButton = { TextButton(close) { Text("Close") } },
        dismissButton = { TextButton({ NotedItems.drop(now.id); close() }) { Text(cancelWaitingLabel(now.cut)) } })
}

/** Asked once, when some items are not as they were noted. */
@Composable
internal fun PasteQuestionDialog(req: DialogRequest.PasteQuestion, close: () -> Unit) {
    val check = req.check
    val cut = check.noted.cut
    val found = remember(req) { checkedItems(check, cut) }
    val left = pasteCount(check)
    val gone = allGone(check)
    // It can appear under a finger that taps Paste again.
    val answers = remember { PromptGuard<DialogRequest.PasteQuestion>() }
    // Nothing is left to wait for, however the dialog is closed.
    if (gone) LaunchedEffect(req) { NotedItems.drop(check.noted.id) }
    AppDialog(onDismissRequest = close,
        title = { ReadInFront(answers, req); Text(checkTitle(check, cut), fontSize = 14.sp) },
        text = {
            Column {
                Rows {
                    if (left == 0) item {
                        Text(if (gone) "Nothing was pasted, and nothing is waiting any more." else "Nothing was pasted. The items are still waiting.",
                            fontSize = 11.sp, lineHeight = 15.sp)
                    }
                    else item { Text(pasteTarget(req.dest), fontSize = 11.sp, lineHeight = 15.sp, modifier = Modifier.padding(bottom = 4.dp)) }
                    items(found) { (e, note) ->
                        NameAndNote(e, note?.let(::visibleText), Modifier.fillMaxWidth().padding(vertical = 4.dp).semantics(mergeDescendants = true) {}, warn = true)
                    }
                }
            }
        },
        confirmButton = {
            if (left == 0) TextButton(close) { Text("Close") }
            else TextButton({
                answers.answer(req) {
                    if (AppState.dialog === req) {
                        close()
                        pasteStarter.confirm(check, req.dest)
                    }
                }
            }) { Text("Paste ${count(left, "item")}") }
        },
        dismissButton = { if (left > 0) TextButton(close) { Text("Cancel") } })
}
