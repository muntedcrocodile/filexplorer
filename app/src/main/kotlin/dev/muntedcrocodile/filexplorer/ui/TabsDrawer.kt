// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import android.content.Context
import android.os.Environment
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.terminal.SshSessions
import dev.muntedcrocodile.filexplorer.workspace.Bookmark
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import dev.muntedcrocodile.filexplorer.workspace.remoteOrigin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

private fun places(context: Context): List<Pair<String, Location>> = listOf(
    "Shared storage" to Location.Local(Environment.getExternalStorageDirectory().absolutePath),
    "Downloads" to Location.Local(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath),
    "Filesystem root" to Location.Local("/"),
    "App home (shell home)" to Location.Local(File(context.filesDir, "home").absolutePath),
    "Removable / other volumes" to Location.Local("/storage"),
)

/** The tabs list. [opening] is true from the moment the drawer starts to open; [onDone] closes it. */
@Composable
internal fun TabsDrawer(opening: () -> Boolean, onDone: () -> Unit) {
    val ws by Workspace.state.collectAsState()
    val context = LocalContext.current
    val places = remember(context) { places(context) }
    val list = remember(places, ws.bookmarks, ws.tabs) { tabsList(places, ws.bookmarks, ws.tabs) }
    val rows = remember(list, AppState.closedSections, AppState.closedFolders, ws.active) {
        tabsRows(list, AppState.closedSections, AppState.closedFolders, ws.active)
    }
    val state = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var rebinding by remember { mutableStateOf<Pair<Bookmark, Connection>?>(null) }

    /** The place whose list a tap on a bookmark last showed, since the drawer opened. */
    var lastShown by remember { mutableStateOf<Location?>(null) }

    // The drawer's content stays composed while it is closed, and the active tab can change meanwhile.
    val shown by rememberUpdatedState(rows to ws.active)
    LaunchedEffect(state) {
        snapshotFlow(opening).collect {
            if (it) {
                lastShown = null
                state.bringIntoView(shown.first, activeRow(shown.first, shown.second))
            }
        }
    }

    fun explore() { AppState.page = Page.EXPLORE; onDone() }
    fun newTab(location: Location, tapped: Boolean = false) {
        AppState.closedFolders -= location
        Workspace.openTab(location, tapped = tapped)
        explore()
    }
    fun rowsNow(list: TabsList) = tabsRows(list, AppState.closedSections, AppState.closedFolders, Workspace.state.value.active)
    fun listRow(rows: List<TabsRow>, folder: ListedFolder) =
        rows.indexOfFirst { it is TabsRow.Folder && it.folder.location == folder.location && it.folder.listsItsTabs }
    fun showList(folder: ListedFolder, list: TabsList) {
        lastShown = folder.location
        AppState.closedSections -= checkNotNull(folder.listedUnder)
        AppState.closedFolders -= folder.location
        val next = rowsNow(list)
        scope.launch {
            // A tab that opens or closes meanwhile changes the count, so the wait has a limit.
            withTimeoutOrNull(LAYOUT_WAIT_MS) { snapshotFlow { state.layoutInfo.totalItemsCount == next.size }.first { it } }
            state.bringIntoView(next, listRow(next, folder))
        }
    }
    fun tap(drawn: ListedFolder) {
        // Tabs may have opened, moved or closed since this was drawn.
        val latest = Workspace.state.value.let { tabsList(places, it.bookmarks, it.tabs) }
        val folder = latest.now(drawn) ?: return
        val now = rowsNow(latest)
        val row = now.getOrNull(listRow(now, folder)) as? TabsRow.Folder
        when (val tap = tapOn(folder, listShown(row, row != null && state.shows(row.key), lastShown))) {
            FolderTap.OpenTab -> newTab(folder.location, tapped = folder.bookmark != null)
            is FolderTap.GoTo -> { Workspace.activate(tap.tabId, tapped = folder.bookmark != null); explore() }
            FolderTap.ToggleList -> { lastShown = null; AppState.closedFolders = AppState.closedFolders.toggled(folder.location) }
            FolderTap.ShowList -> showList(folder, latest)
        }
    }
    fun run(action: FolderAction, folder: ListedFolder, profile: Connection?) {
        when (action) {
            FolderAction.BESIDE -> { Workspace.showBeside(folder.location); explore() }
            FolderAction.INFO -> {
                // An archive is read with the copy and password of a tab that has it open.
                val tabId = folder.tabs.firstOrNull()?.tab?.id ?: ws.activeTab?.id ?: return
                AppState.dialog = DialogRequest.FolderInfo(folder.name, folder.location, tabId)
            }
            FolderAction.CONNECTION -> { AppState.push(Overlay.Connections(folder.location.remoteOrigin()?.connectionId)); onDone() }
            FolderAction.REBIND -> if (folder.bookmark != null && profile != null) rebinding = folder.bookmark to profile
            FolderAction.REMOVE -> folder.bookmark?.let(Workspace::removeBookmark)
        }
    }

    LazyColumn(Modifier.fillMaxSize(), state = state) {
        items(rows, key = { it.key }, contentType = { it::class }) { row ->
            when (row) {
                is TabsRow.Heading -> SectionHeading(row) { AppState.closedSections = AppState.closedSections.toggled(row.section) }
                TabsRow.NoBookmarks -> Text("No bookmarks. Use ☆ in the path bar.", color = Fx.muted, fontSize = 10.sp,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
                is TabsRow.Folder -> FolderRow(row, { tap(row.folder) }, { newTab(row.folder.location) }) { action, profile -> run(action, row.folder, profile) }
                is TabsRow.OpenTab -> TabRow(row, ws.active, ws.split, opening, onDone)
                TabsRow.TabsHeading -> {
                    HorizontalDivider(color = Fx.border)
                    HeadingText("Tabs", Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(10.dp).semantics { heading() })
                }
                TabsRow.NewTab -> {
                    val location = ws.activeTab?.location ?: Workspace.home
                    Column(Modifier.fillMaxWidth().clickable(role = Role.Button) { newTab(location) }.padding(horizontal = 10.dp, vertical = 6.dp)) {
                        Text("+ New tab", color = Fx.muted, fontSize = 12.sp)
                        Text(visibleName(location.display), color = Fx.muted, fontSize = 9.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }

    rebinding?.let { (bookmark, profile) ->
        RebindDialog(bookmark.location, profile, onConfirm = { Workspace.rebindBookmark(bookmark, it) }) { rebinding = null }
    }
}

private const val LAYOUT_WAIT_MS = 500L

private fun <T> Set<T>.toggled(item: T): Set<T> = if (item in this) this - item else this + item

/** Scrolls only if the row is not completely on screen, and then leaves some rows above it. */
private suspend fun LazyListState.bringIntoView(rows: List<TabsRow>, index: Int) {
    val key = rows.getOrNull(index)?.key ?: return
    if (!shows(key)) scrollToItem(index, -layoutInfo.viewportSize.height / 3)
}

/** Whether the row is completely on screen. */
private fun LazyListState.shows(key: String): Boolean {
    val info = layoutInfo
    val item = info.visibleItemsInfo.firstOrNull { it.key == key } ?: return false
    return item.offset >= info.viewportStartOffset && item.offset + item.size <= info.viewportEndOffset
}

@Composable
private fun HeadingText(title: String, modifier: Modifier) =
    Text(title, color = Fx.fg, fontSize = 14.sp, fontWeight = FontWeight.Bold, modifier = modifier)

@Composable
private fun SectionHeading(row: TabsRow.Heading, toggle: () -> Unit) {
    if (row.section != FolderSection.PLACES) HorizontalDivider(color = Fx.border)
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp)
        .clickable(role = Role.Button, onClickLabel = if (row.open) "Close" else "Open", onClick = toggle)
        .semantics { heading(); contentDescription = headingDescription(row); stateDescription = if (row.open) "Open" else "Closed" }
        .padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        HeadingText(row.section.title, Modifier.weight(1f))
        if (row.hidden > 0) TabCount(row.hidden, row.hidesActive)
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Fx.muted,
            modifier = Modifier.padding(start = 8.dp).size(20.dp).rotate(if (row.open) 90f else 0f))
    }
}

@Composable
private fun TabCount(tabs: Int, hasActive: Boolean) =
    Text(hiddenTabs(tabs, hasActive), color = if (hasActive) Fx.accentText else Fx.muted, fontSize = 10.sp)

@Composable
private fun RowButton(icon: ImageVector, description: String, tint: Color, iconSize: Dp, onClick: () -> Unit) {
    Box(Modifier.size(40.dp).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = description },
        contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(iconSize))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FolderRow(row: TabsRow.Folder, onTap: () -> Unit, onAdd: () -> Unit, onAction: (FolderAction, Connection?) -> Unit) {
    val folder = row.folder
    val missing = unavailable(folder.location)
    val origin = folder.location.remoteOrigin()
    val profiles by Remote.store.connections.collectAsState()
    val profile = origin?.let { o -> profiles.firstOrNull { it.id == o.connectionId } }
    val actions = folderActions(folder.bookmark != null, server = origin != null, outdated = missing && profile != null)
    var menu by remember { mutableStateOf(false) }
    val tapLabel = when (tapOn(folder, listShown = false)) {
        FolderTap.OpenTab -> "Open in a new tab"
        is FolderTap.GoTo -> "Go to its tab"
        FolderTap.ToggleList -> if (row.open) "Close the list of its tabs" else "Open the list of its tabs"
        FolderTap.ShowList -> "Show or close the list of its tabs"
    }
    Row(Modifier.fillMaxWidth().padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            Row(Modifier.fillMaxWidth()
                .combinedClickable(role = Role.Button, onClickLabel = tapLabel, onClick = onTap,
                    onLongClickLabel = "Open its menu", onLongClick = { menu = true })
                .semantics {
                    contentDescription = folderDescription(folder, folder.location.display, missing, row.hasActive)
                    if (folder.closable) stateDescription = if (row.open) "List open" else "List closed"
                    customActions = actions.map { CustomAccessibilityAction(it.label) { onAction(it, profile); true } }
                }
                .padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(visibleName(folder.name), color = if (folder.tabs.isEmpty()) Fx.muted else Fx.accentText, fontSize = 12.sp)
                    Text(visibleName(folder.location.display), color = Fx.muted, fontSize = 9.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (missing) Text("Unavailable", color = Fx.warn, fontSize = 10.sp)
                    listedElsewhere(folder)?.let { Text(it, color = Fx.muted, fontSize = 9.sp) }
                }
                if (!row.open) TabCount(folder.tabs.size, row.hasActive)
            }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                actions.forEach { DropdownMenuItem(text = { Text(it.label) }, onClick = { menu = false; onAction(it, profile) }) }
            }
        }
        RowButton(Icons.Default.Add, "New tab in ${visibleName(folder.name)}", Fx.fg, 19.dp, onAdd)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TabRow(row: TabsRow.OpenTab, active: String?, split: String?, opening: () -> Boolean, onDone: () -> Unit) {
    val (t, number) = row.listed
    val isActive = t.id == active
    val isSplit = t.id == split
    // Shells can start while the drawer is closed. Reading these states looks again when it opens or a shell ends.
    opening()
    SshSessions.get(t.id)?.let { ssh -> ssh.connected.collectAsState().value; ssh.exitCode.collectAsState().value }
    val shells = shellLines(FeatureScreens.terminalState(t.id), liveShells(t.id))
    val missing = unavailable(t.location)
    // Tabs of a place or bookmark hang from a line below it.
    val indent = if (row.inFolder) Modifier.padding(start = 15.dp).drawBehind {
        drawLine(Fx.outline, Offset(0f, 0f), Offset(0f, size.height), 1.dp.toPx())
    } else Modifier
    Row(Modifier.fillMaxWidth().then(indent).background(if (isActive) Fx.selection else Color.Transparent)
        .combinedClickable(role = Role.Tab, onLongClickLabel = if (isActive) null else "Show beside the active tab",
            onClick = { Workspace.activate(t.id); AppState.page = Page.EXPLORE; onDone() },
            onLongClick = { if (!isActive) { Workspace.setSplit(t.id); AppState.page = Page.EXPLORE; onDone() } })
        .semantics {
            selected = isActive
            contentDescription = tabDescription(number, t.location.name, t.location.display, missing, shells)
            tabState(isActive, isSplit)?.let { stateDescription = it }
        }
        .padding(start = 10.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
            Text((if (row.inFolder) "Tab $number" else "$number. ${visibleName(t.location.name)}") + if (isActive) "  ●" else if (isSplit) "  ◐" else "",
                color = if (isActive || isSplit) Fx.accentText else Fx.muted, fontSize = 12.sp, fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal)
            if (!row.inFolder) Text(visibleName(t.location.display), color = Fx.muted, fontSize = 9.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (missing) Text("Unavailable", color = Fx.warn, fontSize = 10.sp)
            shells.forEach { Text(visibleName(it), color = Fx.muted, fontSize = 9.sp) }
        }
        RowButton(Icons.Default.Close, "Close tab $number, ${visibleName(t.location.name)}", Fx.muted, 16.dp) { CloseTab.request(t.id) }
    }
}
