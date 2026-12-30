// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.muntedcrocodile.filexplorer.jobs.JobManager
import dev.muntedcrocodile.filexplorer.terminal.ShellMenu
import dev.muntedcrocodile.filexplorer.terminal.TerminalRegistry
import dev.muntedcrocodile.filexplorer.terminal.tint
import dev.muntedcrocodile.filexplorer.workspace.SaveStatus
import dev.muntedcrocodile.filexplorer.workspace.Tab
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AppRoot(shortcuts: PageShortcuts, onExit: () -> Unit) {
    val ws by Workspace.state.collectAsState()
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val leftPages = rememberSaveableStateHolder()
    var bottomBarHeight by remember { mutableIntStateOf(0) }
    var folderBarHeight by remember { mutableIntStateOf(0) }
    var height by remember { mutableIntStateOf(0) }
    val keyboard = WindowInsets.ime
    val density = LocalDensity.current
    val overlay = AppState.overlays.lastOrNull()
    val window = LocalWindowInfo.current.containerSize
    val ahead = laidOutAhead(AppState.page, overlay != null, window)
    val keyboardEnd = WindowInsets.imeAnimationTarget
    val end = WindowInsets.systemBars.union(WindowInsets.displayCutout).union(keyboardEnd)
    // Derived, because the keyboard's height changes in every frame while it opens.
    val low by remember(keyboard, keyboardEnd, density, ahead, window) {
        derivedStateOf {
            val space = if (ahead) window.height - end.getTop(density) - end.getBottom(density) else height
            lowTerminal(AppState.page, (if (ahead) keyboardEnd else keyboard).getBottom(density) > 0, space.takeIf { it > 0 }?.let { with(density) { it.toDp() } })
        }
    }
    val scope = rememberCoroutineScope()
    val active = ws.activeTab

    val pickTree = documentPicker()
    val saveStatus by Workspace.saveStatus.collectAsState()
    val workspaceNotice by Workspace.notice.collectAsState()
    if (active == null) {
        Text("Loading workspace…", color = Fx.muted, modifier = Modifier.safeDrawingPadding().padding(12.dp))
        return
    }
    // Derived, so that a tap that only changes how much is selected does not redraw everything.
    val panes = listOfNotNull(active.id, ws.split)
    val selected by remember(panes) { derivedStateOf { panes.firstOrNull { AppState.selected(it).isNotEmpty() } } }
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

    val safe = if (ahead) Modifier.windowInsetsPadding(end).consumeWindowInsets(WindowInsets.safeDrawing) else Modifier.safeDrawingPadding()
    Box(Modifier.fillMaxSize().background(Fx.bg).then(safe)) {
        Column(Modifier.fillMaxSize().onSizeChanged { height = it.height }) {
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
                        TabsDrawer(opening = { drawer.targetValue == DrawerValue.Open }, onDone = { scope.launch { drawer.close() } })
                    }
                }) {
                    Column(Modifier.fillMaxSize()) {
                        val page = AppState.page
                        // Explorer panes name themselves after their folder.
                        val named = if (page == Page.EXPLORE) Modifier else Modifier.semantics { paneTitle = page.label }
                        Box(Modifier.weight(1f).fillMaxWidth().then(named)) {
                            when (page) {
                                Page.EXPLORE -> Workspace { folderBarHeight = it }
                                Page.TERMINAL -> TerminalPage(active.id, low)
                                Page.JOBS -> JobsScreen()
                                // Text typed there must outlive a visit to another page.
                                Page.SETTINGS -> leftPages.SaveableStateProvider(page.name) { SettingsScreen(pickTree) }
                            }
                        }
                        Box(Modifier.onSizeChanged { bottomBarHeight = it.height }) {
                            // An open drawer covers the bar: a tap there only closes the drawer.
                            BottomBar(shortcuts, visible = !low, reachable = { AppState.overlays.isEmpty() && AppState.dialog == null && !drawer.isOpen },
                                onTabs = { scope.launch { drawer.open() } })
                        }
                    }
                }
                if (overlay != null) {
                    Box(Modifier.fillMaxSize().background(Fx.bg).semantics { paneTitle = overlayPaneTitle(overlay) }) {
                        when (overlay) {
                            is Overlay.Editor -> FeatureScreens.Editor(overlay.location, overlay.tabId) { AppState.pop() }
                            is Overlay.Search -> SearchScreen(overlay) { AppState.pop() }
                            is Overlay.Connections -> FeatureScreens.Connections(overlay.edit) { AppState.pop() }
                            is Overlay.Drafts -> FeatureScreens.Drafts { AppState.pop() }
                            is Overlay.About -> AboutScreen { AppState.pop() }
                        }
                    }
                }
            }
        }
        TapShieldHost()
        DialogHost()
        CloseTabHost()
        ConflictHost()
        FeatureScreens.GlobalHosts()
        val lift = with(LocalDensity.current) {
            messageLift(if (overlay == null) bottomBarHeight.toDp() else 0.dp,
                if (overlay == null && AppState.page == Page.EXPLORE) folderBarHeight.toDp() else 0.dp)
        }
        Box(Modifier.fillMaxSize().imePadding(), contentAlignment = Alignment.BottomCenter) { Box(Modifier.padding(bottom = lift)) { ToastHost() } }
    }
}

/** One or two visible directories (the two-directory workspace), and one bar for the active one. */
@Composable
private fun Workspace(onBarHeight: (Int) -> Unit) {
    val ws by Workspace.state.collectAsState()
    val active = ws.activeTab ?: return
    val second = ws.tab(ws.split)
    val contents = remember { HashMap<String, PaneContent>() }
    contents.keys.retainAll(setOfNotNull(active.id, second?.id))
    fun content(tab: Tab) = contents.getOrPut(tab.id) { PaneContent() }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (second == null) ExplorerPane(active.id, content(active), Modifier.fillMaxSize().semantics { paneTitle = folderPaneTitle(active.location) })
            else BoxWithConstraints(Modifier.fillMaxSize()) {
                val panes = remember(active.id, second.id) { paneOrder(AppState.panes, active.id, second.id).also { AppState.panes = it } }
                    .mapNotNull(ws::tab)
                if (maxWidth > 600.dp) Row(Modifier.fillMaxSize()) {
                    panes.forEach { key(it.id) { PaneFrame(it, it.id == active.id, content(it), Modifier.weight(1f).fillMaxHeight()) } }
                } else Column(Modifier.fillMaxSize()) {
                    panes.forEach { key(it.id) { PaneFrame(it, it.id == active.id, content(it), Modifier.weight(1f).fillMaxWidth()) } }
                }
            }
        }
        key(active.id) { FolderBar(active, content(active), Modifier.onSizeChanged { onBarHeight(it.height) }) }
    }
}

@Composable
private fun PaneFrame(tab: Tab, isActive: Boolean, content: PaneContent, modifier: Modifier) {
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
        // The touch itself goes on to what is under the finger. This stays when the pane becomes active:
        // taking it away during the touch would cancel the touch for everything inside too.
        val inactive by rememberUpdatedState(!isActive)
        Box(Modifier.weight(1f).pointerInput(tab.id) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (inactive) Workspace.activate(tab.id)
            }
        }) {
            ExplorerPane(tab.id, content, Modifier.fillMaxSize().semantics { paneTitle = folderPaneTitle(tab.location) })
        }
    }
}

@Composable
private fun BottomBar(shortcuts: PageShortcuts, visible: Boolean, reachable: () -> Boolean, onTabs: () -> Unit) {
    val ws by Workspace.state.collectAsState()
    val jobs by JobManager.jobs.collectAsState()
    val activeJobs = jobs.count { !it.status.finished }
    val waiting = jobs.any { it.question != null }
    val tab = ws.activeTab
    val (shellDir, reason) = tab?.let { Integration.shellDirectory(it.location) } ?: (null to "No tab open")
    val terminalAvailable = shellDir != null || (tab != null && !unavailable(tab.location) && FeatureScreens.terminalAvailable(tab.location))
    // Where a local shell shows, a press on Terminal opens the menu with Android and Linux.
    val menuDir = tab?.let { FeatureScreens.localShellDirectory(it.location) }.takeIf { AppState.page == Page.TERMINAL }
    LaunchedEffect(menuDir == null, tab?.id) { AppState.shellMenu = false }
    // The one list of items. A shortcut's number is the item's position in it.
    val items = listOf(
        BarItem("☰", "Tabs (${ws.tabs.size})", null, onPress = onTabs),
        BarItem("▤", "Explore", AppState.page == Page.EXPLORE) { AppState.page = Page.EXPLORE },
        BarItem(">_", "Terminal", AppState.page == Page.TERMINAL, terminalAvailable,
            disabledReason = reason, shell = if (menuDir != null && tab != null) TerminalRegistry.kind(tab.id) else null) {
            if (menuDir != null) AppState.shellMenu = true else AppState.page = Page.TERMINAL
        },
        BarItem(if (waiting) "!" else "⇅", if (activeJobs > 0) "Jobs $activeJobs" else "Jobs", AppState.page == Page.JOBS,
            highlight = waiting) { AppState.page = Page.JOBS; answerConflict() },
        BarItem("⚙\uFE0E", "Settings", AppState.page == Page.SETTINGS) { AppState.page = Page.SETTINGS },
    )
    SideEffect { shortcuts.bar = ShownBar(items, reachable) }
    DisposableEffect(shortcuts) { onDispose { shortcuts.bar = null } }
    if (!visible) return // The shortcuts still work.
    Row(Modifier.fillMaxWidth().background(Fx.panel).selectableGroup().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        items.forEach {
            Box(Modifier.weight(1f)) {
                NavItem(it, Modifier.fillMaxWidth())
                if (tab != null && menuDir != null && it.shell != null) ShellMenu(tab.id, menuDir)
            }
        }
    }
}

@Composable
private fun NavItem(item: BarItem, modifier: Modifier) {
    val color = when {
        !item.enabled -> Fx.border
        item.highlight -> Fx.warn
        item.selected == true -> item.shell?.tint ?: Fx.accent
        else -> Fx.muted
    }
    val pressable = if (item.selected == null) Modifier.clickable(role = Role.Button, onClick = item::press)
        else Modifier.selectable(selected = item.selected, role = Role.Tab, onClick = item::press)
    Column(modifier.then(pressable).semantics {
        contentDescription = navDescription(item.label, needsChoice = item.highlight, item.enabled, item.disabledReason)
        if (!item.enabled) disabled()
        item.shell?.let {
            stateDescription = "${it.label} shell"
            onClick("Choose Android or Linux") { item.press(); true }
        }
    }.padding(vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(item.glyph, color = color, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        Text(item.label, color = color, fontSize = 9.sp, autoSize = navLabelAutoSize(LocalDensity.current.fontScale),
            textAlign = TextAlign.Center, softWrap = false, maxLines = 1, modifier = Modifier.padding(horizontal = 3.dp))
    }
}

/** Terminal page for the active tab. */
@Composable
private fun TerminalPage(tabId: String?, low: Boolean) {
    val ws by Workspace.state.collectAsState()
    val tab = ws.tab(tabId)
    if (tab == null) { Text("No tab open", color = Fx.muted, modifier = Modifier.padding(12.dp)); return }
    FeatureScreens.Terminal(tab.id, tab.location, low)
}
