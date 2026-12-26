// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import dev.muntedcrocodile.filexplorer.archive.ArchivePasswords
import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.validateName
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.fs.visibleText
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ConflictQuestion
import dev.muntedcrocodile.filexplorer.jobs.JobManager
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.ops.Operations
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.remote.RemoteNotes
import dev.muntedcrocodile.filexplorer.workspace.Format
import dev.muntedcrocodile.filexplorer.workspace.SizeFormat
import dev.muntedcrocodile.filexplorer.workspace.Strftime
import dev.muntedcrocodile.filexplorer.workspace.ViewSettings
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import dev.muntedcrocodile.filexplorer.workspace.WorkspaceState
import dev.muntedcrocodile.filexplorer.workspace.remoteOrigin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.UUID

/** Outlives the dialog that starts an action: closing a dialog must not stop or lose it. */
private val actionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

/** Every failure these dialogs show becomes text here. */
private fun failureText(e: Throwable): String =
    (e as? FsException)?.userMessage ?: e.message ?: "The reason was not reported. Check the item before trying again."

/** The submitting dialog can close while the journal owner saves the job. */
internal fun startFileJob(label: String, submit: suspend () -> String) {
    actionScope.launch {
        try {
            submit()
            AppState.show("$label started (see Jobs)")
        } catch (e: IOException) {
            AppState.show(e.message ?: "Could not save the job")
        } catch (e: FsException) {
            AppState.show(e.userMessage)
        }
    }
}

/**
 * The filesystem action of one open dialog. The dialog stays open while it runs, so a failure keeps
 * what was typed. State is held outside the composition: the action and its result survive a
 * configuration change, and a result that arrives after the dialog has gone is still reported.
 */
@Stable
internal class DialogAction(
    private val shown: () -> Boolean,
    private val report: (String) -> Unit = AppState::show,
    private val scope: CoroutineScope = actionScope,
) {
    var running by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    /** Running, or failed with its reason still shown. */
    val unsettled get() = running || error != null

    /** The input changed, so the last failure no longer describes it. */
    fun edited() { error = null }

    /**
     * Runs [work] unless it is already running. [work] returns null, or what went wrong when only
     * part of it could be done. [failed] introduces an error reported outside the dialog, and
     * [onDone] runs only while the dialog is still open. Notes that [work] tells join its result.
     */
    fun run(success: String, failed: String, onDone: () -> Unit, work: suspend () -> String?) {
        if (running) return
        running = true
        error = null
        scope.launch {
            val notes = mutableListOf<String>()
            fun told(result: String) = if (notes.isEmpty()) result else (listOf(result.trimEnd('.')) + notes).joinToString(". ")
            var late: String? = null
            val problem = try { RemoteNotes.to({ notes += it }, work).also { late = it } }
                catch (e: Exception) { failureText(e).also { late = "$failed: $it" } }
            running = false
            when {
                problem == null -> { if (shown()) onDone(); report(told(success)) }
                shown() -> { error = told(problem) }
                else -> late?.let { report(told(it)) }
            }
        }
    }
}

/** One opening of a dialog. It is the same one after the activity is recreated, because [req] is. */
private class DialogOpening(val req: DialogRequest, val id: String) {
    val action = DialogAction({ AppState.dialog === req })
}

private var latestOpening: DialogOpening? = null

private fun opening(req: DialogRequest): DialogOpening = latestOpening?.takeIf { it.req === req }
    ?: DialogOpening(req, UUID.randomUUID().toString()).also { latestOpening = it }

internal fun actionOf(req: DialogRequest): DialogAction = opening(req).action

/** Names the opening of [req]. What was typed is saved under this name and restored only for it. */
internal fun openingId(req: DialogRequest): String = opening(req).id

/** [req] is the dialog that was open as [id] before Android ended the process. */
internal fun continueOpening(req: DialogRequest, id: String) { latestOpening = DialogOpening(req, id) }

/**
 * Saves an input with the [opening] of the dialog it was typed in. Compose keeps saved values that
 * nothing asked for and gives them to the next dialog in the same place in the code. After process
 * death that dialog can be for another item, so values from any other opening are dropped.
 */
@Suppress("UNCHECKED_CAST")
internal fun <T : Any> inputSaver(
    opening: String, write: (T) -> Any = { it }, read: (Any) -> T = { it as T },
): Saver<MutableState<T>, Any> = Saver(
    save = { arrayListOf(opening, write(it.value)) },
    restore = { saved -> (saved as? List<*>)?.takeIf { it.size == 2 && it[0] == opening }?.get(1)?.let { mutableStateOf(read(it)) } },
)

/** The only way a dialog here keeps input through activity recreation. Never use rememberSaveable directly. */
@Composable
private fun <T : Any> rememberInput(req: DialogRequest, initial: () -> T): MutableState<T> =
    rememberSaveable(saver = inputSaver<T>(openingId(req))) { mutableStateOf(initial()) }

@Composable
private fun rememberLocation(req: DialogRequest, initial: () -> Location): MutableState<Location> =
    rememberSaveable(saver = inputSaver<Location>(openingId(req), { it.toJson().toString() }, { Location.fromJson(org.json.JSONObject(it as String)) })) {
        mutableStateOf(initial())
    }

/** Runs [change] on IO, then refreshes the tabs showing [dir] (all tabs when null), also after a failure. */
private suspend fun <T> changeIn(dir: Location?, change: () -> T): T =
    try { fileIo { change() } } finally { Workspace.refreshShowing(dir) }

/**
 * Tries [change] on every item and returns null, or how many [what] ("Permissions") were changed and
 * why the others were not. Without a connection or a sign-in the rest would fail too, each after
 * another wait, prompt or refused sign-in, so those are not tried and the text says so.
 */
internal fun changeEach(items: List<Entry>, what: String, change: (Entry) -> Unit): String? {
    if (items.size == 1) {
        change(items[0])
        return null
    }
    val failures = mutableListOf<String>()
    var tried = 0
    for (item in items) {
        tried++
        try { change(item) } catch (e: Exception) {
            failures += "${visibleName(item.name)}: ${failureText(e)}"
            if (e is CancellationException || (e as? FsException)?.error in setOf(FsError.AUTH, FsError.DISCONNECTED, FsError.CANCELLED)) break
        }
    }
    if (failures.isEmpty()) return null
    return buildList {
        add("$what changed for ${tried - failures.size} of ${items.size} items.")
        addAll(failures.take(3))
        if (failures.size > 3) add("${failures.size - 3} more could not be changed.")
        if (tried < items.size) add("Not tried: ${items.size - tried}.")
    }.joinToString("\n")
}

/** The mode typed as [text], or null when it is not an octal mode. */
internal fun octalMode(text: String): Int? = text.toIntOrNull(8)?.takeIf { it in 0..0xfff }

/** Whether [text] can be applied as a numeric id. Blank keeps the present one. */
internal fun validId(text: String): Boolean = text.isEmpty() || text.toIntOrNull() != null

/** Why [name] cannot be used, or null while it is empty or usable. */
internal fun nameProblem(name: String): String? = try {
    if (name.isNotEmpty()) validateName(name)
    null
} catch (_: FsException) {
    "A name cannot be \".\" or \"..\" and cannot contain \"/\"."
}

/**
 * A title holding a file name. It does not scroll, so a long one must not take the room of the buttons.
 * With [inBody] it belongs at the top of the [DialogBody] instead, and the dialog has no title of its own.
 */
@Stable
internal class DialogTitle(val text: String, val inBody: Boolean = false) {
    var cut by mutableStateOf(false)
}

@Composable
private fun rememberTitle(text: String, inBody: Boolean = false): DialogTitle = remember(text, inBody) { DialogTitle(text, inBody) }

/**
 * Whether a title and two rows of buttons would leave the text between them too little room to read
 * or scroll it, as in landscape at a large font size.
 */
internal fun tooLowForTitle(windowHeight: Dp, fontScale: Float): Boolean = windowHeight < 300.dp * fontScale

@Composable
private fun TitleText(title: DialogTitle) {
    Text(title.text, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, onTextLayout = { title.cut = it.hasVisualOverflow })
}

/**
 * Dialog content that scrolls: the buttons keep their place, so long or enlarged text would be cut off.
 * It starts with the whole [title] when that did not fit above, or was left out there.
 */
@Composable
internal fun DialogBody(title: DialogTitle? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState())) {
        if (title != null) {
            if (title.inBody) Text(title.text, color = AlertDialogDefaults.titleContentColor, fontSize = 14.sp)
            else if (title.cut) Text(title.text, fontSize = 11.sp)
        }
        content()
    }
}

/** What a dialog has to say at the moment. */
internal data class Status(val text: String, val color: Color)

private fun problem(text: String) = Status(text, Fx.danger)
private fun notice(text: String) = Status(text, Fx.muted)
private fun warning(text: String) = Status(text, Fx.warn)

/** One message at a time: the running action, then what is wrong with the input, then why the action failed. */
internal fun actionStatus(action: DialogAction, inputProblem: String? = null): Status? = when {
    action.running -> notice("Working… Closing this dialog does not stop it.")
    else -> (inputProblem ?: action.error)?.let(::problem)
}

/**
 * Always call this, with null while there is nothing to say. TalkBack announces a changed text, but
 * probably not one that is added to the screen together with its live region.
 */
@Composable
private fun DialogStatus(status: Status?) {
    Text(visibleText(status?.text.orEmpty()), fontSize = 11.sp, color = status?.color ?: Fx.muted,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.then(if (status == null) Modifier.size(1.dp) else Modifier))
}

@Composable
private fun RetryButton(onRetry: () -> Unit) {
    Box(Modifier.padding(vertical = 4.dp)) { BarButton("Retry", onClick = onRetry) }
}

/** The keyboard's Done key confirms the dialog. While it cannot be confirmed, Done only hides the keyboard. */
private fun confirmOnDone(enabled: Boolean, confirm: () -> Unit) =
    KeyboardActions(onDone = { if (enabled) confirm() else defaultKeyboardAction(ImeAction.Done) })

private val doneKey = KeyboardOptions(imeAction = ImeAction.Done)

/** Leaves the dialog. A running action is not cancelled, so the button must not say so. */
@Composable
private fun LeaveButton(action: DialogAction, close: () -> Unit) {
    TextButton(close) { Text(if (action.running) "Close" else "Cancel") }
}

@Composable
fun DialogHost() {
    val req = AppState.dialog ?: return
    val close = { if (AppState.dialog === req) AppState.dialog = null }
    when (req) {
        is DialogRequest.Details -> DetailsDialog(req, close)
        is DialogRequest.FolderInfo -> FolderInfoDialog(req, close)
        is DialogRequest.Create -> CreateDialog(req, close)
        is DialogRequest.Rename -> RenameDialog(req, close)
        is DialogRequest.Delete -> DeleteDialog(req, close)
        is DialogRequest.Transfer -> TransferDialog(req, close)
        is DialogRequest.Chmod -> ChmodDialog(req, close)
        is DialogRequest.Chown -> ChownDialog(req, close)
        is DialogRequest.Link -> LinkDialog(req, close)
        is DialogRequest.GoToPath -> GoToPathDialog(req, close)
        is DialogRequest.Bookmark -> BookmarkDialog(req, close)
        is DialogRequest.Compress -> FeatureDialogs.CompressDialog(req, close)
        is DialogRequest.Extract -> FeatureDialogs.ExtractDialog(req, close)
        is DialogRequest.ArchiveCopy -> FeatureDialogs.ArchiveCopyDialog(req, close)
        is DialogRequest.ArchivePassword -> FeatureDialogs.ArchivePasswordDialog(req, close)
        is DialogRequest.Message -> AlertDialog(onDismissRequest = close, confirmButton = { TextButton(close) { Text("OK") } },
            title = { Text(req.title) }, text = { DialogBody { Text(req.text, fontSize = 12.sp) } })
    }
}

/** An ellipsis means that a dialog follows. Deleting asks too, but its name stays as it is everywhere. */
internal enum class DetailAction(val label: String) {
    OPEN("Open"), EDIT("Edit as text"), OPEN_WITH("Open with…"), EXTRACT("Extract…"), NEW_TAB("Open in new tab"),
    RENAME("Rename…"), COPY("Copy to…"), MOVE("Move to…"), DELETE("Delete"),
    SHA256("SHA-256 checksum"), SHA512("SHA-512 checksum"), CHMOD("Permissions (chmod)…"), CHOWN("Owner and group (chown)…"),
    SYMLINK("Create symbolic link…"), HARD_LINK("Create hard link…"), SHARE("Share…"), COPY_ADDRESS("Copy address"),
}

/** Actions that can work on [e], in display order. "Open" already browses an archive. */
internal fun detailActions(e: Entry, archive: Boolean): List<DetailAction> = DetailAction.entries.filter {
    it.worksAt(e.location) && when (it) {
        DetailAction.OPEN, DetailAction.EDIT, DetailAction.OPEN_WITH, DetailAction.SHA256, DetailAction.SHA512,
        DetailAction.HARD_LINK, DetailAction.SHARE -> !e.isDirectory
        DetailAction.EXTRACT -> archive
        DetailAction.NEW_TAB -> e.isDirectory
        else -> true
    }
}

/** What a document provider allows, or what an archive says about its item. */
internal fun entryNotes(e: Entry): Pair<String, String>? {
    val (title, words) = when (e.location) {
        is Location.Document -> "Provider allows" to listOf("writable" to "write", "deletable" to "delete", "renamable" to "rename", "movable" to "move")
        is Location.Archive -> "Archive notes" to listOf("encrypted" to "encrypted", "hardlink" to "hard link", "derived" to "folder not recorded in the archive")
        else -> return null
    }
    return words.filter { it.first in e.synthetic }.joinToString(", ") { it.second }.takeIf { it.isNotEmpty() }?.let { title to it }
}

/** An owner or group in Details. The name can come from an archive or a server. */
internal fun accountText(name: String?, id: Int?): String {
    val shown = name?.let(::visibleName)
    return if (id != null) "${shown ?: "unresolved"} ($id)" else shown ?: "not reported"
}

/** Said above details that are only what the listing showed, because reading them again failed. */
internal fun staleDetails(name: String, e: Exception): String =
    (if ((e as? FsException)?.error == FsError.NOT_FOUND) "\"${visibleName(name)}\" no longer exists."
    else "Could not refresh these details. ${failureText(e).trimEnd('.')}.") + " These are the last known values."

/** An archive member is read with the copy and password of its tab. */
internal suspend fun currentEntry(req: DialogRequest.Details): Entry = readEntry(req.entry.location, req.tabId)

private suspend fun readEntry(location: Location, tabId: String): Entry =
    ArchivePasswords.withTab(tabId) { fileIo { FileSystems.of(location).stat(location) } }

private fun detailRows(e: Entry, s: ViewSettings): List<Pair<String, String>> {
    fun t(v: Long?) = if (v == null) "not reported" else Strftime.format(v, s.timeFormat, s.utc) + if (s.utc) " UTC" else ""
    return buildList {
        add("Name" to visibleName(e.name))
        add("Address" to visibleName(e.location.display))
        add("Type" to e.type.name.lowercase().replace('_', ' '))
        add("Size" to (e.size?.let { "${Format.size(it, SizeFormat.EXACT)} bytes (${Format.size(it, s.sizeFormat)})" } ?: "not reported"))
        add("Mode" to (e.mode?.let { "${Format.mode(e.type, it)} (${Format.octal(it)})" } ?: "not reported"))
        add("Links" to (e.links?.toString() ?: "not reported"))
        add("Owner" to accountText(e.owner, e.uid))
        add("Group" to accountText(e.group, e.gid))
        add("Modified" to t(e.modified))
        add("Accessed" to t(e.accessed))
        add("Changed" to t(e.changed))
        add("Inode" to (e.inode?.toString() ?: "not reported"))
        add("Device" to (e.device?.let { "$it (major ${(it shr 8) and 0xfff}, minor ${(it and 0xff) or ((it shr 12) and 0xfff00)})" } ?: "not reported"))
        add("Blocks" to (e.blocks?.let { "$it × 512 B = ${Format.size(it * 512, s.sizeFormat)}" } ?: "not reported"))
        e.linkTarget?.let { add("Link target" to visibleName(it) + if (e.targetType == null) " (does not resolve)" else " (${e.targetType?.name?.lowercase()})") }
        e.mimeType?.let { add("MIME type" to visibleName(it)) }
        entryNotes(e)?.let { add(it) }
    }
}

@Composable
private fun DetailRows(rows: List<Pair<String, String>>) = rows.forEach { (k, v) ->
    Row(Modifier.padding(vertical = 1.dp).semantics(mergeDescendants = true) {}) {
        Text(k, color = Fx.muted, fontSize = 10.sp, modifier = Modifier.weight(0.32f))
        Text(v, fontSize = 11.sp, modifier = Modifier.weight(0.68f))
    }
}

/** Never signs in to a server that is not the one [location] was saved for. */
internal suspend fun readFolderInfo(req: DialogRequest.FolderInfo): Entry {
    req.location.remoteOrigin()?.let {
        if (!Remote.store.matches(it)) throw FsException(FsError.INVALID, "Its saved connection has changed or was removed.")
    }
    return readEntry(req.location, req.tabId)
}

internal fun folderInfoProblem(e: Throwable): String = "Could not read this folder. ${failureText(e)}"

/** The details of a place or bookmark, without actions that would change the folder. */
@Composable
private fun FolderInfoDialog(req: DialogRequest.FolderInfo, close: () -> Unit) {
    val read by produceState<Result<Entry>?>(null, req) {
        value = try {
            Result.success(readFolderInfo(req))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    val ws by Workspace.state.collectAsState()
    val settings = ws.tab(req.tabId)?.let(ws::settingsFor) ?: ws.defaults
    val title = rememberTitle(visibleName(req.name))
    AlertDialog(onDismissRequest = close, confirmButton = { TextButton(close) { Text("Close") } },
        title = { TitleText(title) },
        text = {
            DialogBody(title) {
                val result = read
                DialogStatus(if (result == null) notice("Reading…") else result.exceptionOrNull()?.let { problem(folderInfoProblem(it)) })
                DetailRows(result?.getOrNull()?.let { detailRows(it, settings) } ?: listOf("Address" to visibleName(req.location.display)))
            }
        })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DetailsDialog(req: DialogRequest.Details, close: () -> Unit) {
    val context = LocalContext.current
    val read by produceState(req.entry to null as String?, req.entry) {
        value = try {
            currentEntry(req) to null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            req.entry to staleDetails(req.entry.name, e)
        }
    }
    val (e, stale) = read
    val s = Workspace.state.collectAsState().value.let { it.tab(req.tabId)?.let { t -> it.settingsFor(t) } ?: it.defaults }
    val entryParent = if (Integration.looksLikeArchive(e)) rememberParent(e.location) else null
    fun run(action: DetailAction) {
        when (action) {
            DetailAction.OPEN -> { close(); Integration.open(context, req.tabId, e) }
            DetailAction.EDIT -> { close(); Integration.edit(req.tabId, e) }
            DetailAction.OPEN_WITH -> { close(); Integration.openExternally(context, e, req.tabId) }
            DetailAction.EXTRACT -> {
                val parent = entryParent?.location
                if (parent != null) AppState.dialog = DialogRequest.Extract(e.location, parent, tabId = req.tabId)
                else AppState.show(if (entryParent == null) "Resolving parent folder…" else "Parent folder unavailable")
            }
            DetailAction.NEW_TAB -> { close(); Workspace.openTab(e.location) }
            DetailAction.RENAME -> AppState.dialog = DialogRequest.Rename(e, req.tabId)
            DetailAction.COPY -> AppState.dialog = DialogRequest.Transfer(listOf(e), false, req.tabId)
            DetailAction.MOVE -> AppState.dialog = DialogRequest.Transfer(listOf(e), true, req.tabId)
            DetailAction.DELETE -> AppState.dialog = DialogRequest.Delete(listOf(e), req.tabId)
            DetailAction.SHA256 -> { close(); startFileJob("Checksum job") { Operations.checksum(listOf(e.location), "SHA-256", req.tabId) } }
            DetailAction.SHA512 -> { close(); startFileJob("Checksum job") { Operations.checksum(listOf(e.location), "SHA-512", req.tabId) } }
            DetailAction.CHMOD -> AppState.dialog = DialogRequest.Chmod(listOf(e), req.tabId)
            DetailAction.CHOWN -> AppState.dialog = DialogRequest.Chown(listOf(e), req.tabId)
            DetailAction.SYMLINK -> AppState.dialog = DialogRequest.Link(e, false, req.tabId)
            DetailAction.HARD_LINK -> AppState.dialog = DialogRequest.Link(e, true, req.tabId)
            DetailAction.SHARE -> { close(); Integration.share(context, listOf(e), req.tabId) }
            DetailAction.COPY_ADDRESS -> {
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("address", e.location.display))
                AppState.show("Address copied")
            }
        }
    }
    val title = rememberTitle(visibleName(e.name))
    AlertDialog(onDismissRequest = close, confirmButton = { TextButton(close) { Text("Close") } },
        title = { TitleText(title) },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
                DialogStatus(stale?.let(::warning))
                DetailRows(detailRows(e, s))
                Text("Actions", color = Fx.muted, fontSize = 10.sp, modifier = Modifier.padding(top = 8.dp, bottom = 2.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    detailActions(e, Integration.looksLikeArchive(e)).forEach { action -> BarButton(action.label) { run(action) } }
                }
            }
        })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CreateDialog(req: DialogRequest.Create, close: () -> Unit) {
    val action = remember(req) { actionOf(req) }
    var name by rememberInput(req) { "" }
    var folder by rememberInput(req) { true }
    val ready = name.isNotEmpty() && nameProblem(name) == null && !action.running
    fun confirm() {
        val (newName, asFolder) = name to folder
        action.run("Created \"${visibleName(newName)}\"", "Could not create \"${visibleName(newName)}\"", close) {
            changeIn(req.dir) {
                val fs = FileSystems.of(req.dir)
                if (asFolder) fs.createDirectory(req.dir, newName) else fs.createFile(req.dir, newName)
            }
            null
        }
    }
    val title = rememberTitle("New in ${visibleName(req.dir.name)}")
    AlertDialog(onDismissRequest = close,
        title = { TitleText(title) },
        text = {
            DialogBody(title) {
                FlowRow(Modifier.selectableGroup()) {
                    ChoiceRow("Folder", folder, enabled = !action.running) { folder = true; action.edited() }
                    ChoiceRow("Empty file", !folder, enabled = !action.running) { folder = false; action.edited() }
                }
                OutlinedTextField(name, { name = it; action.edited() }, singleLine = true, readOnly = action.running, label = { Text("Name") },
                    keyboardOptions = doneKey, keyboardActions = confirmOnDone(ready, ::confirm))
                DialogStatus(actionStatus(action, nameProblem(name)))
            }
        },
        confirmButton = {
            TextButton(::confirm, enabled = ready) { Text("Create") }
        },
        dismissButton = { LeaveButton(action, close) })
}

@Composable
private fun RenameDialog(req: DialogRequest.Rename, close: () -> Unit) {
    val action = remember(req) { actionOf(req) }
    var name by rememberInput(req) { req.entry.name }
    val parent = rememberParent(req.entry.location)?.location
    val ready = name.isNotEmpty() && name != req.entry.name && nameProblem(name) == null && !action.running
    fun confirm() {
        val newName = name
        action.run("Renamed to \"${visibleName(newName)}\"", "Could not rename \"${visibleName(req.entry.name)}\"",
            { close(); AppState.clearSelection(req.tabId) }) {
            changeIn(parent) { FileSystems.of(req.entry.location).rename(req.entry.location, newName) }
            null
        }
    }
    AlertDialog(onDismissRequest = close, title = { Text("Rename", fontSize = 14.sp) },
        text = {
            DialogBody {
                OutlinedTextField(name, { name = it; action.edited() }, singleLine = true, readOnly = action.running, label = { Text("New name") },
                    keyboardOptions = doneKey, keyboardActions = confirmOnDone(ready, ::confirm))
                DialogStatus(actionStatus(action, nameProblem(name)))
            }
        },
        confirmButton = {
            TextButton(::confirm, enabled = ready) { Text("Rename") }
        },
        dismissButton = { LeaveButton(action, close) })
}

/**
 * Document providers and WebDAV delete a directory with whatever it holds at that moment. The other
 * backends refuse one that is not empty. A server whose kind is unknown counts as the first sort.
 */
internal fun deleteMayExceedList(items: List<Entry>, protocol: (String) -> Protocol?): Boolean = items.any { item ->
    item.type == EntryType.DIRECTORY && when (val at = item.location) {
        is Location.Document -> true
        is Location.Remote -> protocol(at.connectionId) !in setOf(Protocol.SFTP, Protocol.SMB)
        is Location.Local, is Location.Archive -> false
    }
}

@Composable
private fun DeleteDialog(req: DialogRequest.Delete, close: () -> Unit) {
    var plan by remember(req) { mutableStateOf<org.json.JSONObject?>(null) }
    var paths by remember(req) { mutableStateOf(emptyList<String>()) }
    var error by remember(req) { mutableStateOf<String?>(null) }
    var attempt by remember(req) { mutableIntStateOf(0) }
    // Details can put this question where its own Delete button was, and a tap repeated while the items
    // are checked must not confirm a list that has only just appeared.
    val answers = remember { PromptGuard<org.json.JSONObject>() }
    LaunchedEffect(req, attempt) {
        error = null
        try {
            val (confirmed, names) = fileIo {
                val confirmed = Operations.prepareDelete(req.items)
                confirmed to Operations.deletePaths(confirmed)
            }
            paths = names
            plan = confirmed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = "Nothing was deleted. ${failureText(e)}"
        }
    }
    val mayExceedList = deleteMayExceedList(req.items) { Remote.store.get(it)?.protocol }
    val title = rememberTitle("Permanently delete ${visibleName(Operations.describe(req.items.map { it.location }))}?")
    AlertDialog(onDismissRequest = close,
        title = { plan?.let { ReadInFront(answers, it) }; TitleText(title) },
        text = {
            DialogBody(title) {
                Text("This cannot be undone: there is no trash." +
                    (if (mayExceedList) " Deleting a folder here can also remove hidden or newly added items that are not in this list." else "") +
                    " Symbolic links are removed, not followed.", fontSize = 12.sp)
                DialogStatus(error?.let(::problem)
                    ?: notice(plan?.let { "Checked ${it.getJSONArray("plan").length()} item(s)" } ?: "Checking items…"))
                if (error != null) RetryButton { attempt++ }
                LazyColumn(Modifier.heightIn(max = 240.dp)) {
                    items(paths) { Text("• " + visibleName(it), fontSize = 11.sp, color = Fx.muted) }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = plan != null, onClick = {
                val confirmed = plan ?: return@TextButton
                answers.answer(confirmed) {
                    close(); AppState.clearSelection(req.tabId)
                    startFileJob("Delete") { Operations.delete(confirmed) }
                }
            }) { Text("Delete permanently", color = Fx.danger) }
        },
        dismissButton = { TextButton(close) { Text("Cancel") } })
}

private data class ParentLookup(val location: Location?)

@Composable
private fun rememberParent(location: Location): ParentLookup? = key(location) {
    produceState<ParentLookup?>(null, location) {
        value = fileIo { ParentLookup(Integration.parentOrNull(location)) }
    }.value
}

internal fun transferDestinations(ws: WorkspaceState, owner: String): List<Pair<String, Location>> {
    val peer = when (owner) {
        ws.active -> ws.split
        ws.split -> ws.active
        else -> null
    }
    return buildList {
        ws.tab(peer)?.let { add("Other pane" to it.location) }
        ws.tabs.filter { it.id != owner }.forEach { add("Tab" to it.location) }
        ws.bookmarks.forEach { add("Bookmark ${visibleName(it.name)}" to it.location) }
    }.distinctBy { it.second }.filter { it.second != ws.tab(owner)?.location }
}

/** The first destination that can be used, or [source], which asks the user to choose one. */
internal fun defaultDestination(candidates: List<Pair<String, Location>>, source: Location?, available: (Location) -> Boolean): Location? =
    candidates.firstOrNull { available(it.second) }?.second ?: source

/** Whether a transfer can go to the chosen destination. */
internal sealed interface DestinationCheck {
    /** The items are already there: nothing was chosen yet, which is not an error. */
    data object Choose : DestinationCheck
    data object Unavailable : DestinationCheck
    data object Checking : DestinationCheck
    data class Ready(val keepsTime: Boolean) : DestinationCheck
    data class Failed(val reason: String) : DestinationCheck
}

/** [result] is null until the check of [dest] has finished. */
internal fun destinationCheck(dest: Location, source: Location?, unavailable: Boolean, result: DestinationCheck?): DestinationCheck = when {
    dest == source -> DestinationCheck.Choose
    unavailable -> DestinationCheck.Unavailable
    else -> result ?: DestinationCheck.Checking
}

/** Items in an archive are read with the copy and password of their tab, as the job will. */
internal suspend fun checkTransfer(req: DialogRequest.Transfer, dest: Location) {
    ArchivePasswords.withTab(req.tabId) { Operations.checkDestination(req.items, dest) }
}

@Composable
private fun TransferDialog(req: DialogRequest.Transfer, close: () -> Unit) {
    val ws by Workspace.state.collectAsState()
    val source = ws.tab(req.tabId)?.location
    val candidates = remember(ws, req.tabId) { transferDestinations(ws, req.tabId) }
    var dest by rememberLocation(req) {
        defaultDestination(candidates, source) { it.remoteOrigin()?.let(Remote.store::matches) ?: true } ?: Workspace.home
    }
    var picking by rememberInput(req) { false }
    var verify by rememberInput(req) { ws.transfer.verify }
    var keepTime by rememberInput(req) { ws.transfer.keepTimes }
    var keepMode by rememberInput(req) { ws.transfer.keepPermissions }
    var result by remember(req, dest) { mutableStateOf<DestinationCheck?>(null) }
    var attempt by remember(req, dest) { mutableIntStateOf(0) }
    val stale = unavailable(dest)
    val check = destinationCheck(dest, source, stale, result)
    val supportsTime = (check as? DestinationCheck.Ready)?.keepsTime == true
    LaunchedEffect(req, dest, source, stale, attempt) {
        result = null
        if (dest == source || stale) return@LaunchedEffect
        val target = dest
        result = try {
            DestinationCheck.Ready(fileIo {
                checkTransfer(req, target)
                FileSystems.of(target).capabilities(target).setModified
            })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DestinationCheck.Failed(failureText(e))
        }
    }
    if (picking) {
        FolderPicker(req, if (stale) Workspace.home else dest, onPick = { dest = it; picking = false }, onCancel = { picking = false })
        return
    }
    val title = rememberTitle("${if (req.move) "Move" else "Copy"} ${visibleName(Operations.describe(req.items.map { it.location }))}")
    AlertDialog(onDismissRequest = close,
        title = { ShieldTapsBehind(); TitleText(title) },
        text = {
            DialogBody(title) {
                Text("Destination", color = Fx.muted, fontSize = 10.sp)
                val browsed = dest != source && candidates.none { it.second == dest }
                Column(Modifier.selectableGroup()) {
                    candidates.forEach { (label, loc) ->
                        val available = !unavailable(loc)
                        ChoiceRow(dest == loc, { dest = loc }, Modifier.fillMaxWidth(), available) {
                            Column {
                                Text(if (available) label else "$label · unavailable", fontSize = 10.sp, color = if (available) Fx.muted else Fx.warn)
                                Text(visibleName(loc.display), fontSize = 11.sp)
                            }
                        }
                    }
                    ChoiceRow(browsed, { picking = true }, Modifier.fillMaxWidth()) {
                        Column { Text("Browse…", fontSize = 11.sp, color = Fx.accent); if (browsed) Text(visibleName(dest.display), fontSize = 11.sp) }
                    }
                }
                DialogStatus(when (check) {
                    DestinationCheck.Choose -> notice("Choose a destination.")
                    DestinationCheck.Unavailable -> problem("Remote location unavailable. Choose \"Use current connection…\" in its tab or bookmark first.")
                    DestinationCheck.Checking -> notice("Checking destination…")
                    is DestinationCheck.Failed -> problem(check.reason)
                    is DestinationCheck.Ready -> null
                })
                if (check is DestinationCheck.Failed) RetryButton { attempt++ }
                CheckRow(if (check is DestinationCheck.Ready && !supportsTime) "This destination cannot preserve modification times"
                    else "Keep modification times where supported", keepTime && supportsTime, enabled = supportsTime) { keepTime = it }
                CheckRow("Keep permissions where possible", keepMode) { keepMode = it }
                if (!req.move) CheckRow("Verify copies by SHA-256 read-back", verify) { verify = it }
                if (req.move) Text("When a move copies a file, SHA-256 read-back verifies it before deletion.", fontSize = 10.sp, color = Fx.muted)
                Text("Existing items are never silently replaced: you'll be asked to replace, skip or keep both.", fontSize = 10.sp, color = Fx.muted)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val d = dest
                close(); AppState.clearSelection(req.tabId)
                val o = Operations.TransferOptions(verify, keepTime && supportsTime, keepMode)
                startFileJob(if (req.move) "Move" else "Copy") {
                    val sources = req.items.map { it.location }
                    if (req.move) Operations.move(sources, d, o, req.tabId) else Operations.copy(sources, d, o, req.tabId)
                }
            }, enabled = check is DestinationCheck.Ready) { Text(if (req.move) "Move" else "Copy") }
        },
        dismissButton = { TextButton(close) { Text("Cancel") } })
}

/** What the folder browser shows for the directory it is in. */
internal sealed interface PickerState {
    data object Loading : PickerState
    data class Listed(val folders: List<Entry>, val note: String?) : PickerState
    data class Failed(val reason: String) : PickerState
}

/** The directories of [listing]. An incomplete listing always says so. */
internal fun pickerState(listing: Listing) = PickerState.Listed(
    listing.entries.filter { it.isDirectory }.sortedBy { it.name.lowercase() },
    if (listing.complete) null else listing.note ?: "Some items could not be read, so folders may be missing.",
)

/** Minimal folder browser used to pick a destination for [req]. */
@Composable
private fun FolderPicker(req: DialogRequest, start: Location, onPick: (Location) -> Unit, onCancel: () -> Unit) {
    var current by rememberLocation(req) { start }
    var attempt by remember { mutableIntStateOf(0) }
    val folder = current
    val state by key(folder, attempt) {
        produceState<PickerState>(PickerState.Loading) {
            value = try {
                fileIo { pickerState(FileSystems.of(folder).list(folder)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PickerState.Failed(failureText(e))
            }
        }
    }
    val parent = rememberParent(current)?.location
    AlertDialog(onDismissRequest = onCancel, title = { Text("Choose folder", fontSize = 14.sp) },
        text = {
            Column {
                // A long address must leave room for the folders at large font sizes.
                Text(visibleName(current.display), fontSize = 11.sp, color = Fx.accent, modifier = Modifier.heightIn(max = 96.dp).verticalScroll(rememberScrollState()))
                // The status keeps its place below the list, so rows do not move under a finger.
                LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 380.dp)) {
                    if (parent != null) item { PickerRow("../", Fx.accent) { current = parent } }
                    items((state as? PickerState.Listed)?.folders.orEmpty()) { e -> PickerRow(visibleName(e.name) + "/", Fx.fg) { current = e.location } }
                    item {
                        Text("To use another storage or connection, open it in a tab or bookmark it first.",
                            color = Fx.muted, fontSize = 10.sp, modifier = Modifier.padding(top = 6.dp))
                    }
                }
                DialogStatus(when (val shown = state) {
                    PickerState.Loading -> notice("Loading…")
                    is PickerState.Failed -> problem(shown.reason)
                    is PickerState.Listed -> shown.note?.let(::warning) ?: if (shown.folders.isEmpty()) notice("No folders here") else null
                })
                if (state is PickerState.Failed) RetryButton { attempt++ }
            }
        },
        confirmButton = { TextButton({ onPick(folder) }, enabled = state is PickerState.Listed) { Text("Use this folder") } },
        dismissButton = { TextButton(onCancel) { Text("Cancel") } })
}

@Composable
private fun PickerRow(label: String, color: Color, onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(6.dp)) { Text(label, color = color, fontSize = 12.sp) }
}

/** One permission bit: a short [label] to see and the full meaning to hear. */
@Composable
private fun ModeBox(label: String, spoken: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.heightIn(min = 48.dp).toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange)
        .semantics { contentDescription = spoken }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, null, enabled = enabled, modifier = Modifier.padding(horizontal = 12.dp))
        Text(label, fontSize = 11.sp, modifier = Modifier.clearAndSetSemantics {})
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChmodDialog(req: DialogRequest.Chmod, close: () -> Unit) {
    val action = remember(req) { actionOf(req) }
    val first = req.items.first()
    var mode by rememberInput(req) { first.mode ?: 0x1a4 } // 0644
    var text by rememberInput(req) { Format.octal(mode) }
    val caps by produceState<Capabilities?>(null) {
        value = fileIo { runCatching { FileSystems.of(first.location).capabilities(first.location) }.getOrNull() }
    }
    val bits = listOf("Owner" to listOf(0x100, 0x80, 0x40), "Group" to listOf(0x20, 0x10, 0x8), "Others" to listOf(0x4, 0x2, 0x1))
    val title = rememberTitle("Permissions: ${visibleName(Operations.describe(req.items.map { it.location }))}")
    AlertDialog(onDismissRequest = close, title = { TitleText(title) },
        text = {
            DialogBody(title) {
                DialogStatus(if (caps?.chmod == false) warning("This location does not support changing permissions. ${caps?.note ?: ""}") else null)
                if (req.items.size > 1) Text("Starting from the mode of \"${visibleName(first.name)}\". All ${req.items.size} items get the mode below.",
                    fontSize = 11.sp, color = Fx.muted)
                if (first.mode == null) Text("The present mode was not reported, so this starts from ${Format.octal(0x1a4)}.", fontSize = 11.sp, color = Fx.muted)
                fun set(bit: Int, on: Boolean) { mode = if (on) mode or bit else mode and bit.inv(); text = Format.octal(mode); action.edited() }
                bits.forEach { (who, b) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(who, fontSize = 11.sp, modifier = Modifier.weight(1f).clearAndSetSemantics {})
                        listOf("r" to "read", "w" to "write", "x" to "execute").forEachIndexed { i, (letter, word) ->
                            ModeBox(letter, "$who $word", mode and b[i] != 0, !action.running) { set(b[i], it) }
                        }
                    }
                }
                FlowRow {
                    listOf(Triple("setuid", "Set user ID", 0x800), Triple("setgid", "Set group ID", 0x400), Triple("sticky", "Sticky", 0x200)).forEach { (label, spoken, b) ->
                        ModeBox(label, spoken, mode and b != 0, !action.running) { set(b, it) }
                    }
                }
                OutlinedTextField(text, { t -> text = t; octalMode(t)?.let { mode = it }; action.edited() }, singleLine = true, readOnly = action.running,
                    label = { Text("Octal") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                if (octalMode(text) != null) Text(Format.mode(first.type, mode), fontSize = 12.sp, color = Fx.accent)
                DialogStatus(actionStatus(action,
                    if (text.isNotEmpty() && octalMode(text) == null) "Enter an octal mode from 0000 to 7777." else null))
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val newMode = mode
                action.run("Permissions changed", "Could not change permissions", close) {
                    changeIn(null) { changeEach(req.items, "Permissions") { FileSystems.of(it.location).setMode(it.location, newMode) } }
                }
            }, enabled = caps?.chmod != false && octalMode(text) != null && !action.running) { Text("Apply") }
        },
        dismissButton = { LeaveButton(action, close) })
}

@Composable
private fun ChownDialog(req: DialogRequest.Chown, close: () -> Unit) {
    val action = remember(req) { actionOf(req) }
    val first = req.items.first()
    var uid by rememberInput(req) { first.uid?.toString() ?: "" }
    var gid by rememberInput(req) { first.gid?.toString() ?: "" }
    val caps by produceState<Capabilities?>(null) {
        value = fileIo { runCatching { FileSystems.of(first.location).capabilities(first.location) } }
            .getOrElse { Capabilities(note = failureText(it)) }
    }
    AlertDialog(onDismissRequest = close, title = { Text("Owner and group", fontSize = 14.sp) },
        text = {
            DialogBody {
                DialogStatus(when (caps?.chown) {
                    null -> notice("Checking what this location allows…")
                    false -> warning("Changing ownership is not available here. ${caps?.note ?: ""}")
                    true -> null
                })
                if (req.items.size > 1) Text("Starting from the owner and group of \"${visibleName(first.name)}\". All ${req.items.size} items get the ids below.",
                    fontSize = 11.sp, color = Fx.muted)
                Text("Numeric ids; leave blank to keep.", fontSize = 10.sp, color = Fx.muted)
                OutlinedTextField(uid, { uid = it.filter(Char::isDigit); action.edited() }, singleLine = true, readOnly = action.running, label = { Text("Owner uid") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                OutlinedTextField(gid, { gid = it.filter(Char::isDigit); action.edited() }, singleLine = true, readOnly = action.running, label = { Text("Group gid") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                DialogStatus(actionStatus(action, if (validId(uid) && validId(gid)) null else "An id cannot be larger than ${Int.MAX_VALUE}."))
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val (newUid, newGid) = uid.toIntOrNull() to gid.toIntOrNull()
                action.run("Ownership changed", "Could not change ownership", close) {
                    changeIn(null) { changeEach(req.items, "Ownership") { FileSystems.of(it.location).setOwner(it.location, newUid, newGid) } }
                }
            }, enabled = caps?.chown == true && (uid + gid).isNotEmpty() && validId(uid) && validId(gid) && !action.running) { Text("Apply") }
        },
        dismissButton = { LeaveButton(action, close) })
}

@Composable
private fun LinkDialog(req: DialogRequest.Link, close: () -> Unit) {
    val action = remember(req) { actionOf(req) }
    val lookup = rememberParent(req.target.location)
    val dir = lookup?.location
    if (dir == null) {
        AlertDialog(onDismissRequest = close,
            text = {
                Text(if (lookup == null) "Resolving parent folder…" else "Parent folder unavailable",
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            },
            confirmButton = { TextButton(close) { Text("Cancel") } })
        return
    }
    var name by rememberInput(req) { req.target.name + if (req.hard) ".link" else ".symlink" }
    var target by rememberInput(req) { (req.target.location as? Location.Local)?.path ?: req.target.name }
    val caps by produceState<Capabilities?>(null) {
        value = fileIo { runCatching { FileSystems.of(dir).capabilities(dir) }.getOrNull() }
    }
    val supported = caps?.let { if (req.hard) it.hardlink else it.symlink } != false
    AlertDialog(onDismissRequest = close, title = { Text(if (req.hard) "Create hard link" else "Create symbolic link", fontSize = 14.sp) },
        text = {
            DialogBody {
                DialogStatus(if (supported) null else warning("This location cannot store ${if (req.hard) "hard" else "symbolic"} links. ${caps?.note ?: ""}"))
                Text("In ${visibleName(dir.display)}", fontSize = 10.sp, color = Fx.muted)
                OutlinedTextField(name, { name = it; action.edited() }, singleLine = true, readOnly = action.running, label = { Text("Link name") })
                if (!req.hard) OutlinedTextField(target, { target = it; action.edited() }, singleLine = true, readOnly = action.running, label = { Text("Target (stored as typed)") })
                DialogStatus(actionStatus(action, nameProblem(name)))
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val (newName, linkTarget) = name to target
                action.run("Link created", "Could not create the link \"${visibleName(newName)}\"", close) {
                    changeIn(dir) {
                        val fs = FileSystems.of(dir)
                        if (req.hard) fs.createHardLink(dir, newName, req.target.location) else fs.createSymlink(dir, newName, linkTarget)
                    }
                    null
                }
            }, enabled = name.isNotEmpty() && nameProblem(name) == null && supported && !action.running) { Text("Create") }
        },
        dismissButton = { LeaveButton(action, close) })
}

@Composable
private fun GoToPathDialog(req: DialogRequest.GoToPath, close: () -> Unit) {
    val current = Workspace.state.collectAsState().value.tab(req.tabId)?.location
    var path by rememberInput(req) { (current as? Location.Local)?.path ?: "/" }
    val target = normalizeLocalPath(path)
    fun confirm() { if (target != null) { close(); Workspace.navigate(req.tabId, Location.Local(target)) } }
    AlertDialog(onDismissRequest = close, title = { Text("Go to local path", fontSize = 14.sp) },
        text = {
            OutlinedTextField(path, { path = it }, singleLine = true, label = { Text("Absolute path") },
                keyboardOptions = doneKey, keyboardActions = confirmOnDone(target != null, ::confirm))
        },
        confirmButton = { TextButton(::confirm, enabled = target != null) { Text("Go") } },
        dismissButton = { TextButton(close) { Text("Cancel") } })
}

@Composable
private fun BookmarkDialog(req: DialogRequest.Bookmark, close: () -> Unit) {
    var name by rememberInput(req) { req.location.name }
    fun confirm() { close(); Workspace.addBookmark(name, req.location) }
    AlertDialog(onDismissRequest = close, title = { Text("Bookmark", fontSize = 14.sp) },
        text = {
            DialogBody {
                Text(visibleName(req.location.display), fontSize = 10.sp, color = Fx.muted)
                OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("Name") },
                    keyboardOptions = doneKey, keyboardActions = confirmOnDone(name.isNotBlank(), ::confirm))
            }
        },
        confirmButton = { TextButton(::confirm, enabled = name.isNotBlank()) { Text("Save") } },
        dismissButton = { TextButton(close) { Text("Cancel") } })
}

/** Questions put off with "Decide later". Hiding one never answers it: its job keeps waiting. */
private var deferred by mutableStateOf(emptySet<ConflictQuestion>())

/** The question whose "Do this for all" is ticked. It never carries over to another question. */
private var answerAll by mutableStateOf<ConflictQuestion?>(null)

/** The first waiting question that was not put off. */
internal fun conflictToShow(jobs: List<JobSnapshot>): ConflictQuestion? =
    jobs.firstNotNullOfOrNull { job -> job.question?.takeIf { it !in deferred } }

/** Hides [question]. Those that no longer wait are dropped here, so the set never outgrows [jobs]. */
internal fun decideLater(question: ConflictQuestion, jobs: List<JobSnapshot>) {
    deferred = deferred.intersect(jobs.mapNotNull { it.question }.toSet()) + question
}

/** Shows again the question of [jobId], or every question that was put off, one after the other. */
internal fun answerConflict(jobId: String? = null, jobs: List<JobSnapshot> = JobManager.jobs.value) {
    deferred = if (jobId == null) emptySet() else deferred - setOfNotNull(jobs.firstOrNull { it.id == jobId }?.question)
}

/** Replacing a directory with a directory merges them. A link to a directory never merges. */
internal fun mergesFolders(q: ConflictQuestion) =
    q.existing.type == EntryType.DIRECTORY && q.incoming?.type == EntryType.DIRECTORY

/** Shows a pending job conflict question, if any. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ConflictHost() {
    val jobs by JobManager.jobs.collectAsState()
    val q = conflictToShow(jobs) ?: return
    val all = answerAll === q
    val merge = mergesFolders(q)
    val answers = remember { ConflictAnswers() }
    val s = Workspace.state.collectAsState().value.defaults
    fun describe(e: Entry?) = if (e == null) "unknown" else
        "${if (e.isDirectory) "folder" else Format.size(e.size, s.sizeFormat)} · modified ${Strftime.format(e.modified, s.timeFormat, s.utc)}"
    fun answer(choice: ConflictChoice) { answers.answer(q, ConflictDecision(choice, all && choice != ConflictChoice.CANCEL)) }
    val later = {
        // Also for Back: the second half of a double tap must not put off a question nobody saw.
        if (answers.readable(q)) {
            decideLater(q, jobs)
            AppState.show("The job is waiting. Tap Jobs to answer.")
        }
    }
    val windowHeight = LocalWindowInfo.current.containerSize.height
    val title = rememberTitle("\"${visibleName(q.incomingName)}\" already exists",
        inBody = with(LocalDensity.current) { tooLowForTitle(windowHeight.toDp(), fontScale) })
    AlertDialog(onDismissRequest = later, properties = DialogProperties(dismissOnClickOutside = false),
        title = if (title.inBody) null else { { TitleText(title) } },
        text = {
            ReadInFront(answers, q)
            // A new body for each question, or the next one would keep the scroll position.
            key(q) {
                DialogBody(title) {
                    Text("Existing: ${describe(q.existing)}", fontSize = 11.sp)
                    Text("Incoming: ${describe(q.incoming)}", fontSize = 11.sp)
                    Text(visibleName(q.existing.location.display), fontSize = 10.sp, color = Fx.muted)
                    CheckRow("Do this for all conflicts in this job", all) { if (answers.readable(q)) answerAll = if (it) q else null }
                    DialogStatus(if (merge && all) problem("Merge also replaces every file in this job that already exists.") else null)
                }
            }
        },
        confirmButton = {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.End)) {
                TextButton({ answer(ConflictChoice.SKIP) }) { Text("Skip") }
                TextButton({ answer(ConflictChoice.KEEP_BOTH) }) { Text("Keep both") }
                TextButton({ answer(ConflictChoice.REPLACE) }) {
                    Text(if (merge) "Merge" else "Replace", color = if (merge && !all) Fx.accent else Fx.danger)
                }
            }
        },
        dismissButton = {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.End)) {
                TextButton({ answer(ConflictChoice.CANCEL) }) { Text("Cancel job") }
                TextButton(later) { Text("Decide later") }
            }
        })
}

/** The text node is always there, because a live region added together with its text may not be read out. */
@Composable
fun ToastHost() {
    val msg = AppState.toast
    val accessibility = LocalAccessibilityManager.current
    LaunchedEffect(msg) {
        if (msg == null) return@LaunchedEffect
        // Longer when the user asked Android for more time to read messages.
        delay(accessibility?.calculateRecommendedTimeoutMillis(3500L, containsText = true) ?: 3500L)
        if (AppState.toast == msg) AppState.toast = null
    }
    val shape = if (msg == null) Modifier.size(1.dp) else Modifier.padding(12.dp).background(Fx.panel2, RoundedCornerShape(8.dp))
        .clickable(onClickLabel = "Dismiss") { AppState.toast = null }.padding(horizontal = 12.dp, vertical = 8.dp)
    Text(visibleText(msg.orEmpty()), color = Fx.fg, fontSize = 12.sp, fontWeight = FontWeight.Medium,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.then(shape))
}
