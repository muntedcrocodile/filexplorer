// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.Location

enum class Page(val label: String) { EXPLORE("Explore"), TERMINAL("Terminal"), JOBS("Jobs"), VIEW("View") }

/** Full-screen views stacked above the workspace. */
sealed interface Overlay {
    /** [tabId] scopes archive passwords and staged copies for members opened from that tab. */
    data class Editor(val location: Location, val tabId: String? = null) : Overlay
    data class Search(val root: Location, val tabId: String) : Overlay
    data object Connections : Overlay
    data object Drafts : Overlay
    data object Locations : Overlay
    data object About : Overlay
}

/** Dialogs opened from the explorer. */
sealed interface DialogRequest {
    data class Details(val entry: Entry, val tabId: String) : DialogRequest
    data class Create(val dir: Location, val tabId: String) : DialogRequest
    data class Rename(val entry: Entry, val tabId: String) : DialogRequest
    data class Delete(val items: List<Entry>, val tabId: String) : DialogRequest
    data class Transfer(val items: List<Entry>, val move: Boolean, val tabId: String) : DialogRequest
    data class Chmod(val items: List<Entry>, val tabId: String) : DialogRequest
    data class Chown(val items: List<Entry>, val tabId: String) : DialogRequest
    data class Link(val target: Entry, val hard: Boolean, val tabId: String) : DialogRequest
    data class GoToPath(val tabId: String) : DialogRequest
    data class Bookmark(val location: Location) : DialogRequest
    data class Compress(val items: List<Entry>, val dir: Location, val tabId: String) : DialogRequest
    data class Extract(val archive: Location, val dir: Location, val members: List<String>? = null) : DialogRequest
    data class ArchiveCopy(val request: dev.muntedcrocodile.filexplorer.archive.ArchiveStaging.Request, val tabId: String, val target: Location) : DialogRequest
    data class ArchivePassword(val container: Location, val wrong: Boolean, val tabId: String) : DialogRequest
    data class Message(val title: String, val text: String) : DialogRequest
}

/** UI-only state (process-wide so it survives configuration changes). */
object AppState {
    var page by mutableStateOf(Page.EXPLORE)
    val overlays = mutableStateListOf<Overlay>()
    var dialog by mutableStateOf<DialogRequest?>(null)
    /** Selected entries per tab. */
    val selection = mutableStateMapOf<String, Set<Location>>()
    var toast by mutableStateOf<String?>(null)

    fun push(o: Overlay) { overlays.add(o) }
    fun pop() { if (overlays.isNotEmpty()) overlays.removeAt(overlays.size - 1) }
    fun show(message: String) { toast = message }

    fun selected(tabId: String): Set<Location> = selection[tabId] ?: emptySet()
    fun toggle(tabId: String, location: Location) {
        val s = selected(tabId)
        selection[tabId] = if (location in s) s - location else s + location
    }
    fun clearSelection(tabId: String) { selection.remove(tabId) }
}
