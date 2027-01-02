// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.CancelStatus
import dev.muntedcrocodile.filexplorer.jobs.JobManager
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.ops.PasteCheck
import dev.muntedcrocodile.filexplorer.remote.ConnectionForm
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import dev.muntedcrocodile.filexplorer.workspace.remoteOrigin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

enum class Page(val label: String) { EXPLORE("Explore"), TERMINAL("Terminal"), JOBS("Jobs"), SETTINGS("Settings") }

/** Full-screen views stacked above the workspace. */
sealed interface Overlay {
    /** [tabId] scopes archive passwords and staged copies for members opened from that tab. */
    data class Editor(val location: Location, val tabId: String? = null) : Overlay
    data class Search(val root: Location, val tabId: String) : Overlay { internal val session = AppState.searches.open(tabId) }
    /** With [edit], the settings of that saved connection, or the list if it is gone. */
    data class Connections(val edit: String? = null) : Overlay {
        internal val editing by lazy {
            val initial = edit?.let { Remote.store.get(it) }
            mutableStateOf(initial?.let { ConnectionForm(it, isNew = false, direct = true) })
        }
    }
    data object Drafts : Overlay
    data object About : Overlay
}

/** Dialogs opened from the explorer. */
sealed interface DialogRequest {
    data class Details(val entry: Entry, val tabId: String) : DialogRequest
    /** A place or bookmark, called [name] in the tabs list. An archive is read with the copy and password of [tabId]. */
    data class FolderInfo(val name: String, val location: Location, val tabId: String) : DialogRequest
    data class Create(val dir: Location, val tabId: String) : DialogRequest
    data class Rename(val entry: Entry, val tabId: String) : DialogRequest
    data class Delete(val items: List<Entry>, val tabId: String) : DialogRequest
    /** What was selected in [folder] when the list opened. Items stay in it after they are unticked. */
    data class Selection(val items: List<Entry>, val folder: Location, val tabId: String) : DialogRequest
    /** The items noted by Copy or Cut. */
    data object Waiting : DialogRequest
    data class PasteQuestion(val check: PasteCheck, val dest: Location) : DialogRequest
    data class Chmod(val items: List<Entry>, val tabId: String) : DialogRequest
    data class Chown(val items: List<Entry>, val tabId: String) : DialogRequest
    data class Link(val target: Entry, val hard: Boolean, val tabId: String) : DialogRequest
    data class GoToPath(val tabId: String) : DialogRequest
    data class Bookmark(val location: Location) : DialogRequest
    data class Compress(val items: List<Entry>, val dir: Location, val tabId: String) : DialogRequest
    data class Extract(val archive: Location, val dir: Location, val members: List<String>? = null, val tabId: String? = null) : DialogRequest
    data class ArchiveCopy(val request: dev.muntedcrocodile.filexplorer.archive.ArchiveStaging.Request, val tabId: String, val target: Location, val ticket: dev.muntedcrocodile.filexplorer.workspace.WorkspaceStore.Ticket) : DialogRequest
    /** [retry] repeats the member read that needed the password under [ticket]; null refreshes the tab's listing. */
    data class ArchivePassword(
        val container: Location, val wrong: Boolean, val tabId: String,
        val ticket: dev.muntedcrocodile.filexplorer.workspace.WorkspaceStore.Ticket? = null, val retry: (() -> Unit)? = null,
    ) : DialogRequest
    /** Resume for a paused [job] that has folders to check. */
    data class ResumeFolders(val job: JobSnapshot) : DialogRequest
    data class Message(val title: String, val text: String) : DialogRequest
}

/** UI-only state (process-wide so it survives configuration changes). */
object AppState {
    var page by mutableStateOf(Page.EXPLORE)
    /** Whether the menu with Android and Linux is open. */
    var shellMenu by mutableStateOf(false)
    val overlays = mutableStateListOf<Overlay>()
    var dialog by mutableStateOf<DialogRequest?>(null)
    /** Selected entries per tab. */
    val selection = mutableStateMapOf<String, Set<Location>>()
    var toast by mutableStateOf<String?>(null)
    /** Counts the messages that came while the same text was still shown. */
    internal var toastRepeats by mutableStateOf(0)
        private set
    /** What is closed in the tabs list. Everything starts open. */
    internal var closedSections by mutableStateOf(emptySet<FolderSection>())
    /** Places and bookmarks whose list of tabs is closed. */
    internal var closedFolders by mutableStateOf(emptySet<Location>())
    /** The two folders side by side, in their order on screen, see [paneOrder]. */
    internal var panes = emptyList<String>()
    /** The group that a link to Settings leads to, until the page has it open and in view. */
    internal var settingsTarget by mutableStateOf<SettingsGroup?>(null)

    internal fun openSettings(group: SettingsGroup) {
        settingsTarget = group
        page = Page.SETTINGS
    }

    /** Something in Settings opened a folder in the active tab, so Explore comes to the front. */
    internal fun leaveSettings() { if (page == Page.SETTINGS) page = Page.EXPLORE }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    internal val cancellations = mutableStateMapOf<String, StateFlow<CancelStatus>>()

    fun cancelJob(id: String) {
        if (id in cancellations) return
        val result = JobManager.cancel(id)
        cancellations[id] = result
        scope.launch {
            val outcome = result.first { it != CancelStatus.CANCELLING }
            cancellations.remove(id)
            if (outcome == CancelStatus.NOT_CANCELLED) show("Job was not cancelled. Check its status in Jobs.")
        }
    }

    fun push(o: Overlay) { overlays.add(o) }
    fun pop() {
        if (overlays.isEmpty()) return
        val search = overlays.removeAt(overlays.lastIndex) as? Overlay.Search ?: return
        if (Workspace.state.value.tab(search.tabId) != null) searches.keep(search.tabId, search.session) else search.session.close()
    }
    internal val searches = KeptSearches()
    /** Drops what was found on each connection that [changed]: those addresses may mean something else now. */
    internal fun forgetSearches(changed: (connectionId: String) -> Boolean) {
        val gone = { l: Location -> l.remoteOrigin()?.let { changed(it.connectionId) } == true }
        searches.forgetIf(gone)
        for (o in overlays) if (o is Overlay.Search && o.session.root?.let(gone) == true) o.session.close()
    }
    fun show(message: String) {
        if (toast == message) toastRepeats++
        toast = message
    }

    // Keep offsets only, never a LazyListState retaining a disposed pane or its entries.
    private val scroll = mutableMapOf<String, LinkedHashMap<Location, Pair<Int, Int>>>()
    fun restoreScroll(id: String, location: Location): LazyListState {
        val position = scroll[id]?.get(location)
        return LazyListState(position?.first ?: 0, position?.second ?: 0)
    }
    fun saveScroll(id: String, location: Location, state: LazyListState) {
        if (Workspace.state.value.tab(id) == null) return
        val positions = scroll.getOrPut(id) { linkedMapOf() }
        positions.remove(location)
        positions[location] = state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset
        if (positions.size > 50) positions.remove(positions.keys.first())
    }
    // Grid positions are kept apart from list ones: a grid index starts a row of four.
    private val gridScroll = dev.muntedcrocodile.filexplorer.ui.grid.ScrollMemory()
    fun restoreGridScroll(id: String, location: Location): LazyGridState =
        gridScroll.get(id, location).let { LazyGridState(it?.first ?: 0, it?.second ?: 0) }
    fun saveGridScroll(id: String, location: Location, state: LazyGridState) {
        if (Workspace.state.value.tab(id) == null) return
        gridScroll.put(id, location, state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset)
    }
    fun closed(id: String) {
        clearSelection(id)
        scroll.remove(id)
        gridScroll.forget(id)
        searches.forget(id)
    }

    fun selected(tabId: String): Set<Location> = selection[tabId] ?: emptySet()
    fun toggle(tabId: String, location: Location) {
        val s = selected(tabId)
        select(tabId, if (location in s) s - location else s + location)
    }
    /** What the user selects. A listing that changes the selection sets [selection] itself. */
    fun select(tabId: String, now: Set<Location>) {
        val before = selected(tabId)
        selection[tabId] = now
        if (activatesPane(Workspace.state.value, tabId, before, now)) Workspace.activate(tabId)
    }
    fun clearSelection(tabId: String) { selection.remove(tabId) }
}
