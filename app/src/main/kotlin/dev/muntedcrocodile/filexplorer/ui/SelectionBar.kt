// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import android.os.Environment
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.ops.Noted
import dev.muntedcrocodile.filexplorer.ops.NotedItems
import dev.muntedcrocodile.filexplorer.ops.Operations
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.workspace.DirState
import dev.muntedcrocodile.filexplorer.workspace.Tab
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** What one pane has on screen, for the bar below the panes. */
internal class PaneContent {
    private var location by mutableStateOf<Location?>(null)
    private var entries by mutableStateOf(emptyList<Entry>(), referentialEqualityPolicy())
    /** The folder that holds the archive on screen. */
    var containerParent by mutableStateOf<Location?>(null)
        private set

    fun show(location: Location, entries: List<Entry>, containerParent: Location?) {
        this.location = location
        this.entries = entries
        this.containerParent = containerParent
    }

    /** Nothing while the pane still shows another folder. */
    fun at(folder: Location): List<Entry> = if (location == folder) entries else emptyList()
}

/** Whether Android hides or refuses files in [location] because all-files access is off. */
internal fun accessOff(location: Location) = location is Location.Local && !Environment.isExternalStorageManager() &&
    (location.path.startsWith("/storage/") || location.path.startsWith("/sdcard"))

/** Null when only trying would tell, as on a server. Never writes. */
private fun writable(folder: Location): Boolean? = when (folder) {
    is Location.Local -> File(folder.path).canWrite()
    is Location.Document -> FileSystems.of(folder).capabilities(folder).write
    else -> null
}

/** Why nothing in [folder] can be changed, or null. [dir] is its listing. */
@Composable
internal fun rememberReadOnly(folder: Location, dir: DirState?): String? = key(folder) {
    val listing = dir?.takeIf { it.location == folder }
    val accessOff = accessOff(folder)
    val writable by produceState<Boolean?>(null, listing?.contentId, accessOff) {
        value = try {
            fileIo { writable(folder) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
    readOnlyReason(folder, unavailable(folder), listing?.error?.error, accessOff, writable)
}

/** Why Paste can't be used in [folder] now, or null. */
@Composable
internal fun rememberPasteReason(noted: Noted?, folder: Location, readOnly: String?): String? {
    val connections by Remote.store.connections.collectAsState()
    return remember(noted, folder, readOnly, connections) { pasteReason(noted, folder, readOnly, Remote.store::matches) }
}

/** One bar for the folder of the active pane, with what waits to be pasted above it. */
@Composable
internal fun FolderBar(tab: Tab, content: PaneContent, modifier: Modifier = Modifier) {
    val dirs by Workspace.dirs.collectAsState()
    val noted by NotedItems.noted.collectAsState()
    val folder = tab.location
    val listed = content.at(folder)
    val selected = shownSelection(listed, AppState.selected(tab.id)).size
    val readOnly = rememberReadOnly(folder, dirs[tab.id])
    val problem = rememberPasteReason(noted, folder, readOnly)
    val busy = noted != null && pasteStarter.busy == noted?.id
    // Said only when it takes a while, or the line would change its height at each paste.
    val slow by produceState(false, busy) {
        value = false
        if (busy) { delay(700); value = true }
    }
    Column(modifier.fillMaxWidth().background(Fx.panel2)) {
        WaitingLine(noted.takeIf(::showsLine), problem ?: "Checking the items…".takeIf { slow })
        SelectionBar(tab, content, noted, selected,
            barState(BarFacts(selected, listed.size, readOnly, problem ?: "These items are being pasted.".takeIf { busy })))
    }
}

/** The height of one row: 24 dp at the normal text size. */
@Composable
private fun rowHeight(): Dp = with(LocalDensity.current) { 24.sp.toDp() }.coerceAtLeast(24.dp)

@Composable
private fun iconSize(): Dp = with(LocalDensity.current) { 17.sp.toDp() }.coerceAtLeast(17.dp)

private fun showWaiting() { AppState.dialog = DialogRequest.Waiting }

/** The text node is always there, because a live region added together with its text may not be read out. */
@Composable
private fun WaitingLine(noted: Noted?, problem: String?) {
    val density = LocalDensity.current
    val low = tooLowForTitle(with(density) { LocalWindowInfo.current.containerSize.height.toDp() }, density.fontScale)
    val height = rowHeight()
    Row(if (noted == null) Modifier else Modifier.fillMaxWidth().background(Fx.selection), verticalAlignment = Alignment.CenterVertically) {
        val open = if (noted == null) Modifier
            else Modifier.weight(1f).clickable(onClickLabel = "Show the waiting items", role = Role.Button, onClick = ::showWaiting)
                .heightIn(min = height).padding(horizontal = 8.dp, vertical = 2.dp)
        Row(open, verticalAlignment = Alignment.CenterVertically) {
            if (noted != null) Icon(if (noted.cut) Icons.Default.ContentCut else Icons.Default.ContentCopy, null, tint = Fx.focus,
                modifier = Modifier.padding(end = 8.dp).size(iconSize()))
            Column {
                // In a low window the files need the second line, so the reason takes the place of the names.
                val short = low && problem != null
                Text(noted?.let { if (short) problem else waitingText(it) }.orEmpty(), color = if (short) Fx.warn else Fx.fg,
                    fontSize = 11.sp, lineHeight = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.then(if (noted == null) Modifier.size(1.dp) else Modifier))
                if (noted != null && problem != null && !low) Text(problem, color = Fx.warn, fontSize = 10.sp, lineHeight = 13.sp)
            }
        }
        if (noted != null) Box(Modifier.size(width = 44.dp, height = height + 4.dp).clickable(role = Role.Button) { NotedItems.drop(noted.id) }
            .semantics { contentDescription = cancelWaitingLabel(noted.cut) }, contentAlignment = Alignment.Center) {
            Icon(Icons.Default.Close, null, tint = Fx.muted, modifier = Modifier.size(iconSize()))
        }
    }
}

private fun BarAction.icon(): ImageVector = when (this) {
    BarAction.COPY -> Icons.Default.ContentCopy
    BarAction.CUT -> Icons.Default.ContentCut
    BarAction.PASTE -> Icons.Default.ContentPaste
    BarAction.DELETE -> Icons.Default.Delete
    BarAction.INFO -> Icons.Default.Info
    BarAction.SELECTION, BarAction.MORE -> Icons.Default.MoreHoriz
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SelectionBar(tab: Tab, content: PaneContent, noted: Noted?, selected: Int, state: Map<BarAction, String?>) {
    var more by remember { mutableStateOf(false) }
    val folder = tab.location
    // Read when an action runs, not when its button was drawn: the listing may have changed since.
    // Nothing happens when a refresh has just removed everything that was selected.
    fun act(use: (List<Entry>) -> Unit) {
        effectiveSelection(content.at(folder), AppState.selected(tab.id)).takeIf { it.isNotEmpty() }?.let(use)
    }
    fun press(action: BarAction) {
        when (action) {
            BarAction.SELECTION -> act { AppState.dialog = DialogRequest.Selection(it, folder, tab.id) }
            BarAction.COPY -> act { noteItems(false, it, folder, tab.id) }
            BarAction.CUT -> act { noteItems(true, it, folder, tab.id) }
            BarAction.PASTE -> NotedItems.noted.value?.let { pasteStarter.tap(it, folder) }
            BarAction.DELETE -> act { AppState.dialog = DialogRequest.Delete(it, tab.id) }
            BarAction.MORE -> more = true
            BarAction.INFO -> act { items -> items.singleOrNull()?.let { AppState.dialog = DialogRequest.Details(it, tab.id) } }
        }
    }
    val number = pasteNumber(noted)
    // A second row appears only if the first is too narrow, so nothing is cut off.
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        for (action in BarAction.entries) {
            val enabled = state[action] == null
            val color = when {
                !enabled -> Fx.outline
                action == BarAction.DELETE -> Fx.dangerText
                action == BarAction.SELECTION -> Fx.fg
                else -> Fx.accentText
            }
            // Its width has to be its text's, the others share what is left.
            // Each share is in proportion to what the button needs, so none gets less than that.
            val needs = iconSize() + 4.dp + if (action == BarAction.PASTE && number > 0) numberWidth(number) else 0.dp
            val width = if (action == BarAction.SELECTION) Modifier else Modifier.weight(needs.value).widthIn(min = needs)
            val waiting = noted.takeIf { action == BarAction.PASTE }
            Box(width.heightIn(min = rowHeight())
                // The list and Cancel have to be reachable where Paste can't be used. The tap then does nothing.
                .combinedClickable(interactionSource = null, indication = LocalIndication.current.takeIf { enabled },
                    enabled = enabled || waiting != null, role = Role.Button,
                    onLongClickLabel = waiting?.let { "Show the waiting items" }, onLongClick = waiting?.let { ::showWaiting }) { if (enabled) press(action) }
                .semantics {
                    contentDescription = barDescription(action, selected, number, unavailable = !enabled && waiting != null)
                    if (waiting != null) customActions = listOf(
                        CustomAccessibilityAction("Show the waiting items") { showWaiting(); true },
                        CustomAccessibilityAction(cancelWaitingLabel(waiting.cut)) { NotedItems.drop(waiting.id); true },
                    )
                }, contentAlignment = Alignment.Center) {
                if (action == BarAction.SELECTION) {
                    Text("Selection $selected", color = color, fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold,
                        softWrap = false, maxLines = 1, modifier = Modifier
                            .border(1.dp, if (enabled) color.copy(alpha = 0.5f) else Fx.border, RoundedCornerShape(5.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp))
                } else Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(action.icon(), null, tint = color, modifier = Modifier.size(iconSize()))
                    if (action == BarAction.PASTE && number > 0) Number(number, enabled)
                }
                if (action == BarAction.MORE) MoreMenu(more, { more = false }, tab, content, ::act)
            }
        }
    }
}

private val numberStyle = TextStyle(fontFamily = Fx.mono, fontSize = 9.sp, lineHeight = 11.sp, fontWeight = FontWeight.Bold)

/** What [Number] takes, with a little to spare for rounding. */
@Composable
private fun numberWidth(number: Int): Dp {
    val text = rememberTextMeasurer().measure("$number", numberStyle, softWrap = false, maxLines = 1).size.width
    return with(LocalDensity.current) { text.toDp() } + 12.dp
}

@Composable
private fun Number(number: Int, enabled: Boolean) {
    Text("$number", color = if (enabled) Fx.bg else Fx.muted, style = numberStyle,
        softWrap = false, maxLines = 1, modifier = Modifier.padding(start = 2.dp)
            .background(if (enabled) Fx.focus else Color.Transparent, RoundedCornerShape(50)).padding(horizontal = 4.dp, vertical = 1.dp))
}

@Composable
private fun MoreMenu(open: Boolean, close: () -> Unit, tab: Tab, content: PaneContent, act: ((List<Entry>) -> Unit) -> Unit) {
    val context = LocalContext.current
    val folder = tab.location
    fun run(action: DetailAction) = act { now ->
        val single = now.singleOrNull()
        when (action) {
            DetailAction.RENAME -> single?.let { AppState.dialog = DialogRequest.Rename(it, tab.id) }
            DetailAction.SHA256 -> startFileJob("Checksum job") { Operations.checksum(now.map { it.location }, "SHA-256", tab.id) }
            DetailAction.SHA512 -> startFileJob("Checksum job") { Operations.checksum(now.map { it.location }, "SHA-512", tab.id) }
            DetailAction.CHMOD -> AppState.dialog = DialogRequest.Chmod(now, tab.id)
            DetailAction.CHOWN -> AppState.dialog = DialogRequest.Chown(now, tab.id)
            DetailAction.SYMLINK -> single?.let { AppState.dialog = DialogRequest.Link(it, false, tab.id) }
            DetailAction.HARD_LINK -> single?.let { AppState.dialog = DialogRequest.Link(it, true, tab.id) }
            DetailAction.SHARE -> Integration.share(context, now, tab.id)
            else -> Unit // Not in [moreActions].
        }
    }
    DropdownMenu(open, onDismissRequest = close) {
        val item = @Composable { label: String, action: () -> Unit -> DropdownMenuItem(text = { Text(label) }, onClick = { close(); action() }) }
        val items = remember { effectiveSelection(content.at(folder), AppState.selected(tab.id)) }
        if (folder is Location.Archive && items.isNotEmpty()) item(DetailAction.EXTRACT.label) {
            act { now ->
                AppState.dialog = DialogRequest.Extract(Location.Archive(folder.container, ""), content.containerParent ?: Workspace.home,
                    now.map { (it.location as Location.Archive).path }, tab.id)
            }
        }
        moreActions(folder, items).forEach { action ->
            if (action == DetailAction.SHARE && folder !is Location.Archive)
                item("Create archive…") { act { AppState.dialog = DialogRequest.Compress(it, folder, tab.id) } }
            item(action.label) { run(action) }
        }
        item("Select all") { AppState.select(tab.id, content.at(folder).mapTo(mutableSetOf()) { it.location }) }
    }
}
