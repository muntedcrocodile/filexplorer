// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.muntedcrocodile.filexplorer.editor.EditorSettings
import dev.muntedcrocodile.filexplorer.editor.Opener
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
import dev.muntedcrocodile.filexplorer.workspace.Field
import dev.muntedcrocodile.filexplorer.workspace.Format
import dev.muntedcrocodile.filexplorer.workspace.Grouping
import dev.muntedcrocodile.filexplorer.workspace.SizeFormat
import dev.muntedcrocodile.filexplorer.workspace.SortKey
import dev.muntedcrocodile.filexplorer.workspace.Strftime
import dev.muntedcrocodile.filexplorer.workspace.ViewSettings
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
            Text(visibleText(it), color = Fx.muted, fontSize = 10.sp, maxLines = if (j.status == JobStatus.PAUSED) 3 else 1)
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
                        JobButton.RESUME -> BarButton(button.label, enabled = stale.isEmpty()) { JobManager.resume(j.id) }
                        JobButton.PAUSE -> BarButton(button.label) { JobManager.pause(j.id) }
                        JobButton.CANCEL -> BarButton(button.label, Fx.danger) { AppState.cancelJob(j.id) }
                    }
                }
            }
        } else {
            j.error?.let { Text(visibleText(it), color = jobMessageColor(j.status), fontSize = 10.sp) }
        }
        if (!open && j.results.isNotEmpty()) {
            Text("Tap for ${count(j.results.size, "item result")}", color = Fx.muted, fontSize = 9.sp)
        }
    }
}

@Composable
private fun ResultRow(r: ItemResult) {
    val clipboard = LocalContext.current.getSystemService(android.content.ClipboardManager::class.java)
    val c = when (r.outcome) { ItemOutcome.DONE -> Fx.accentText; ItemOutcome.SKIPPED -> Fx.warn; ItemOutcome.FAILED -> Fx.dangerText }
    Text(resultText(r), color = c, fontSize = 10.sp,
        modifier = Modifier.padding(horizontal = 8.dp).clickable(onClickLabel = "Copy") {
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("result", r.message ?: r.name))
            AppState.show("Copied")
        })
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

// ---------------------------------------------------------------- View settings

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ViewScreen(modifier: Modifier = Modifier) {
    val ws by Workspace.state.collectAsState()
    val tab = ws.activeTab
    // Explore can give a tab its own settings, or take them away, while this page is left.
    val ownSettings = tab?.overrides?.isEmpty == false
    var tabOnly by rememberSavedFor("${tab?.id} $ownSettings", shown = "${tab?.id}") { ownSettings }
    val current: ViewSettings = if (tabOnly && tab != null) ws.settingsFor(tab) else ws.defaults
    fun apply(next: ViewSettings) { if (tabOnly && tab != null) Workspace.setTabSettings(tab.id, next) else Workspace.setDefaults(next) }
    var format by rememberSavedFor("${tab?.id} $tabOnly ${current.timeFormat}") { current.timeFormat }
    val formatError = Strftime.validate(format)
    var presetName by rememberSaveable { mutableStateOf("") }
    var replacing by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by rememberSaveable { mutableStateOf<String?>(null) }
    fun savePreset(name: String) { Workspace.savePreset(name, current); presetName = "" }
    replacing?.let { name ->
        replacePresetQuestion(ws.presets, name, current)?.let { ConfirmDialog(it, { replacing = null }) { savePreset(name) } }
    }
    deleting?.let { name -> ConfirmDialog(deletePresetQuestion(name), { deleting = null }) { Workspace.deletePreset(name) } }
    val context = LocalContext.current
    Column(modifier.fillMaxSize().background(Fx.bg).verticalScroll(rememberScrollState()).padding(10.dp)) {
        Text("View", color = Fx.fg, fontSize = 14.sp, fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(tabOnly, role = Role.Switch) { tabOnly = it },
            verticalAlignment = Alignment.CenterVertically) {
            Switch(tabOnly, null, colors = SwitchDefaults.colors(checkedTrackColor = Fx.accent))
            Spacer(Modifier.width(8.dp))
            Text(if (tabOnly) "Editing this tab only (${visibleName(tab?.location?.name ?: "")})" else "Editing defaults for all tabs", fontSize = 11.sp, maxLines = 1)
        }

        SectionTitle("Sizes")
        SizeFormat.entries.forEach { f ->
            ViewChoice("${f.label} — e.g. ${Format.size(1_500_000, f)}", current.sizeFormat == f) { apply(current.copy(sizeFormat = f)) }
        }

        SectionTitle("Time")
        Row(verticalAlignment = Alignment.CenterVertically) {
            ViewChoice("Local time", !current.utc) { apply(current.copy(utc = false)) }
            ViewChoice("UTC", current.utc) { apply(current.copy(utc = true)) }
        }
        OutlinedTextField(format, { format = it }, singleLine = true, label = { Text("strftime format") }, isError = formatError != null,
            supportingText = { Text(formatError ?: "Sample: " + Strftime.format(System.currentTimeMillis(), format, current.utc), fontSize = 10.sp) },
            modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            BarButton("Apply format", enabled = formatError == null && format != current.timeFormat) { apply(current.copy(timeFormat = format)) }
            BarButton("Format reference ↗") {
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Strftime.GENERATOR_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .onFailure { AppState.show("No browser can open the format reference.") }
            }
        }
        if (formatError != null) Text("The last valid format (${current.timeFormat}) stays in use.", color = Fx.muted, fontSize = 10.sp)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(top = 4.dp)) {
            Strftime.presets.forEach { (name, f) -> BarButton(name) { format = f; apply(current.copy(timeFormat = f)) } }
        }

        SectionTitle("Sorting")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SortKey.entries.forEach { k ->
                val active = current.sortKey == k
                // The arrow and the colour show the state; one stop with words in place of the button says it.
                Box(Modifier.clearAndSetSemantics {
                    contentDescription = sortDescription(k, current)
                    selected = active
                    role = Role.Button
                    onClick { apply(current.sortedBy(k)); true }
                }) {
                    BarButton(k.label + if (active) (if (current.ascending) " ↑" else " ↓") else "",
                        color = if (active) Fx.accent else Fx.muted) { apply(current.sortedBy(k)) }
                }
            }
        }
        Grouping.entries.forEach { g ->
            ViewChoice(g.label, current.grouping == g) { apply(current.copy(grouping = g)) }
        }

        SectionTitle("Listing")
        ViewCheck("Show hidden entries (names starting with .)", current.showHidden) { apply(current.copy(showHidden = it)) }
        Text("Fields on each row (name and address are always shown)", color = Fx.muted, fontSize = 10.sp)
        FlowRow {
            Field.entries.forEach { f ->
                ViewCheck(f.label, f in current.fields) { on ->
                    apply(current.copy(fields = if (on) current.fields + f else current.fields - f))
                }
            }
        }

        SectionTitle("Presets")
        if (ws.presets.isEmpty()) Text("No saved presets", color = Fx.muted, fontSize = 10.sp)
        ws.presets.forEach { (name, p) ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
                Text(name, fontSize = 11.sp, modifier = Modifier.weight(1f))
                BarButton("Apply") { apply(p) }
                BarButton("Delete", Fx.danger) { deleting = name }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(presetName, { presetName = it }, singleLine = true, label = { Text("New preset name") }, modifier = Modifier.weight(1f))
            BarButton("Save current", enabled = presetName.isNotBlank()) {
                val name = presetName.trim()
                if (replacePresetQuestion(ws.presets, name, current) == null) savePreset(name) else replacing = name
            }
        }
        if (tab != null && !tab.overrides.isEmpty) Row(Modifier.padding(vertical = 2.dp)) {
            Text("This tab overrides the defaults.", color = Fx.warn, fontSize = 10.sp, modifier = Modifier.weight(1f))
            BarButton("Reset tab to defaults") { Workspace.resetOverrides(tab.id); tabOnly = false }
        }
        SectionTitle("Editor & cache")
        val scope = rememberCoroutineScope()
        var cacheBytes by remember { mutableStateOf<dev.muntedcrocodile.filexplorer.thumbs.CacheUsage?>(null) }
        suspend fun cacheUsage(clear: Boolean) = dev.muntedcrocodile.filexplorer.thumbs.CacheClear.run(clear,
            clearStaging = { Opener.clearStagingCache(context) }, stagingSize = { Opener.stagingCacheSize(context) })
        suspend fun clearCache() {
            cacheBytes = null
            val message = try {
                val before = cacheUsage(false)
                val after = cacheUsage(true)
                clearedMessage(before.staging + before.thumbnails, after.staging + after.thumbnails, after.staging,
                    "protected for other apps", current.sizeFormat)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                CLEAR_FAILED
            }
            AppState.show(message)
            cacheBytes = cacheUsage(false)
        }
        LaunchedEffect(Unit) { cacheBytes = cacheUsage(false) }
        var limitMiB by rememberSaveable { mutableStateOf<String?>(null) }
        LaunchedEffect(Unit) {
            if (limitMiB == null) limitMiB = withContext(Dispatchers.IO) { (EditorSettings.editLimit(context) shr 20).toString() }
        }
        val limitProblem = editLimitProblem(limitMiB.orEmpty())
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(limitMiB.orEmpty(), { limitMiB = it.filter(Char::isDigit) }, enabled = limitMiB != null, singleLine = true,
                label = { Text("Edit limit (MiB, up to $maxEditLimitMiB)") }, isError = limitProblem != null,
                supportingText = limitProblem?.let { { Text(it, fontSize = 10.sp) } }, modifier = Modifier.weight(1f))
            val limit = limitMiB?.toLongOrNull()
            BarButton("Apply", enabled = limit != null && limitProblem == null) {
                if (limit != null) scope.launch {
                    limitMiB = withContext(Dispatchers.IO) {
                        EditorSettings.setEditLimit(context, limit shl 20)
                        (EditorSettings.editLimit(context) shr 20).toString()
                    }
                }
            }
        }
        Text("Larger text files open in a read-only streaming viewer.", color = Fx.muted, fontSize = 10.sp)
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Copies made for other apps: " + (cacheBytes?.let { Format.size(it.staging, current.sizeFormat) } ?: "Checking…") +
                    ". Copies less than an hour old are kept.", fontSize = 11.sp)
                Text("Thumbnails: " + (cacheBytes?.let { Format.size(it.thumbnails, current.sizeFormat) } ?: "Checking…"), fontSize = 11.sp)
            }
            BarButton("Clear cache", enabled = cacheBytes != null) { scope.launch { clearCache() } }
        }
        var archiveBytes by remember { mutableStateOf<Long?>(null) }
        fun archiveUsage() = dev.muntedcrocodile.filexplorer.archive.ArchiveStaging.usedBytes()
        suspend fun clearArchives() {
            archiveBytes = null
            val message = withContext(Dispatchers.IO) {
                try {
                    val before = archiveUsage()
                    dev.muntedcrocodile.filexplorer.archive.ArchiveStaging.clear()
                    val after = archiveUsage()
                    clearedMessage(before, after, after, "needed", current.sizeFormat)
                } catch (_: Exception) {
                    CLEAR_FAILED
                }
            }
            AppState.show(message)
            archiveBytes = withContext(Dispatchers.IO) { archiveUsage() }
        }
        LaunchedEffect(Unit) { archiveBytes = withContext(Dispatchers.IO) { archiveUsage() } }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
            Text("Archive copies for browsing and extraction: " + (archiveBytes?.let { Format.size(it, current.sizeFormat) } ?: "Checking…") +
                ". Copies in use are removed once they are closed. Copies that unfinished extractions need are kept.", fontSize = 11.sp, modifier = Modifier.weight(1f))
            BarButton("Clear", enabled = archiveBytes != null) { scope.launch { clearArchives() } }
        }
        SectionTitle("About")
        BarButton("About & licences") { AppState.push(Overlay.About) }
        Spacer(Modifier.padding(20.dp))
    }
}

@Composable
private fun ViewCheck(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, null, modifier = Modifier.padding(horizontal = 12.dp))
        Text(label, fontSize = 11.sp)
    }
}

@Composable
private fun ViewChoice(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.heightIn(min = 48.dp).selectable(selected, role = Role.RadioButton, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, null, modifier = Modifier.padding(horizontal = 12.dp))
        Text(label, fontSize = 11.sp)
    }
}
