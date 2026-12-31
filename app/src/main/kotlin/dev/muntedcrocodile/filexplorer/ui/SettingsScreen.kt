// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.muntedcrocodile.filexplorer.archive.ArchiveStaging
import dev.muntedcrocodile.filexplorer.editor.EditorSettings
import dev.muntedcrocodile.filexplorer.editor.Opener
import dev.muntedcrocodile.filexplorer.fs.DocumentFileSystem
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.terminal.KeySide
import dev.muntedcrocodile.filexplorer.terminal.KeySideSetting
import dev.muntedcrocodile.filexplorer.terminal.Linux
import dev.muntedcrocodile.filexplorer.terminal.ShellKind
import dev.muntedcrocodile.filexplorer.terminal.TerminalRegistry
import dev.muntedcrocodile.filexplorer.terminal.label
import dev.muntedcrocodile.filexplorer.thumbs.CacheClear
import dev.muntedcrocodile.filexplorer.thumbs.CacheUsage
import dev.muntedcrocodile.filexplorer.workspace.Field
import dev.muntedcrocodile.filexplorer.workspace.Format
import dev.muntedcrocodile.filexplorer.workspace.Grouping
import dev.muntedcrocodile.filexplorer.workspace.SizeFormat
import dev.muntedcrocodile.filexplorer.workspace.SortKey
import dev.muntedcrocodile.filexplorer.workspace.Strftime
import dev.muntedcrocodile.filexplorer.workspace.ViewSettings
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** All settings, in groups that open and close. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SettingsScreen(pickTree: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    var open by rememberSaveable(stateSaver = openGroupsSaver) { mutableStateOf(groupsOpenAtStart) }
    // Outside the list, which forgets what was typed in an item once the item is off the screen.
    val contents = rememberSaveableStateHolder()
    val access = rememberStorageAccess()
    val cache = remember { CacheSizes(context.applicationContext, scope) }
    var revoking by rememberSaveable { mutableStateOf<Uri?>(null) }
    revoking?.let { tree -> RevokeDialog(tree) { revoking = null } }

    val cacheOpen = SettingsGroup.CACHE in open
    LaunchedEffect(cacheOpen) { if (cacheOpen) cache.read() }

    val target = AppState.settingsTarget
    LaunchedEffect(target) {
        if (target == null) return@LaunchedEffect
        open = openedByLink(open, target)
        list.laidOut { settingsItems(open) }
        list.scrollToItem(headingIndex(target, open))
        AppState.settingsTarget = null
    }

    fun toggle(group: SettingsGroup) {
        val index = headingIndex(group, open)
        if (group in open) {
            open = open - group
            // Its heading may only have been in view because it was pinned.
            if (list.firstVisibleItemIndex >= index) list.requestScrollToItem(index)
        } else {
            open = open + group
            scope.launch {
                list.laidOut { settingsItems(open) }
                val shown = list.layoutInfo.visibleItemsInfo
                val heading = shown.firstOrNull { it.key == group.name } ?: return@launch
                val content = shown.firstOrNull { it.key == contentKey(group) }
                list.animateScrollBy(scrollToShow(heading.offset, content?.let { it.offset + it.size }, list.layoutInfo.viewportEndOffset).toFloat())
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(Fx.bg)) {
        val pinned = pinHeadings(maxHeight, LocalDensity.current.fontScale)
        var headingHeight by remember { mutableFloatStateOf(0f) }
        val usual = LocalBringIntoViewSpec.current
        // A control that a keyboard reaches must not come to rest under the pinned heading.
        val belowHeading = remember(pinned) {
            object : BringIntoViewSpec {
                override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
                    val top = if (pinned) headingHeight else 0f
                    return super.calculateScrollDistance(offset - top, size, containerSize - top)
                }
            }
        }
        CompositionLocalProvider(LocalBringIntoViewSpec provides belowHeading) {
            LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 24.dp)) {
                item(key = "title") {
                    Text("Settings", color = Fx.fg, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.fillMaxWidth().background(Fx.panel).padding(horizontal = 10.dp, vertical = 8.dp).semantics { heading() })
                }
                SettingsGroup.entries.forEach { group ->
                    val isOpen = group in open
                    val heading = @Composable {
                        GroupHeading(group.title, if (group == SettingsGroup.ACCESS) accessSummary(access.allFiles, access.trees?.size) else group.about,
                            isOpen, Modifier.onSizeChanged { if (isOpen) headingHeight = it.height.toFloat() }) { toggle(group) }
                    }
                    if (pinned) stickyHeader(key = group.name) { heading() } else item(key = group.name) { heading() }
                    if (isOpen) item(key = contentKey(group)) {
                        CompositionLocalProvider(LocalBringIntoViewSpec provides usual) {
                            contents.SaveableStateProvider(group.name) {
                                Column(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, top = 4.dp, bottom = 12.dp)) {
                                    when (group) {
                                        SettingsGroup.VIEW -> ViewGroup()
                                        SettingsGroup.EDITOR -> EditorGroup(scope)
                                        SettingsGroup.TERMINAL -> TerminalGroup()
                                        SettingsGroup.COPY_AND_MOVE -> CopyAndMoveGroup()
                                        SettingsGroup.CACHE -> CacheGroup(cache)
                                        SettingsGroup.REMOTE -> LocationRow("Connections (SFTP, SMB, WebDAV)…", "Manage saved servers") {
                                            AppState.push(Overlay.Connections())
                                        }
                                        SettingsGroup.ABOUT -> BarButton("About & licences") { AppState.push(Overlay.About) }
                                        SettingsGroup.ACCESS -> AccessGroup(access, pickTree) { revoking = it }
                                    }
                                }
                            }
                        }
                        HorizontalDivider(color = Fx.border)
                    }
                }
            }
        }
    }
}

private fun contentKey(group: SettingsGroup) = "${group.name}/content"

/** Returns once the list shows as many items as [items] says, which is after a group opened or closed. */
private suspend fun LazyListState.laidOut(items: () -> Int) { snapshotFlow { layoutInfo.totalItemsCount == items() }.first { it } }

@Composable
private fun GroupHeading(title: String, about: String, open: Boolean, modifier: Modifier, toggle: () -> Unit) {
    Column(modifier.fillMaxWidth().background(Fx.panel2)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClickLabel = if (open) "Close" else "Open", onClick = toggle)
            .semantics { heading(); stateDescription = if (open) "Open" else "Closed" }
            .padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, color = Fx.fg, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                if (!open) Text(about, color = Fx.muted, fontSize = 9.sp)
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Fx.muted,
                modifier = Modifier.padding(start = 8.dp).size(20.dp).rotate(if (open) 90f else 0f))
        }
        if (!open) HorizontalDivider(color = Fx.border)
    }
}

// ---------------------------------------------------------------- View

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ViewGroup() {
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
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(tabOnly, role = Role.Switch) { tabOnly = it },
        verticalAlignment = Alignment.CenterVertically) {
        Switch(tabOnly, null, colors = SwitchDefaults.colors(checkedTrackColor = Fx.accent))
        Spacer(Modifier.width(8.dp))
        Text(if (tabOnly) "Editing this tab only (${visibleName(tab?.location?.name ?: "")})" else "Editing defaults for all tabs", fontSize = 11.sp)
    }

    SectionTitle("Sizes")
    Column(Modifier.selectableGroup()) {
        SizeFormat.entries.forEach { f ->
            ChoiceRow("${f.label} — e.g. ${Format.size(1_500_000, f)}", current.sizeFormat == f) { apply(current.copy(sizeFormat = f)) }
        }
    }

    SectionTitle("Time")
    FlowRow(Modifier.selectableGroup()) {
        ChoiceRow("Local time", !current.utc) { apply(current.copy(utc = false)) }
        ChoiceRow("UTC", current.utc) { apply(current.copy(utc = true)) }
    }
    OutlinedTextField(format, { format = it }, singleLine = true, label = { Text("strftime format") }, isError = formatError != null,
        supportingText = { Text(formatError ?: "Sample: " + Strftime.format(System.currentTimeMillis(), format, current.utc), fontSize = 10.sp) },
        modifier = Modifier.fillMaxWidth())
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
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
    Column(Modifier.selectableGroup()) {
        Grouping.entries.forEach { g -> ChoiceRow(g.label, current.grouping == g) { apply(current.copy(grouping = g)) } }
    }

    SectionTitle("Listing")
    CheckRow("Show hidden entries (names starting with .)", current.showHidden) { apply(current.copy(showHidden = it)) }
    Text("Fields on each row (name and address are always shown)", color = Fx.muted, fontSize = 10.sp)
    FlowRow {
        Field.entries.forEach { f ->
            CheckRow(f.label, f in current.fields) { on ->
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
    if (tab != null && !tab.overrides.isEmpty) FlowRow(Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("This tab overrides the defaults.", color = Fx.warn, fontSize = 10.sp)
        BarButton("Reset tab to defaults") { Workspace.resetOverrides(tab.id); tabOnly = false }
    }
}

// ---------------------------------------------------------------- Editor

@Composable
private fun EditorGroup(scope: CoroutineScope) {
    val context = LocalContext.current
    var limitMiB by rememberSaveable { mutableStateOf<String?>(null) }
    var smallLimitKiB by rememberSaveable { mutableStateOf<Long?>(null) }
    LaunchedEffect(Unit) {
        if (limitMiB == null) {
            val bytes = withContext(Dispatchers.IO) { EditorSettings.editLimit(context) }
            if (bytes < (1L shl 20)) smallLimitKiB = bytes shr 10
            limitMiB = if (smallLimitKiB == null) (bytes shr 20).toString() else ""
        }
    }
    val problem = editLimitProblem(limitMiB.orEmpty())
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(limitMiB.orEmpty(), { limitMiB = it.filter(Char::isDigit) }, enabled = limitMiB != null, singleLine = true,
            label = { Text("Edit limit (MiB, up to $maxEditLimitMiB)") }, isError = problem != null,
            supportingText = problem?.let { { Text(it, fontSize = 10.sp) } }, modifier = Modifier.weight(1f))
        val limit = limitMiB?.toLongOrNull()
        BarButton("Apply", enabled = limit != null && problem == null) {
            if (limit != null) scope.launch {
                limitMiB = withContext(Dispatchers.IO) {
                    EditorSettings.setEditLimit(context, limit shl 20)
                    (EditorSettings.editLimit(context) shr 20).toString()
                }
                smallLimitKiB = null
            }
        }
    }
    Text(smallLimitKiB?.let { "Current limit is $it KiB. Enter at least 1 MiB to change it." }
        ?: "Larger text files open read-only. Smaller files may also open read-only if memory is limited.",
        color = Fx.muted, fontSize = 10.sp)
    LocationRow("Recovery drafts…", "Unsaved edits kept by the editor") { AppState.push(Overlay.Drafts) }
}

// ---------------------------------------------------------------- Terminal

@Composable
private fun TerminalGroup() {
    val context = LocalContext.current
    var side by remember { mutableStateOf(KeySideSetting.get(context)) }
    SectionTitle("Keys beside the terminal")
    FlowRow(Modifier.selectableGroup()) {
        KeySide.entries.forEach { ChoiceRow(it.label, side == it) { side = it; KeySideSetting.set(context, it) } }
    }
    Text("With the phone on its side and the keyboard open.", color = Fx.muted, fontSize = 10.sp)
}

// ---------------------------------------------------------------- Copy and move

@Composable
private fun CopyAndMoveGroup() {
    val transfer = Workspace.state.collectAsState().value.transfer
    CheckRow("Keep modification times where supported", transfer.keepTimes, Modifier.fillMaxWidth()) { on -> Workspace.changeTransfer { it.copy(keepTimes = on) } }
    CheckRow("Keep permissions where possible", transfer.keepPermissions, Modifier.fillMaxWidth()) { on -> Workspace.changeTransfer { it.copy(keepPermissions = on) } }
    CheckRow("Verify copies by SHA-256 read-back", transfer.verify, Modifier.fillMaxWidth()) { on -> Workspace.changeTransfer { it.copy(verify = on) } }
    Text("A move always verifies what it copies.", color = Fx.muted, fontSize = 10.sp)
}

// ---------------------------------------------------------------- Cache

/** Held by the page, so that closing the group or scrolling past it does not stop a clearing half way. */
private class CacheSizes(private val context: Context, private val scope: CoroutineScope) {
    var shared by mutableStateOf<CacheUsage?>(null)
        private set
    var archives by mutableStateOf<Long?>(null)
        private set

    /** 0 if there is no Linux system. */
    var linux by mutableStateOf<Long?>(null)
        private set

    private suspend fun sharedUsage(clear: Boolean) = CacheClear.run(clear,
        clearStaging = { Opener.clearStagingCache(context) }, stagingSize = { Opener.stagingCacheSize(context) })

    suspend fun read() {
        shared = sharedUsage(false)
        archives = withContext(Dispatchers.IO) { ArchiveStaging.usedBytes() }
        linux = linuxSize()
    }

    private suspend fun linuxSize() = withContext(Dispatchers.IO) {
        try { Linux.files(context).size() } catch (_: IOException) { 0L } // a build without Linux
    }

    fun removeLinux(format: SizeFormat) = scope.launch {
        val before = linux ?: 0
        linux = null
        AppState.show(withContext(Dispatchers.IO) {
            try {
                // One can have been opened in another window since the question.
                if (Linux.files(context).remove()) "Removed the Linux system and freed ${Format.size(before, format)}." else LINUX_IN_USE
            } catch (_: IOException) {
                "Couldn't remove all of the Linux system. Try again."
            }
        })
        linux = linuxSize()
    }

    fun clearShared(format: SizeFormat) = scope.launch {
        shared = null
        AppState.show(try {
            val before = sharedUsage(false)
            val after = sharedUsage(true)
            clearedMessage(before.staging + before.thumbnails, after.staging + after.thumbnails, after.staging, "protected for other apps", format)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            CLEAR_FAILED
        })
        shared = sharedUsage(false)
    }

    fun clearArchives(format: SizeFormat) = scope.launch {
        archives = null
        AppState.show(withContext(Dispatchers.IO) {
            try {
                val before = ArchiveStaging.usedBytes()
                ArchiveStaging.clear()
                val after = ArchiveStaging.usedBytes()
                clearedMessage(before, after, after, "needed", format)
            } catch (_: Exception) {
                CLEAR_FAILED
            }
        })
        archives = withContext(Dispatchers.IO) { ArchiveStaging.usedBytes() }
    }
}

private const val LINUX_IN_USE = "Close the Linux terminals first."

@Composable
private fun CacheGroup(sizes: CacheSizes) {
    var removing by remember { mutableStateOf(false) }
    val format = Workspace.state.collectAsState().value.defaults.sizeFormat
    fun size(bytes: Long?) = bytes?.let { Format.size(it, format) } ?: "Checking…"
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
        Column(Modifier.weight(1f)) {
            Text("Copies made for other apps: ${size(sizes.shared?.staging)}. Copies less than an hour old are kept.", fontSize = 11.sp)
            Text("Thumbnails: ${size(sizes.shared?.thumbnails)}", fontSize = 11.sp)
        }
        BarButton("Clear cache", enabled = sizes.shared != null) { sizes.clearShared(format) }
    }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
        Text("Archive copies for browsing and jobs: ${size(sizes.archives)}. Copies in use are removed once they are closed. " +
            "Copies that unfinished jobs need are kept.", fontSize = 11.sp, modifier = Modifier.weight(1f))
        BarButton("Clear", enabled = sizes.archives != null) { sizes.clearArchives(format) }
    }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
        Text("Linux system of the terminal, with the programs installed in it: ${size(sizes.linux)}", fontSize = 11.sp, modifier = Modifier.weight(1f))
        BarButton("Remove", Fx.danger, enabled = (sizes.linux ?: 0) > 0) {
            if (TerminalRegistry.inUse(ShellKind.LINUX)) AppState.show(LINUX_IN_USE) else removing = true
        }
    }
    if (removing) ConfirmDialog(removeLinuxQuestion(size(sizes.linux)), { removing = false }) { sizes.removeLinux(format) }
}

// ---------------------------------------------------------------- Storage access

/** [trees] is null until the granted folders were read. */
private class StorageAccess(val allFiles: Boolean, val trees: List<Uri>?)

/** Read again whenever the app comes back, because Android's settings can change both, and after a grant or a revocation. */
@Composable
private fun rememberStorageAccess(): StorageAccess {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) refresh++ }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val changes by Permissions.changes.collectAsState()
    LaunchedEffect(refresh, changes) {
        withContext(Dispatchers.IO) { runCatching { Permissions.grantedTrees(context) } }
            .onSuccess { Permissions.trees.value = it }
            .onFailure { AppState.show("Could not read persisted folder permissions") }
    }
    val trees by Permissions.trees.collectAsState()
    val allFiles = remember(refresh) { Permissions.hasAllFiles() }
    return StorageAccess(allFiles, trees)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccessGroup(access: StorageAccess, pickTree: (String) -> Unit, revoke: (Uri) -> Unit) {
    val context = LocalContext.current
    val tabId = Workspace.state.collectAsState().value.activeTab?.id ?: return
    Text(if (access.allFiles) "All-files access: granted. Android still hides other apps' private data and some system folders; on GrapheneOS, Storage Scopes can also limit what is visible."
        else "All-files access: not granted. Shared storage will only show what Android allows without it.",
        color = if (access.allFiles) Fx.fg else Fx.warn, fontSize = 11.sp)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(vertical = 4.dp)) {
        BarButton(if (access.allFiles) "Manage all-files access" else "Grant all-files access") { Permissions.requestAllFiles(context) }
        BarButton("Add document folder…") { pickTree(tabId) }
    }
    SectionTitle("Document folders you granted")
    if (access.trees?.isEmpty() == true) Text("None. Use \"Add document folder…\" to grant a folder from any storage provider.", color = Fx.muted, fontSize = 10.sp)
    access.trees?.forEach { uri ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                LocationRow(Uri.decode(uri.lastPathSegment ?: uri.toString()), uri.toString()) {
                    Workspace.navigate(tabId, DocumentFileSystem.rootOf(uri))
                    AppState.leaveSettings()
                }
            }
            BarButton("Revoke", Fx.danger) { revoke(uri) }
        }
    }
}
