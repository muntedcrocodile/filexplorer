// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import android.content.Context
import android.widget.Toast
import android.os.Environment
import java.util.UUID
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.fs.visibleText
import dev.muntedcrocodile.filexplorer.ui.Fx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal sealed interface Loading {
    data object Busy : Loading
    data class Failed(val message: String, val draft: Draft?) : Loading
    data class Ready(val opened: Opened) : Loading
}

/**
 * Full-screen viewer/editor for [location]. Text up to the edit limit opens in the code editor;
 * larger text opens in a streamed read-only viewer and other files in a hex viewer.
 * Android back and the close button both go through the unsaved-changes prompt.
 */
@Composable
fun EditorScreen(location: Location, tabId: String? = null, onClose: () -> Unit) =
    androidx.compose.runtime.CompositionLocalProvider(LocalArchiveTab provides tabId) { EditorHost(location, null, onClose) }

@Composable
private fun EditorHost(location: Location, selected: Draft?, onClose: () -> Unit) {
    val context = LocalContext.current
    val tabId = LocalArchiveTab.current
    val editLimit = remember { EditorSettings.editLimit(context) }
    var state by remember(location) { mutableStateOf<Loading>(Loading.Busy) }
    var recovery by remember(location) { mutableStateOf(selected) }
    var recoveryNotice by remember(location) { mutableStateOf<String?>(null) }
    LaunchedEffect(location, recovery) {
        state = openOrRecover(SaveJournal.of(context), location, recovery, { FileSystems.of(location) },
            notify = { recoveryNotice = it }) { openLocation(context, location, editLimit, tabId) }
    }
    Column(Modifier.fillMaxSize().background(Fx.bg).windowInsetsPadding(WindowInsets.safeDrawing)) {
        recoveryNotice?.let {
            // Show the recovery result before the editor can present its draft prompt.
            MessageDialog("Save recovery", it) { recoveryNotice = null }
            return@Column
        }
        when (val s = state) {
            Loading.Busy -> {
                BackHandler(onBack = onClose)
                EditorTopBar(location.name, location.display, onClose)
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = Fx.accent, trackColor = Fx.panel2)
                CenterNote("Opening…")
            }
            is Loading.Failed -> {
                BackHandler(onBack = onClose)
                EditorTopBar(location.name, location.display, onClose)
                CenterNote(s.message, Fx.danger) {
                    if (recovery != null) {
                        ExportDraft(recovery!!)
                    } else if (s.draft != null) {
                        Text(
                            "Unsaved changes from ${formatTime(s.draft.savedAt)} are kept for this file.",
                            color = Fx.muted, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 12.dp),
                        )
                        TextButton(onClick = {
                            state = Loading.Busy
                            recovery = s.draft
                        }) { Text("Open unsaved changes", color = Fx.focus) }
                    }
                }
            }
            is Loading.Ready -> when (val o = s.opened) {
                is Opened.Binary -> HexViewer(o.location, o.size, onClose)
                is Opened.LargeText -> LargeTextViewer(o.location, o.size, o.encoding, editLimit, onClose)
                is Opened.Text, is Opened.UnknownEncoding -> key(o.location) {
                    TextEditor(o, editLimit, onClose, onReplaced = { state = Loading.Ready(it) })
                }
            }
        }
    }
}

/** Resolves an interrupted save, then opens the [selected] draft or the file itself. */
internal suspend fun openOrRecover(
    journal: SaveJournal, location: Location, selected: Draft?, fs: () -> FileSystem,
    notify: (String?) -> Unit, openFile: suspend () -> Loading,
): Loading {
    fun kept() = selected != null && journal.drafts.find(selected.location, selected.id) != null
    val (notice, saved) = withContext(Dispatchers.IO) {
        if (!journal.pending(location)) null to false else {
            val before = kept()
            val result = try {
                journal.reconcile(fs(), location)
            } catch (e: Exception) {
                "Could not resolve an interrupted save. ${e.message}"
            }
            result to (before && !kept())
        }
    }
    notify(notice)
    // A save that did finish retires its own draft. The file already holds that text.
    if (selected == null || saved) return openFile()
    return withContext(Dispatchers.IO) {
        journal.drafts.recover(selected.location, selected.id)?.let { Loading.Ready(it) }
            ?: Loading.Failed("The unsaved changes are missing, damaged or too large to edit safely.", null)
    }
}

/** Prefer a sibling wherever exclusive publication is available. The user sees the
 * actual directory before accepting a copy, including the offline Downloads fallback. */
internal fun copyDirectory(location: Location): Location {
    try {
        val fs = FileSystems.of(location)
        val parent = fs.parent(location)
        if (parent != null && fs.capabilities(parent).publishNoReplace) return parent
    } catch (_: FsException) {
        // Recovery must remain available when the original provider is disconnected.
    }
    return Location.Local(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath)
}

@Composable
private fun ExportDraft(draft: Draft) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val name = remember(draft) { "Recovered-${UUID.randomUUID()}.txt" }
    var parent by remember(draft) { mutableStateOf<Location?>(null) }
    var running by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    TextButton(enabled = !running, onClick = {
        running = true
        scope.launch {
            try {
                parent = withContext(Dispatchers.IO) { copyDirectory(draft.location) }
            } catch (e: Exception) {
                result = "Couldn’t choose a destination. ${e.message}"
            } finally { running = false }
        }
    }) { Text("Save draft as file…", color = Fx.focus) }
    parent?.let { directory ->
        ChoiceDialog(directory, "Save draft as file?", "Save a new UTF-8 copy named $name in ${visibleName(directory.display)}? The draft and original stay unchanged.",
            listOf("Cancel", "Save"), onChoice = { choice ->
                parent = null
                if (choice == 1) {
                    running = true
                    scope.launch {
                        try {
                            val path = withContext(Dispatchers.IO) {
                                val store = DraftStore.of(context)
                                store.exportSibling(draft, FileSystems.of(directory), directory, name).display
                            }
                            result = "Saved ${visibleName(path)}"
                        } catch (e: Exception) {
                            result = "Couldn’t export draft. ${e.message}"
                        } finally { running = false }
                    }
                }
            }, onDismiss = { parent = null })
    }
    result?.let { MessageDialog("Draft export", it) { result = null } }
}

private suspend fun openLocation(context: Context, location: Location, editLimit: Long, tabId: String?): Loading = withContext(Dispatchers.IO) {
    try {
        Loading.Ready(Documents.open(sourceFs(location, tabId), location, editLimit))
    } catch (e: FsException) {
        val draft = runCatching { SaveJournal.of(context).unsavedDraft(location) }.getOrNull()
        Loading.Failed(
            when (e.error) {
                FsError.NOT_FOUND -> "${visibleName(location.name)} no longer exists."
                FsError.ACCESS_DENIED -> "FileXplorer isn't allowed to read ${visibleName(location.name)}."
                else -> "Couldn't open ${visibleName(location.name)}: ${e.userMessage}"
            }, draft,
        )
    } catch (e: Exception) {
        Loading.Failed("Couldn't open ${visibleName(location.name)}: ${e.message ?: e.javaClass.simpleName}", SaveJournal.of(context).unsavedDraft(location))
    }
}

@Composable
private fun PendingSaveRow(
    row: SaveJournal.Pending, journal: SaveJournal, retry: () -> Unit, recover: (Draft) -> Unit, refresh: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var restore by remember(row) { mutableStateOf<Boolean?>(null) }
    var running by remember(row) { mutableStateOf(false) }
    var message by remember(row) { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        Text("Interrupted save · ${visibleName(row.location.name)}", style = MaterialTheme.typography.bodyLarge, color = Fx.fg)
        Text(visibleName(row.location.display), style = MaterialTheme.typography.bodySmall, color = Fx.muted, maxLines = 2)
        Row {
            TextButton(enabled = !running, onClick = retry) { Text("Retry", color = Fx.focus) }
            TextButton(enabled = !running, onClick = { restore = true }) { Text("Restore backup…", color = Fx.focus) }
            TextButton(enabled = !running, onClick = { restore = false }) { Text("Discard", color = Fx.danger) }
        }
        row.draft?.let { draft ->
            TextButton(enabled = !running, onClick = { recover(draft) }) { Text("Open unsaved changes", color = Fx.focus) }
            ExportDraft(draft)
        }
    }
    restore?.let { restoring ->
        ChoiceDialog(
            restoring,
            if (restoring) "Restore backup?" else "Discard interrupted save?",
            if (restoring) "Restore ${row.backup} to ${visibleName(row.location.display)} only if the backup verifies and the destination is vacant? The draft and any staged copy at ${row.stage} will be kept."
            else "Remove the recovery record and its unsaved draft for ${visibleName(row.location.display)}? Files on the backend, including ${row.backup} and ${row.stage}, will be left alone.",
            listOf("Cancel", if (restoring) "Restore" else "Discard"), destructive = if (restoring) emptySet() else setOf(1),
            onChoice = { choice ->
                restore = null
                if (choice == 1) {
                    running = true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                if (restoring) journal.restoreBackup(FileSystems.of(row.location), row) else journal.discard(row)
                            }
                            refresh()
                        } catch (e: Exception) { message = e.message ?: "Could not update recovery" }
                        finally { running = false }
                    }
                }
            }, onDismiss = { restore = null },
        )
    }
    message?.let { MessageDialog("Save recovery", it) { message = null } }
}

/** Lists recovery drafts (unsaved editor changes) by file name and address. */
@Composable
fun DraftsScreen(@Suppress("UNUSED_PARAMETER") onOpen: (Location) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    // Stay inside the drafts overlay. Its historical onOpen callback can only route a location.
    var pendingSave by remember { mutableStateOf<Location?>(null) }
    pendingSave?.let { EditorHost(it, null, onClose); return }
    var selected by remember { mutableStateOf<Draft?>(null) }
    selected?.let { EditorHost(it.location, it, onClose); return }
    val store = remember { DraftStore.of(context) }
    var drafts by remember { mutableStateOf<List<Draft>?>(null) }
    var confirmDelete by remember { mutableStateOf<Draft?>(null) }
    val journal = remember { SaveJournal.of(context) }
    val scope = rememberCoroutineScope()
    var revision by remember { mutableStateOf(0) }
    var pending by remember { mutableStateOf(emptyList<SaveJournal.Pending>()) }
    LaunchedEffect(revision) {
        val recovery = withContext(Dispatchers.IO) { journal.recovery() }
        pending = recovery.pending
        drafts = recovery.drafts
    }
    BackHandler(onBack = onClose)
    Column(Modifier.fillMaxSize().background(Fx.bg).windowInsetsPadding(WindowInsets.safeDrawing)) {
        EditorTopBar("Unsaved changes", "Recovered editor drafts", onClose)
        val list = drafts
        when {
            list == null -> CircularProgressIndicator(Modifier.padding(24.dp), color = Fx.accent)
            list.isEmpty() && pending.isEmpty() -> CenterNote("No unsaved changes are waiting.")
            else -> androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxSize()) {
                items(pending.size) { i ->
                    val row = pending[i]
                    PendingSaveRow(row, journal, retry = { pendingSave = row.location },
                        recover = { selected = it }, refresh = { revision++ })
                    HorizontalDivider(color = Fx.rowLine)
                }
                items(list.size, key = { list[it].key }) { i ->
                    val d = list[i]
                    Row(Modifier.fillMaxWidth().clickable { selected = d }.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(visibleName(d.fileName), style = MaterialTheme.typography.bodyLarge, color = Fx.fg, maxLines = 1)
                            Text(visibleName(d.address), style = MaterialTheme.typography.bodySmall, color = Fx.muted, maxLines = 2)
                            Text("Saved ${formatTime(d.savedAt)} · ${d.textLength} characters · ${d.encoding.label}",
                                style = MaterialTheme.typography.bodySmall, color = Fx.muted)
                        }
                        TextButton(onClick = { confirmDelete = d }) { Text("Discard", color = Fx.danger) }
                    }
                    HorizontalDivider(color = Fx.rowLine)
                }
            }
        }
    }
    confirmDelete?.let { d ->
        ChoiceDialog(
            d,
            "Discard unsaved changes?",
            "The unsaved changes to ${visibleName(d.fileName)} will be deleted. The file itself is not changed.",
            listOf("Cancel", "Discard"), destructive = setOf(1),
            onChoice = { choice ->
                confirmDelete = null
                if (choice == 1) scope.launch {
                    // An editor may have moved or replaced drafts since the list was read.
                    try {
                        withContext(Dispatchers.IO) { store.retire(d.location, d.id) }
                    } catch (e: java.io.IOException) {
                        toast(context, "Couldn't discard the draft. ${e.message}")
                    }
                    revision++
                }
            },
            onDismiss = { confirmDelete = null },
        )
    }
}

internal fun toast(context: Context, text: String) = Toast.makeText(context, visibleText(text), Toast.LENGTH_SHORT).show()
