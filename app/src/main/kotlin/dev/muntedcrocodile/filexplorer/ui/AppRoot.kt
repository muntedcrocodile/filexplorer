// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.muntedcrocodile.filexplorer.jobs.JobManager
import dev.muntedcrocodile.filexplorer.workspace.SaveStatus
import dev.muntedcrocodile.filexplorer.workspace.Tab
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import kotlinx.coroutines.launch

@Composable
fun AppRoot(onExit: () -> Unit) {
    val ws by Workspace.state.collectAsState()
    val drawer = rememberDrawerState(DrawerValue.Closed)
    var bottomBarHeight by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val overlay = AppState.overlays.lastOrNull()
    val active = ws.activeTab

    val pickTree = documentPicker()
    val saveStatus by Workspace.saveStatus.collectAsState()
    val workspaceNotice by Workspace.notice.collectAsState()
    if (active == null) {
        Text("Loading workspace…", color = Fx.muted, modifier = Modifier.safeDrawingPadding().padding(12.dp))
        return
    }
    val selected = listOfNotNull(active.id, ws.split).firstOrNull { AppState.selected(it).isNotEmpty() }
    BackHandler {
        when (backAction(drawer.isOpen, AppState.dialog != null, overlay != null, AppState.page,
            selected != null, active.back.isNotEmpty())) {
            BackAction.DRAWER -> scope.launch { drawer.close() }
            BackAction.DIALOG -> AppState.dialog = null
            BackAction.OVERLAY -> AppState.pop()
            BackAction.EXPLORE -> AppState.page = Page.EXPLORE
            BackAction.SELECTION -> selected?.let(AppState::clearSelection)
            BackAction.HISTORY -> Workspace.back(active.id)
            BackAction.EXIT -> onExit()
        }
    }

    Box(Modifier.fillMaxSize().background(Fx.bg).safeDrawingPadding()) {
        Column(Modifier.fillMaxSize()) {
            // Warnings push the content down. Banner is translucent, so it gets a solid base.
            Column(Modifier.fillMaxWidth().background(Fx.bg)) {
                workspaceNotice?.let { Banner(it, "Dismiss", Workspace::dismissNotice) }
                if (saveStatus == SaveStatus.FAILED) {
                    Banner("Workspace changes could not be saved", "Retry", Workspace::retrySave)
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (overlay == null) ModalNavigationDrawer(drawerState = drawer, drawerContent = {
                    ModalDrawerSheet(drawerContainerColor = Fx.panel, modifier = Modifier.width(300.dp)) {
                        TabsDrawer(onDone = { scope.launch { drawer.close() } })
                    }
                }) {
                    Column(Modifier.fillMaxSize()) {
                        val page = AppState.page
                        // Explorer panes name themselves after their folder.
                        val named = if (page == Page.EXPLORE) Modifier else Modifier.semantics { paneTitle = page.label }
                        Box(Modifier.weight(1f).fillMaxWidth().then(named)) {
                            when (page) {
                                Page.EXPLORE -> Workspace()
                                Page.TERMINAL -> TerminalPage(active.id)
                                Page.JOBS -> JobsScreen()
                                Page.VIEW -> ViewScreen()
                            }
                        }
                        Box(Modifier.onSizeChanged { bottomBarHeight = it.height }) {
                            BottomBar(onTabs = { scope.launch { drawer.open() } })
                        }
                    }
                }
                if (overlay != null) {
                    Box(Modifier.fillMaxSize().background(Fx.bg).semantics { paneTitle = overlayPaneTitle(overlay) }) {
                        when (overlay) {
                            is Overlay.Editor -> FeatureScreens.Editor(overlay.location, overlay.tabId) { AppState.pop() }
                            is Overlay.Search -> SearchScreen(overlay) { AppState.pop() }
                            is Overlay.Locations -> LocationsScreen(overlay.tabId, pickTree) { AppState.pop() }
                            is Overlay.Connections -> FeatureScreens.Connections { AppState.pop() }
                            is Overlay.Drafts -> FeatureScreens.Drafts { AppState.pop() }
                            is Overlay.About -> AboutScreen { AppState.pop() }
                        }
                    }
                }
            }
        }
        DialogHost()
        CloseTabHost()
        ConflictHost()
        FeatureScreens.GlobalHosts()
        val lift = with(LocalDensity.current) {
            messageLift(if (overlay == null) bottomBarHeight.toDp() else 0.dp,
                selecting = overlay == null && AppState.page == Page.EXPLORE && selected != null, line = 24.sp.toDp(), fontScale = fontScale)
        }
        Box(Modifier.fillMaxSize().imePadding(), contentAlignment = Alignment.BottomCenter) { Box(Modifier.padding(bottom = lift)) { ToastHost() } }
    }
}

/** One or two visible directories (the two-directory workspace). */
@Composable
private fun Workspace() {
    val ws by Workspace.state.collectAsState()
    val active = ws.activeTab ?: return
    val second = ws.tab(ws.split)
    if (second == null) {
        ExplorerPane(active.id, Modifier.fillMaxSize().semantics { paneTitle = folderPaneTitle(active.location) })
        return
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth > 600.dp
        val panes = listOf(active, second)
        if (wide) Row(Modifier.fillMaxSize()) {
            panes.forEachIndexed { i, t -> PaneFrame(t, i == 0, Modifier.weight(1f).fillMaxHeight()) }
        } else Column(Modifier.fillMaxSize()) {
            panes.forEachIndexed { i, t -> PaneFrame(t, i == 0, Modifier.weight(1f).fillMaxWidth()) }
        }
    }
}

@Composable
private fun PaneFrame(tab: Tab, isActive: Boolean, modifier: Modifier) {
    val activate = if (isActive) Modifier.semantics(mergeDescendants = true) {}
        else Modifier.clickable(onClickLabel = "Make this pane active", role = Role.Tab) { Workspace.activate(tab.id) }
    Column(modifier.border(if (isActive) 1.dp else 0.5.dp, if (isActive) Fx.accent else Fx.border)) {
        Row(Modifier.fillMaxWidth().background(Fx.panel2).then(activate).semantics {
            role = Role.Tab
            selected = isActive
            contentDescription = if (isActive) "Active pane" else "Other pane"
        }.padding(horizontal = 8.dp, vertical = 1.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(if (isActive) "● Active pane" else "○ Tap to make active", color = if (isActive) Fx.accent else Fx.muted, fontSize = 9.sp, modifier = Modifier.weight(1f))
            if (!isActive) Text("Close split", color = Fx.muted, fontSize = 9.sp, modifier = Modifier.clickable(role = Role.Button) { Workspace.setSplit(null) }.padding(horizontal = 4.dp))
        }
        ExplorerPane(tab.id, Modifier.weight(1f).semantics { paneTitle = folderPaneTitle(tab.location) })
    }
}

@Composable
private fun BottomBar(onTabs: () -> Unit) {
    val ws by Workspace.state.collectAsState()
    val jobs by JobManager.jobs.collectAsState()
    val activeJobs = jobs.count { !it.status.finished }
    val waiting = jobs.any { it.question != null }
    val tab = ws.activeTab
    val (shellDir, reason) = tab?.let { Integration.shellDirectory(it.location) } ?: (null to "No tab open")
    val terminalAvailable = shellDir != null || (tab != null && !unavailable(tab.location) && FeatureScreens.terminalAvailable(tab.location))
    Row(Modifier.fillMaxWidth().background(Fx.panel).selectableGroup().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        NavItem("☰", "Tabs (${ws.tabs.size})", null, true, Modifier.weight(1f), onClick = onTabs)
        NavItem("▤", "Explore", AppState.page == Page.EXPLORE, true, Modifier.weight(1f)) { AppState.page = Page.EXPLORE }
        NavItem(">_", "Terminal", AppState.page == Page.TERMINAL, terminalAvailable, Modifier.weight(1f),
            disabledReason = reason) { AppState.page = Page.TERMINAL }
        NavItem(if (waiting) "!" else "⇅", if (activeJobs > 0) "Jobs $activeJobs" else "Jobs", AppState.page == Page.JOBS, true, Modifier.weight(1f),
            highlight = waiting) { AppState.page = Page.JOBS }
        NavItem("◫", "View", AppState.page == Page.VIEW, true, Modifier.weight(1f)) { AppState.page = Page.VIEW }
    }
}

/** [selected] is null for an item that opens something instead of being a page. */
@Composable
private fun NavItem(glyph: String, label: String, selected: Boolean?, enabled: Boolean, modifier: Modifier,
                    disabledReason: String? = null, highlight: Boolean = false, onClick: () -> Unit) {
    val color = when {
        !enabled -> Fx.border
        highlight -> Fx.warn
        selected == true -> Fx.accent
        else -> Fx.muted
    }
    val press: () -> Unit = {
        if (enabled) onClick() else AppState.show("Terminal unavailable: ${disabledReason ?: "no shell for this location"}")
    }
    val pressable = if (selected == null) Modifier.clickable(role = Role.Button, onClick = press)
        else Modifier.selectable(selected = selected, role = Role.Tab, onClick = press)
    Column(modifier.then(pressable).semantics {
        contentDescription = navDescription(label, needsChoice = highlight, enabled, disabledReason)
        if (!enabled) disabled()
    }.padding(vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(glyph, color = color, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        Text(label, color = color, fontSize = 9.sp, autoSize = navLabelAutoSize(LocalDensity.current.fontScale),
            textAlign = TextAlign.Center, softWrap = false, maxLines = 1)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TabsDrawer(onDone: () -> Unit) {
    val ws by Workspace.state.collectAsState()
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Tabs", color = Fx.fg, fontSize = 14.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f).semantics { heading() })
            BarButton("+ New tab") { Workspace.openTab(ws.activeTab?.location ?: Workspace.home); onDone() }
        }
        Row(Modifier.padding(horizontal = 10.dp)) {
            if (ws.split == null) BarButton("Split view") { Workspace.openSplit(); onDone() }
            else BarButton("Close split") { Workspace.setSplit(null); onDone() }
            BarButton("Locations & access…") { ws.active?.let { AppState.push(Overlay.Locations(it)) }; onDone() }
        }
        Text("Tap to switch · hold to show beside the active tab", color = Fx.muted, fontSize = 9.sp, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
        LazyColumn(Modifier.weight(1f)) {
            itemsIndexed(ws.tabs, key = { _, t -> t.id }) { i, t ->
                val isActive = t.id == ws.active
                val isSplit = t.id == ws.split
                val term = FeatureScreens.terminalState(t.id)
                val missing = unavailable(t.location)
                Row(Modifier.fillMaxWidth().background(if (isActive) Fx.selection else Color.Transparent)
                    .combinedClickable(role = Role.Tab, onLongClickLabel = if (isActive) null else "Show beside the active tab",
                        onClick = { Workspace.activate(t.id); AppState.page = Page.EXPLORE; onDone() },
                        onLongClick = { if (!isActive) { Workspace.setSplit(t.id); onDone() } })
                    .semantics {
                        selected = isActive
                        contentDescription = tabDescription(i + 1, t.location.name, t.location.display, missing, term)
                        tabState(isActive, isSplit)?.let { stateDescription = it }
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${i + 1}. ${t.location.name}" + if (isActive) "  ●" else if (isSplit) "  ◐" else "",
                            color = if (isActive) Fx.accent else Fx.fg, fontSize = 12.sp, fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal)
                        Text(t.location.display, color = Fx.muted, fontSize = 9.sp, maxLines = 2)
                        if (missing) Text("Unavailable", color = Fx.warn, fontSize = 10.sp)
                        if (term != null) Text(term, color = Fx.muted, fontSize = 9.sp)
                    }
                    // Takes up 32 dp as drawn; the 48 dp target reaches into the row's own padding.
                    Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                        Box(Modifier.requiredSize(48.dp).clickable(role = Role.Button) { CloseTab.request(t.id) }
                            .semantics { contentDescription = "Close tab ${t.location.name}" }, contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.Close, null, tint = Fx.muted, modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
        }
    }
}

/** Terminal page for the active tab. */
@Composable
private fun TerminalPage(tabId: String?) {
    val ws by Workspace.state.collectAsState()
    val tab = ws.tab(tabId)
    if (tab == null) { Text("No tab open", color = Fx.muted, modifier = Modifier.padding(12.dp)); return }
    FeatureScreens.Terminal(tab.id, tab.location)
}
