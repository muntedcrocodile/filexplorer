// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import android.content.Context
import android.widget.Toast
import android.os.Environment
import java.io.File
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.ui.Fx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private sealed interface Loading {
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
fun EditorScreen(location: Location, onClose: () -> Unit) = EditorHost(location, null, onClose)

@Composable
private fun EditorHost(location: Location, selected: Draft?, onClose: () -> Unit) {
    val context = LocalContext.current
    val editLimit = remember { EditorSettings.editLimit(context) }
    var state by remember(location) { mutableStateOf<Loading>(Loading.Busy) }
    var recovery by remember(location) { mutableStateOf(selected) }
    LaunchedEffect(location, recovery) {
        val draft = recovery
        state = if (draft == null) openLocation(context, location, editLimit) else withContext(Dispatchers.IO) {
            DraftStore.of(context).recover(draft.key)?.let { Loading.Ready(it) }
                ?: Loading.Failed("The unsaved changes are missing, damaged or too large to edit safely.", null)
        }
    }
    Column(Modifier.fillMaxSize().background(Fx.bg).windowInsetsPadding(WindowInsets.safeDrawing)) {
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
                is Opened.Binary -> HexViewer(location, o.size, onClose)
                is Opened.LargeText -> LargeTextViewer(location, o.size, o.encoding, editLimit, onClose)
                is Opened.Text, is Opened.UnknownEncoding -> TextEditor(o, editLimit, onClose, onReplaced = { state = Loading.Ready(it) })
            }
        }
    }
}

@Composable
private fun ExportDraft(draft: Draft) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val target = remember(draft) {
        val sibling = (draft.location as? Location.Local)?.let { File(it.path).parentFile }
        val directory = sibling ?: Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        File(directory, "Recovered-${UUID.randomUUID()}.txt")
    }
    var confirm by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    TextButton(enabled = !running, onClick = { confirm = true }) { Text("Save draft as file…", color = Fx.focus) }
    if (confirm) ChoiceDialog("Save draft as file?", "Save a new UTF-8 copy at ${target.path}? The draft and original stay unchanged.",
        listOf("Cancel", "Save"), onChoice = { choice ->
            confirm = false
            if (choice == 1) {
                running = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { DraftStore.of(context).export(draft, target) }
                        result = "Saved ${target.path}"
                    } catch (e: Exception) {
                        result = "Couldn’t export draft. ${e.message}"
                    } finally { running = false }
                }
            }
        }, onDismiss = { confirm = false })
    result?.let { MessageDialog("Draft export", it) { result = null } }
}

private suspend fun openLocation(context: Context, location: Location, editLimit: Long): Loading = withContext(Dispatchers.IO) {
    try {
        Loading.Ready(Documents.open(FileSystems.of(location), location, editLimit))
    } catch (e: FsException) {
        val draft = runCatching { DraftStore.of(context).find(location) }.getOrNull()
        Loading.Failed(
            when (e.error) {
                FsError.NOT_FOUND -> "${location.name} no longer exists."
                FsError.ACCESS_DENIED -> "FileXplorer isn't allowed to read ${location.name}."
                else -> "Couldn't open ${location.name}: ${e.userMessage}"
            }, draft,
        )
    } catch (e: Exception) {
        Loading.Failed("Couldn't open ${location.name}: ${e.message ?: e.javaClass.simpleName}", DraftStore.of(context).find(location))
    }
}

/** Lists recovery drafts (unsaved editor changes) by file name and address. */
@Composable
fun DraftsScreen(@Suppress("UNUSED_PARAMETER") onOpen: (Location) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    // Stay inside the drafts overlay. Its historical onOpen callback can only route a location.
    var selected by remember { mutableStateOf<Draft?>(null) }
    selected?.let { EditorHost(it.location, it, onClose); return }
    val store = remember { DraftStore.of(context) }
    var drafts by remember { mutableStateOf<List<Draft>?>(null) }
    var confirmDelete by remember { mutableStateOf<Draft?>(null) }
    LaunchedEffect(Unit) { drafts = withContext(Dispatchers.IO) { store.list() } }
    BackHandler(onBack = onClose)
    Column(Modifier.fillMaxSize().background(Fx.bg).windowInsetsPadding(WindowInsets.safeDrawing)) {
        EditorTopBar("Unsaved changes", "Recovered editor drafts", onClose)
        val list = drafts
        when {
            list == null -> CircularProgressIndicator(Modifier.padding(24.dp), color = Fx.accent)
            list.isEmpty() -> CenterNote("No unsaved changes are waiting.")
            else -> androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxSize()) {
                items(list.size, key = { list[it].key }) { i ->
                    val d = list[i]
                    Row(Modifier.fillMaxWidth().clickable { selected = d }.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(d.fileName, style = MaterialTheme.typography.bodyLarge, color = Fx.fg, maxLines = 1)
                            Text(d.address, style = MaterialTheme.typography.bodySmall, color = Fx.muted, maxLines = 2)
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
            "Discard unsaved changes?",
            "The unsaved changes to ${d.fileName} will be deleted. The file itself is not changed.",
            listOf("Cancel", "Discard"), destructive = setOf(1),
            onChoice = { choice ->
                if (choice == 1) { store.delete(d.key); drafts = drafts?.filter { it.key != d.key } }
                confirmDelete = null
            },
            onDismiss = { confirmDelete = null },
        )
    }
}

internal fun toast(context: Context, text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
