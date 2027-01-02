// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.fs.visibleText
import dev.muntedcrocodile.filexplorer.jobs.CancelStatus
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobManager
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import dev.muntedcrocodile.filexplorer.jobs.withoutRemoteNote
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.workspace.Format
import dev.muntedcrocodile.filexplorer.workspace.Workspace

@Composable
fun SectionTitle(text: String) {
    Text(text.uppercase(), color = Fx.muted, fontSize = 9.sp, letterSpacing = 0.6.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 10.dp, bottom = 3.dp).semantics { heading() })
}

// ---------------------------------------------------------------- Jobs

@Composable
fun JobsScreen(modifier: Modifier = Modifier) {
    val loaded by JobManager.loaded.collectAsState()
    val jobs = JobManager.jobs.collectAsState().value
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    var clearing by rememberSaveable { mutableStateOf(false) }
    val opened = jobs.firstOrNull { it.id == expanded }
    val order = remember(opened?.id) { ResultOrder() }
    val shown = remember(order, opened?.results?.size) { opened?.let { order.update(it.results) }.orEmpty() }
    Column(modifier.fillMaxSize().background(Fx.bg)) {
        Row(Modifier.fillMaxWidth().background(Fx.panel).padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Jobs", color = Fx.fg, fontSize = 14.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f).semantics { heading() })
            BarButton("Clear finished", enabled = jobs.any { it.status.finished }) {
                if (clearFinishedQuestion(jobs) == null) JobManager.clearFinished() else clearing = true
            }
        }
        if (clearing) clearFinishedQuestion(jobs)?.let { ConfirmDialog(it, { clearing = false }) { JobManager.clearFinished() } }
        if (!loaded) Text("Loading jobs…", color = Fx.muted, fontSize = 11.sp, modifier = Modifier.padding(12.dp))
        else if (jobs.isEmpty()) Text("No jobs yet. Copy, move, delete, checksum and archive operations appear here with their results.",
            color = Fx.muted, fontSize = 11.sp, modifier = Modifier.padding(12.dp))
        LazyColumn(Modifier.weight(1f)) {
            jobs.forEach { j ->
                val open = j.id == opened?.id
                item(key = j.id, contentType = "job") { JobRow(j, open) { expanded = if (open) null else j.id } }
                if (open) {
                    resultsCut(shown.size, j.results.size)?.let { note ->
                        item(key = "${j.id}/cut", contentType = "cut") {
                            Text(note, color = Fx.muted, fontSize = 9.sp, modifier = Modifier.padding(horizontal = 8.dp))
                        }
                    }
                    items(shown, key = { "${j.id}/$it" }, contentType = { "result" }) { ResultRow(j.results[it]) }
                    item(key = "${j.id}/end", contentType = "end") { ResultsEnd(j) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JobRow(j: JobSnapshot, open: Boolean, toggle: () -> Unit) {
    val s = Workspace.state.collectAsState().value.defaults
    val cancelling = AppState.cancellations[j.id]?.collectAsState()?.value == CancelStatus.CANCELLING
    val stale = if (j.status == JobStatus.PAUSED) {
        val profiles by Remote.store.connections.collectAsState()
        remember(profiles, j.remoteBindings) {
            j.remoteBindings.filterNot(Remote.store::matches)
        }
    } else emptyList()
    val color = when (j.status) {
        JobStatus.FAILED -> Fx.dangerText
        JobStatus.COMPLETED_WITH_ISSUES, JobStatus.WAITING, JobStatus.PAUSED -> Fx.warn
        JobStatus.COMPLETED -> Fx.accentText
        else -> Fx.fg
    }
    // The results of an open job follow as list items of their own, and [ResultsEnd] closes the row.
    Column(Modifier.fillMaxWidth().clickable(onClick = toggle).semantics { stateDescription = if (open) "Expanded" else "Collapsed" }
        .padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = if (open) 0.dp else 6.dp)) {
        Text(visibleName(j.title), color = Fx.fg, fontSize = 12.sp)
        val statusText = if (cancelling) "Cancelling…" else when (j.status) {
            JobStatus.QUEUED -> "Queued"; JobStatus.RUNNING -> "Running"; JobStatus.PAUSED -> "Paused"
            JobStatus.WAITING -> "Waiting for your choice"; JobStatus.COMPLETED -> "Completed"
            JobStatus.COMPLETED_WITH_ISSUES -> "Completed with problems"; JobStatus.FAILED -> "Failed"; JobStatus.CANCELLED -> "Cancelled"
        }
        val progress = buildList {
            add(statusText)
            j.itemsTotal?.let { add("${j.itemsDone}/${count(it, "item")}") }
            if (j.bytesTotal != null && j.bytesTotal > 0) add("${Format.size(j.bytesDone, s.sizeFormat)} of ${Format.size(j.bytesTotal, s.sizeFormat)}")
            if (j.failedItems > 0) add("${j.failedItems} failed")
            if (j.skippedItems > 0) add("${j.skippedItems} skipped")
            if (j.recovered) add("resumed after restart")
        }
        Text(progress.joinToString(" · "), color = color, fontSize = 10.sp)
        // The unavailable note is dropped once the connection matches again; confirmations stay.
        (if (stale.isEmpty()) withoutRemoteNote(j.current) else j.current)?.let {
            val lines = when {
                j.status != JobStatus.PAUSED -> 1
                open -> Int.MAX_VALUE
                else -> 3
            }
            Text(visibleText(it), color = Fx.muted, fontSize = 10.sp, maxLines = lines)
        }
        if (!j.status.finished) {
            val frac = j.bytesTotal?.takeIf { it > 0 }?.let { j.bytesDone.toFloat() / it }
                ?: j.itemsTotal?.takeIf { it > 0 }?.let { j.itemsDone.toFloat() / it }
            if (frac != null) LinearProgressIndicator(progress = { frac.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp), color = Fx.accent, trackColor = Fx.panel2)
            else LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 3.dp), color = Fx.accent, trackColor = Fx.panel2)
            stale.forEach { binding ->
                RebindLocation(binding, freshPlan = true) { Workspace.openTab(it); AppState.page = Page.EXPLORE }
            }
            // Wraps only when an enlarged font leaves no room for three buttons side by side.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                jobButtons(j, cancelling).forEach { button ->
                    when (button) {
                        JobButton.ANSWER -> BarButton(button.label) { answerConflict(j.id) }
                        JobButton.RESUME -> BarButton(button.label, enabled = stale.isEmpty()) {
                            if (j.foldersToCheck.isEmpty()) JobManager.resumeTapped(j) else AppState.dialog = DialogRequest.ResumeFolders(j)
                        }
                        JobButton.PAUSE -> BarButton(button.label) { JobManager.pause(j.id) }
                        JobButton.CANCEL -> BarButton(button.label, Fx.danger) { AppState.cancelJob(j.id) }
                    }
                }
            }
        } else {
            // It can name files to look for. In a closed job, a tap opens the job as anywhere else on it.
            j.error?.let { Text(visibleText(it), if (open) Modifier.tapToCopy(it) else Modifier, color = jobMessageColor(j.status), fontSize = 10.sp) }
        }
        if (!open && j.results.isNotEmpty()) {
            Text("Tap for ${count(j.results.size, "item result")}", color = Fx.muted, fontSize = 9.sp)
        }
    }
}

@Composable
private fun ResultRow(r: ItemResult) {
    val c = when (r.outcome) { ItemOutcome.DONE -> Fx.accentText; ItemOutcome.SKIPPED -> Fx.warn; ItemOutcome.FAILED -> Fx.dangerText }
    Text(resultText(r), color = c, fontSize = 10.sp,
        modifier = Modifier.padding(horizontal = 8.dp).tapToCopy(r.message ?: r.name))
}

@Composable
private fun Modifier.tapToCopy(text: String): Modifier {
    val clipboard = LocalContext.current.getSystemService(android.content.ClipboardManager::class.java)
    return clickable(onClickLabel = "Copy") {
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("result", text))
        AppState.show("Copied")
    }
}

/** The last part of an open job, below its results. */
@Composable
private fun ResultsEnd(j: JobSnapshot) {
    Column(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 6.dp)) {
        if (j.results.isEmpty()) Text("No item results yet", color = Fx.muted, fontSize = 10.sp)
        else Text("Tap a result to copy it", color = Fx.muted, fontSize = 9.sp)
        if (j.status.finished) Row(Modifier.padding(top = 4.dp)) { BarButton("Remove") { JobManager.remove(j.id) } }
    }
}
