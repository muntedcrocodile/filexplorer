// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Environment
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.muntedcrocodile.filexplorer.fs.DocumentFileSystem
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.fs.visibleText
import dev.muntedcrocodile.filexplorer.ops.Operations
import dev.muntedcrocodile.filexplorer.workspace.DirState
import dev.muntedcrocodile.filexplorer.thumbs.Thumbnails
import dev.muntedcrocodile.filexplorer.thumbs.rememberThumbnail
import dev.muntedcrocodile.filexplorer.ui.grid.FileGrid
import dev.muntedcrocodile.filexplorer.ui.grid.GridSpec
import dev.muntedcrocodile.filexplorer.ui.grid.ListThumb
import dev.muntedcrocodile.filexplorer.ui.grid.ListThumbSize
import dev.muntedcrocodile.filexplorer.ui.grid.ThumbStatus
import dev.muntedcrocodile.filexplorer.ui.grid.ThumbView
import dev.muntedcrocodile.filexplorer.ui.grid.stableKey
import dev.muntedcrocodile.filexplorer.workspace.Field
import dev.muntedcrocodile.filexplorer.workspace.Format
import dev.muntedcrocodile.filexplorer.workspace.SortKey
import dev.muntedcrocodile.filexplorer.workspace.Sorting
import dev.muntedcrocodile.filexplorer.workspace.Strftime
import dev.muntedcrocodile.filexplorer.workspace.ViewMode
import dev.muntedcrocodile.filexplorer.workspace.ViewSettings
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

fun kindLabel(location: Location): String = when (location) {
    is Location.Local -> "Local path"
    is Location.Document -> "Document URI"
    is Location.Archive -> "Archive"
    is Location.Remote -> "Remote"
}

/** One explorer pane bound to a tab. */
@Composable
fun ExplorerPane(tabId: String, modifier: Modifier = Modifier, compactHeader: Boolean = false) {
    val ws by Workspace.state.collectAsState()
    val dirs by Workspace.dirs.collectAsState()
    val tab = ws.tab(tabId) ?: return
    if (unavailable(tab.location)) {
        LaunchedEffect(tabId, tab.location) {
            AppState.clearSelection(tabId)
            Integration.cancelAdmission(tabId)
        }
        Column(modifier.padding(8.dp)) {
            Text(visibleName(tab.location.display), color = Fx.muted, fontSize = 11.sp)
            RebindLocation(tab.location) { Workspace.rebind(tabId, tab.location, it) }
            if (tab.back.isNotEmpty()) BarButton("Back") { Workspace.back(tabId) }
            BarButton(ListingHelp.CONNECTION.label) { AppState.push(Overlay.Connections()) }
        }
        return
    }
    // One instance while nothing changes: rows compare it by identity and would all be drawn again on each tap.
    val settings = remember(tab.overrides, ws.defaults) { ws.settingsFor(tab) }
    val dir = dirs[tabId]?.takeIf { it.location == tab.location }
    val context = LocalContext.current
    val path = pathInfo(tab.location)
    val reveals by Workspace.reveals.collectAsState()
    val pendingTargets by Workspace.pendingTargets.collectAsState()
    val reveal = reveals[tabId]?.takeIf { it.directory == tab.location }
    val entries = dir?.entries
    // Keep the previous sorted list on screen while a refresh or re-sort runs; only another
    // tab or location starts from an empty list.
    val owner = tabId to tab.location
    val sortKey = listOf(settings.showHidden, settings.sortKey, settings.ascending, settings.grouping)
    val contentId = dir?.contentId
    val sortedFor by produceState<SortedListing?>(null, owner, contentId, sortKey) {
        if (value?.owner != owner) value = null
        if (entries != null && (entries.isNotEmpty() || dir?.loading == false)) {
            value = SortedListing(owner, contentId, sortKey, withContext(Dispatchers.Default) { Sorting.sort(entries, settings) }, failed = dir?.error != null)
        }
    }
    val sortedListing = sortedFor?.takeIf { it.owner == owner }
    val sorted = sortedListing?.entries
    // The list on screen may still be the previous listing's; decisions wait for the current one.
    val current = sortedListing.currentFor(dir, sortKey)
    val visible = sorted.orEmpty()
    val selection = shownSelection(visible, AppState.selected(tabId))
    // Rows select only what they show, so entries can drop out of the selection only when the list changes.
    LaunchedEffect(sortedListing) {
        val before = AppState.selected(tabId)
        val kept = sortedListing?.keepListed(before) ?: return@LaunchedEffect
        if (kept !== before) AppState.selection[tabId] = kept
    }
    // Read when an action runs, not when its button was drawn: the listing may have changed since.
    fun selectedEntries() = effectiveSelection(sortedFor?.takeIf { it.owner == owner }?.entries.orEmpty(), AppState.selected(tabId))
    fun selectAll() { AppState.selection[tabId] = visible.mapTo(mutableSetOf()) { it.location } }

    Column(modifier.background(Fx.bg)) {
        PathBar(tabId, tab.location, ws.bookmarks.any { it.location == tab.location }, tab.back.isNotEmpty(), tab.forward.isNotEmpty(), path.crumbs,
            tab.overrides.effectiveViewMode, ws.split != null, ::selectAll)
        val waiting = pendingTargets[tabId]
        if (waiting != null) Banner("Waiting for the shell prompt to open ${visibleName(waiting.name.ifEmpty { waiting.display })}", "Cancel") {
            Workspace.cancelPending(tabId)
        }
        val accessOff = tab.location is Location.Local && !Environment.isExternalStorageManager() &&
            (tab.location.path.startsWith("/storage/") || tab.location.path.startsWith("/sdcard"))
        if (accessOff) {
            Banner("All-files access is off: shared storage listings may be incomplete.", "Grant") { Permissions.requestAllFiles(context) }
        }
        StatusLine(dir, visible.size, settings)
        Box {
            SortHeader(tabId, settings)
            // Over the header's lower edge, so that the list does not move when loading starts and ends.
            if (dir?.loading == true || sorted == null) LinearProgressIndicator(Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                color = Fx.accent, trackColor = Fx.panel2)
        }
        if (sorted == null) return@Column
        val listState = remember(tabId, tab.location) { AppState.restoreScroll(tabId, tab.location) }
        val gridState = remember(tabId, tab.location) { AppState.restoreGridScroll(tabId, tab.location) }
        DisposableEffect(listState, gridState) {
            onDispose {
                AppState.saveScroll(tabId, tab.location, listState)
                AppState.saveGridScroll(tabId, tab.location, gridState)
            }
        }
        LaunchedEffect(tabId, tab.location, reveal, current) {
            if (reveal == null) return@LaunchedEffect
            when (val decision = revealDecision(dir, sortedListing, sortKey, reveal.target)) {
                RevealDecision.Wait -> return@LaunchedEffect
                RevealDecision.Drop -> Unit // The listing failed; do not reveal it later.
                is RevealDecision.Show -> {
                    if (tab.overrides.effectiveViewMode == ViewMode.GRID) gridState.scrollToItem(decision.index + 1) // parent row
                    else listState.scrollToItem(decision.index + 1) // parent row
                    AppState.selection[tabId] = setOf(reveal.target)
                }
                RevealDecision.Hidden -> AppState.show("This match is hidden. Enable Show hidden entries in Settings.")
                RevealDecision.Missing -> AppState.show("Match no longer listed")
            }
            Workspace.consumedReveal(tabId, reveal)
        }
        val error = dir?.error
        // Judged on the current listing only: until its sort lands, the list on screen is the previous one.
        val nothing = if (current && dir != null) nothingShown(dir, visible.size, accessOff) else null
        val parent = path.parent ?: path.containerParent
        fun help(way: ListingHelp) {
            when (way) {
                ListingHelp.RETRY -> Workspace.refresh(tabId)
                ListingHelp.ACCESS -> {
                    Workspace.activate(tabId) // Settings opens a granted folder in the active tab.
                    way.settings?.let(AppState::openSettings)
                }
                ListingHelp.CONNECTION -> AppState.push(Overlay.Connections())
                ListingHelp.PARENT -> parent?.let { Workspace.navigate(tabId, it) }
                ListingHelp.GRANT -> Permissions.requestAllFiles(context)
            }
        }
        if (tab.overrides.effectiveViewMode == ViewMode.GRID) {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val density = LocalDensity.current
                val tilePx = with(density) { ((maxWidth - GridSpec.outerPadding * 2 - GridSpec.gap * (GridSpec.COLUMNS - 1)) / GridSpec.COLUMNS).roundToPx() }
                    .coerceAtLeast(1)
                FileGrid(
                    entries = visible, settings = settings, selection = selection,
                    onOpen = { e -> if (e.isDirectory) Workspace.navigate(tabId, e.location) else Integration.open(context, tabId, e) },
                    onToggle = { AppState.toggle(tabId, it) },
                    onSetSelection = { AppState.selection[tabId] = it },
                    onDetails = { AppState.dialog = DialogRequest.Details(it, tabId) },
                    thumb = { e, m -> EntryThumb(e, tilePx, m) },
                    modifier = Modifier.fillMaxSize(),
                    state = gridState,
                ) {
                    val full: LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }
                    item(key = "..", span = full) { ParentRow(tabId, tab.location, path) }
                    if (error != null) item(key = "error", span = full) { ListingError(tabId, tab.location, error, parent != null, ::help) }
                    else if (nothing != null) item(key = "empty", span = full) { EmptyListing(nothing, ::help) }
                }
            }
        } else {
            val listThumbPx = with(LocalDensity.current) { ListThumbSize.roundToPx() }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState) {
                item(key = "..") { ParentRow(tabId, tab.location, path) }
                if (error != null) item(key = "error") { ListingError(tabId, tab.location, error, parent != null, ::help) }
                else if (nothing != null) item(key = "empty") { EmptyListing(nothing, ::help) }
                items(visible, key = { stableKey(it.location) }) { e ->
                    EntryRow(tabId, e, settings, e.location in selection, selection.isNotEmpty(), listThumbPx)
                }
            }
        }
        if (selection.isNotEmpty()) SelectionBar(tabId, selection.size, ::selectedEntries, tab.location, path.containerParent, ::selectAll)
    }
}

/** A sorted copy of one published listing ([contentId]) under one set of sort settings ([key]). [failed] when it was an error. */
internal class SortedListing(val owner: Any, val contentId: Any?, val key: Any, val entries: List<Entry>, val failed: Boolean = false)

/** True only when [this] was sorted from [dir]'s published listing with the current settings. */
internal fun SortedListing?.currentFor(dir: DirState?, key: Any): Boolean =
    this != null && dir != null && !dir.loading && contentId == dir.contentId && this.key == key

internal sealed interface RevealDecision {
    data object Wait : RevealDecision
    data object Drop : RevealDecision
    data class Show(val index: Int) : RevealDecision
    data object Hidden : RevealDecision
    data object Missing : RevealDecision
}

/** What to do with a pending search reveal, judged only against the current listing. */
internal fun revealDecision(dir: DirState?, sorted: SortedListing?, key: Any, target: Location): RevealDecision {
    if (!sorted.currentFor(dir, key)) return RevealDecision.Wait
    checkNotNull(sorted); checkNotNull(dir)
    if (dir.error != null) return RevealDecision.Drop
    val index = sorted.entries.indexOfFirst { it.location == target }
    return when {
        index >= 0 -> RevealDecision.Show(index)
        dir.entries.any { it.location == target && it.isHidden } -> RevealDecision.Hidden
        else -> RevealDecision.Missing
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ListingError(tabId: String, location: Location, error: dev.muntedcrocodile.filexplorer.fs.FsException, hasParent: Boolean,
                         onHelp: (ListingHelp) -> Unit) {
    val password = dev.muntedcrocodile.filexplorer.archive.ArchiveErrors.passwordNeeded(error)
    val copy = dev.muntedcrocodile.filexplorer.archive.ArchiveErrors.stagingNeeded(error)
    Column(Modifier.padding(10.dp)) {
        Text(when {
            password != null -> if (password.wrongPassword) "Wrong password for this archive" else "This archive is encrypted"
            copy != null -> "This archive must be copied to the device before it can be browsed"
            else -> visibleText(error.userMessage)
        }, color = if (password != null || copy != null) Fx.warn else Fx.danger, fontSize = 12.sp)
        FlowRow(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (password != null) BarButton("Enter password") { AppState.dialog = DialogRequest.ArchivePassword(password.container, password.wrongPassword, tabId) }
            if (copy != null) BarButton("Copy and open…") { Workspace.ticket(tabId)?.let { AppState.dialog = DialogRequest.ArchiveCopy(copy, tabId, location, it) } }
            listingHelp(error.error, location, hasParent, needsAnswer = password != null || copy != null).forEach { way ->
                BarButton(way.label) { onHelp(way) }
            }
        }
    }
}

@Composable
private fun EmptyListing(nothing: NothingShown, onHelp: (ListingHelp) -> Unit) {
    Column(Modifier.padding(10.dp)) {
        Text(nothing.text, color = Fx.muted, fontSize = 11.sp)
        nothing.help?.let { BarButton(it.label) { onHelp(it) } }
    }
}

/** Pipeline thumbnail for a grid tile or list row; decorative (the tile or row carries the semantics). */
@Composable
private fun EntryThumb(entry: Entry, px: Int, modifier: Modifier) {
    val state by rememberThumbnail(entry, px)
    ThumbView(state, entry, modifier.clearAndSetSemantics {})
}

private data class PathInfo(
    val crumbs: List<Pair<Location, String>>,
    val containerParent: Location? = null,
    val status: String? = null,
) {
    val parent: Location? get() = crumbs.getOrNull(crumbs.lastIndex - 1)?.first
}

@Composable
private fun pathInfo(location: Location): PathInfo = key(location) {
    val initial = listOf(location to location.name)
    val path by produceState(PathInfo(initial, status = "Resolving parent…"), location) {
        value = fileIo {
            try {
                val fs = FileSystems.of(location)
                val chain = fs.breadcrumbs(location)
                val unresolved = location is Location.Document && chain.size == 1 &&
                    DocumentFileSystem.rootOf(location.tree()) != location
                PathInfo(chain.map { l ->
                    l to when (l) {
                        is Location.Local -> l.name
                        is Location.Document -> (fs as? DocumentFileSystem)?.displayName(l) ?: l.name
                        is Location.Archive -> if (l.path.isEmpty()) l.container.name + "!" else l.name
                        is Location.Remote -> if (l.path == "/") l.label else l.name
                    }
                }, (location as? Location.Archive)?.let { Integration.parentOrNull(it.container) },
                    if (unresolved) "Provider could not resolve the parent folder" else null)
            } catch (_: Exception) { PathInfo(initial, status = "Parent folder unavailable") }
        }
    }
    path
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PathBar(tabId: String, location: Location, bookmarked: Boolean, canBack: Boolean, canForward: Boolean,
                    crumbs: List<Pair<Location, String>>, viewMode: ViewMode, split: Boolean, selectAll: () -> Unit) {
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().background(Fx.panel).padding(horizontal = 6.dp, vertical = 3.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // The label gives way at large font sizes, never the buttons.
            Text(kindLabel(location).uppercase(), color = Fx.muted, fontSize = 9.sp, letterSpacing = 0.6.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            ToolIcon(Icons.AutoMirrored.Filled.ArrowBack, "Back", enabled = canBack) { Workspace.back(tabId) }
            ToolIcon(Icons.AutoMirrored.Filled.ArrowForward, "Forward", enabled = canForward) { Workspace.forward(tabId) }
            ToolIcon(Icons.Default.Refresh, "Refresh") {
                Workspace.refresh(tabId)
                Thumbnails.retryFailed()
            }
            ToolIcon(Icons.Default.Search, "Search here") { AppState.push(Overlay.Search(location, tabId)) }
            ToolIcon(if (viewMode == ViewMode.GRID) Icons.AutoMirrored.Filled.ViewList else Icons.Default.GridView, viewMode.toggleLabel) {
                Workspace.setViewMode(tabId, viewMode.toggled)
            }
            ToolIcon(if (bookmarked) Icons.Default.Star else Icons.Default.StarBorder, if (bookmarked) "Remove bookmark" else "Bookmark",
                tint = if (bookmarked) Fx.warn else Fx.muted) {
                if (bookmarked) Workspace.removeBookmark(location) else AppState.dialog = DialogRequest.Bookmark(location)
            }
            ToolIcon(Icons.Default.Add, "New file or folder", unavailable = ARCHIVE_READ_ONLY.takeIf { location is Location.Archive }) { AppState.dialog = DialogRequest.Create(location, tabId) }
            Box {
                ToolIcon(Icons.Default.MoreVert, "More") { menu = true }
                DropdownMenu(menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Go to local path…") }, onClick = { menu = false; AppState.dialog = DialogRequest.GoToPath(tabId) })
                    DropdownMenuItem(text = { Text("Open in new tab") }, onClick = { menu = false; Workspace.openTab(location) })
                    if (split) DropdownMenuItem(text = { Text("Close split") }, onClick = { menu = false; Workspace.setSplit(null) })
                    else DropdownMenuItem(text = { Text("Split view") }, onClick = { menu = false; Workspace.openSplit() })
                    DropdownMenuItem(text = { Text("Copy address") }, onClick = {
                        menu = false
                        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("address", location.display))
                        AppState.show("Address copied")
                    })
                    DropdownMenuItem(text = { Text("Select all") }, onClick = {
                        menu = false
                        selectAll()
                    })
                }
            }
        }
        // Exact address first: every segment navigates to that ancestor.
        FlowRow(Modifier.fillMaxWidth().semantics { contentDescription = "Location ${visibleName(location.display)}" }) {
            crumbs.forEachIndexed { i, (loc, label) ->
                val current = i == crumbs.lastIndex
                val sep = when {
                    i == 0 -> ""
                    loc is Location.Local && crumbs[i - 1].first.let { it is Location.Local && it.path == "/" } -> ""
                    loc is Location.Archive && crumbs[i - 1].first !is Location.Archive -> " "
                    else -> "/"
                }
                if (sep.isNotEmpty()) Text(sep, color = Fx.muted, fontSize = 12.sp, modifier = Modifier.clearAndSetSemantics {})
                Text(visibleName(label), fontSize = 12.sp, fontWeight = if (current) FontWeight.Bold else FontWeight.Normal,
                    color = if (current) Fx.accent else Fx.fg,
                    modifier = Modifier.clickable(enabled = !current) { Workspace.navigate(tabId, loc) }.padding(horizontal = 1.dp, vertical = 2.dp))
            }
        }
        if (location !is Location.Local) {
            Text(visibleName(location.display), color = Fx.muted, fontSize = 9.sp, modifier = Modifier.padding(top = 1.dp))
        }
    }
}

@Composable
private fun ToolIcon(icon: ImageVector, description: String, enabled: Boolean = true, tint: Color = Fx.muted, unavailable: String? = null, onClick: () -> Unit) {
    // With a reason in [unavailable] the button looks disabled, and a tap gives the reason.
    val press = if (unavailable == null) onClick else ({ AppState.show(unavailable) })
    Box(Modifier.size(30.dp).clickable(enabled = enabled, onClick = press).semantics {
        contentDescription = if (unavailable == null) description else "$description, unavailable: $unavailable"
        if (unavailable != null) disabled()
    }, contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = if (enabled && unavailable == null) tint else Fx.border, modifier = Modifier.size(18.dp))
    }
}

@Composable
fun Banner(text: String, action: String?, onAction: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(Color(0x17F59E0B)).padding(horizontal = 8.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, color = Fx.warn, fontSize = 10.sp, modifier = Modifier.weight(1f))
        if (action != null) Text(action, color = Fx.warn, fontSize = 10.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.border(1.dp, Fx.warn, androidx.compose.foundation.shape.RoundedCornerShape(4.dp)).clickable(onClick = onAction).padding(horizontal = 6.dp, vertical = 1.dp))
    }
}

@Composable
private fun StatusLine(dir: dev.muntedcrocodile.filexplorer.workspace.DirState?, shown: Int, s: ViewSettings) {
    if (dir == null) return
    val loading by Thumbnails.loading.collectAsState()
    val failed by Thumbnails.failed.collectAsState()
    val text = buildAnnotatedString {
        append(statusParts(dir, shown, s).joinToString(" · "))
        ThumbStatus.loading(loading)?.let { withStyle(SpanStyle(color = Fx.focus)) { append(" · $it") } }
        ThumbStatus.failed(failed)?.let { withStyle(SpanStyle(color = Fx.warn)) { append(" · $it") } }
    }
    Text(text, color = if (!dir.complete) Fx.warn else Fx.muted, fontSize = 9.sp,
        modifier = Modifier.fillMaxWidth().background(Fx.panel2).padding(horizontal = 8.dp, vertical = 2.dp))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SortHeader(tabId: String, s: ViewSettings) {
    val keys = listOf(SortKey.NAME, SortKey.SIZE, SortKey.MODIFIED, SortKey.MODE, SortKey.OWNER, SortKey.GROUP, SortKey.LINKS, SortKey.TYPE, SortKey.EXTENSION)
    FlowRow(Modifier.fillMaxWidth().background(Fx.panel2).padding(horizontal = 6.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        for (k in keys) {
            val active = s.sortKey == k
            Text((k.label + if (active) (if (s.ascending) " ↑" else " ↓") else "").uppercase(),
                color = if (active) Fx.accent else Fx.muted, fontSize = 9.sp, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                modifier = Modifier.clickable {
                    val next = if (active) s.copy(ascending = !s.ascending) else s.copy(sortKey = k, ascending = k == SortKey.NAME || k == SortKey.TYPE || k == SortKey.EXTENSION || k == SortKey.OWNER || k == SortKey.GROUP)
                    Workspace.setTabSettings(tabId, next)
                }.semantics { contentDescription = "Sort by ${k.label}" + if (active) if (s.ascending) ", ascending" else ", descending" else "" }
                    .padding(horizontal = 4.dp, vertical = 4.dp))
        }
    }
}

@Composable
private fun ParentRow(tabId: String, location: Location, path: PathInfo) {
    val parent = path.parent
    if (path.status != null) {
        // Same height as the parent row it stands in for, so the list does not jump.
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("", fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Text(path.status, color = Fx.muted, fontSize = 10.sp)
        }
        return
    }
    if (parent != null) {
        Row(Modifier.fillMaxWidth().background(Color(0x12059669)).clickable { Workspace.navigate(tabId, parent) }
            .semantics { contentDescription = "Parent folder ${visibleName(parent.display)}" }.padding(horizontal = 8.dp, vertical = 5.dp)) {
            Text("../", color = Fx.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(8.dp))
            Text(visibleName(parent.display), color = Fx.muted, fontSize = 9.sp, modifier = Modifier.weight(1f))
        }
    } else {
        val (text, action) = when (location) {
            is Location.Local -> "/ is the top of the filesystem" to null
            is Location.Document -> "Top of this document tree: Android granted access to this folder only" to null
            is Location.Archive -> "Top of the archive · tap to show it in its folder" to location.container
            is Location.Remote -> "Top of this connection" to null
        }
        val target = action?.let { path.containerParent }
        Text(text, color = Fx.muted, fontSize = 9.sp,
            modifier = Modifier.fillMaxWidth().background(Fx.panel).let { m -> if (target != null) m.clickable { Workspace.navigate(tabId, target) } else m }
                .padding(horizontal = 8.dp, vertical = 5.dp))
    }
}

/** The line under a name in the list. An archive or a server chooses the owner, group and link target. */
internal fun metaText(e: Entry, s: ViewSettings): String = buildList {
    if (Field.MODE in s.fields && (e.mode != null || e.location is Location.Local)) add(Format.mode(e.type, e.mode))
    if (Field.LINKS in s.fields && e.links != null) add("${e.links}")
    if (Field.OWNER in s.fields && (e.owner != null || e.uid != null)) add(e.owner?.let(::visibleName) ?: e.uid.toString())
    if (Field.GROUP in s.fields && (e.group != null || e.gid != null)) add(e.group?.let(::visibleName) ?: e.gid.toString())
    if (Field.MODIFIED in s.fields) add(Strftime.format(e.modified, s.timeFormat, s.utc))
    if (Field.TARGET in s.fields && e.linkTarget != null) add("→ " + visibleName(e.linkTarget) + if (e.targetType == null) " (broken)" else "")
}.joinToString("  ") { it.replace(' ', '\u00A0') }

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EntryRow(tabId: String, e: Entry, s: ViewSettings, selected: Boolean, selecting: Boolean, thumbPx: Int) {
    val context = LocalContext.current
    val nameColor = when {
        e.isDirectory -> Fx.accent
        e.type == EntryType.SYMLINK -> Fx.warn
        else -> Fx.fg
    }
    Row(
        Modifier.fillMaxWidth()
            .background(if (selected) Fx.selection else Color.Transparent)
            .combinedClickable(
                onClickLabel = tapLabel(selecting, selected),
                onLongClickLabel = toggleLabel(selected),
                onClick = {
                    if (selecting) AppState.toggle(tabId, e.location)
                    else if (e.isDirectory) Workspace.navigate(tabId, e.location)
                    else Integration.open(context, tabId, e)
                },
                onLongClick = { AppState.toggle(tabId, e.location) },
            )
            .semantics {
                this.selected = selected
                customActions = listOf(
                    CustomAccessibilityAction(toggleLabel(selected)) { AppState.toggle(tabId, e.location); true },
                    CustomAccessibilityAction("Details and actions") { AppState.dialog = DialogRequest.Details(e, tabId); true },
                )
            }
            .padding(start = 2.dp, end = 4.dp, top = 1.dp, bottom = 1.dp),
        verticalAlignment = Alignment.Top,
    ) {
        // Not a stop for TalkBack: the row says whether it is selected and has the same action.
        Checkbox(selected, onCheckedChange = { AppState.toggle(tabId, e.location) }, modifier = Modifier.size(28.dp).clearAndSetSemantics {},
            colors = CheckboxDefaults.colors(checkedColor = Fx.accent, uncheckedColor = Fx.border))
        // With list thumbnails on, the type-glyph column becomes a 36 dp thumbnail square.
        ListThumb(e, thumb = { entry, m -> EntryThumb(entry, thumbPx, m) },
            modifier = Modifier.padding(top = 2.dp, end = 6.dp).clearAndSetSemantics {})
        Column(Modifier.weight(1f).padding(top = 4.dp)) {
            Row {
                Text(visibleName(e.name) + if (e.isDirectory) "/" else "", color = nameColor, fontSize = 12.sp,
                    fontWeight = if (e.isDirectory) FontWeight.SemiBold else FontWeight.Normal, modifier = Modifier.weight(1f))
                if (Field.SIZE in s.fields && !e.isDirectory) {
                    Text(Format.size(e.size, s.sizeFormat), color = Fx.fg, fontSize = 11.sp, textAlign = TextAlign.End, modifier = Modifier.padding(start = 8.dp))
                }
            }
            val meta = metaText(e, s)
            if (meta.isNotEmpty()) Text(meta, color = Fx.muted, fontSize = 10.sp, lineHeight = 13.sp)
        }
        Box(Modifier.size(28.dp).clickable(role = Role.Button) { AppState.dialog = DialogRequest.Details(e, tabId) }
            .semantics { contentDescription = "Details and actions for ${visibleName(e.name)}" }, contentAlignment = Alignment.Center) {
            Text("⋮", color = Fx.muted, fontSize = 14.sp)
        }
    }
    Box(Modifier.fillMaxWidth().padding(start = 30.dp).size(width = 1.dp, height = 0.5.dp).background(Fx.rowLine))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SelectionBar(tabId: String, count: Int, items: () -> List<Entry>, dir: Location, containerParent: Location?, selectAll: () -> Unit) {
    val context = LocalContext.current
    var more by remember { mutableStateOf(false) }
    // Nothing happens when a refresh has just removed everything that was selected.
    fun act(use: (List<Entry>) -> Unit) { items().takeIf { it.isNotEmpty() }?.let(use) }
    fun run(action: DetailAction) = act { now ->
        val single = now.singleOrNull()
        when (action) {
            DetailAction.RENAME -> single?.let { AppState.dialog = DialogRequest.Rename(it, tabId) }
            DetailAction.SHA256 -> startFileJob("Checksum job") { Operations.checksum(now.map { it.location }, "SHA-256", tabId) }
            DetailAction.SHA512 -> startFileJob("Checksum job") { Operations.checksum(now.map { it.location }, "SHA-512", tabId) }
            DetailAction.CHMOD -> AppState.dialog = DialogRequest.Chmod(now, tabId)
            DetailAction.CHOWN -> AppState.dialog = DialogRequest.Chown(now, tabId)
            DetailAction.SYMLINK -> single?.let { AppState.dialog = DialogRequest.Link(it, false, tabId) }
            DetailAction.HARD_LINK -> single?.let { AppState.dialog = DialogRequest.Link(it, true, tabId) }
            DetailAction.SHARE -> Integration.share(context, now, tabId)
            else -> Unit // Not in [moreActions].
        }
    }
    Row(Modifier.fillMaxWidth().background(Fx.panel2).padding(horizontal = 6.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        // At a larger font the count keeps its line and the buttons wrap. At the normal size nothing moves.
        val large = LocalDensity.current.fontScale > 1f
        Text("$count selected", color = Fx.fg, fontSize = 11.sp, softWrap = !large, maxLines = if (large) 1 else Int.MAX_VALUE,
            modifier = if (large) Modifier else Modifier.weight(1f))
        FlowRow(if (large) Modifier.weight(1f) else Modifier, horizontalArrangement = Arrangement.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (dir is Location.Archive) {
                BarButton("Extract…") {
                    act { now ->
                        AppState.dialog = DialogRequest.Extract(Location.Archive(dir.container, ""), containerParent ?: Workspace.home,
                            now.map { (it.location as Location.Archive).path }, tabId)
                    }
                }
                BarButton("Copy") { act { AppState.dialog = DialogRequest.Transfer(it, false, tabId) } }
            } else {
                BarButton("Copy") { act { AppState.dialog = DialogRequest.Transfer(it, false, tabId) } }
                BarButton("Move") { act { AppState.dialog = DialogRequest.Transfer(it, true, tabId) } }
                BarButton("Delete", Fx.danger) { act { AppState.dialog = DialogRequest.Delete(it, tabId) } }
            }
            Box {
                BarButton("More") { more = true }
                DropdownMenu(more, onDismissRequest = { more = false }) {
                    fun item(label: String, action: () -> Unit) = @Composable { DropdownMenuItem(text = { Text(label) }, onClick = { more = false; action() }) }
                    val offered = remember { moreActions(dir, items()) }
                    offered.forEach { action ->
                        if (action == DetailAction.SHARE && dir !is Location.Archive)
                            item("Create archive…") { act { AppState.dialog = DialogRequest.Compress(it, dir, tabId) } }()
                        item(action.label) { run(action) }()
                    }
                    item("Select all", selectAll)()
                }
            }
        }
        Box(Modifier.size(28.dp).clickable { AppState.clearSelection(tabId) }.semantics { contentDescription = "Clear selection" }, contentAlignment = Alignment.Center) {
            Icon(Icons.Default.Close, null, tint = Fx.muted, modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
fun BarButton(label: String, color: Color = Fx.accent, enabled: Boolean = true, onClick: () -> Unit) {
    Text(label, color = if (enabled) color else Fx.muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(horizontal = 2.dp)
            .border(1.dp, if (enabled) color.copy(alpha = 0.6f) else Fx.border, androidx.compose.foundation.shape.RoundedCornerShape(5.dp))
            .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 8.dp, vertical = 4.dp))
}
