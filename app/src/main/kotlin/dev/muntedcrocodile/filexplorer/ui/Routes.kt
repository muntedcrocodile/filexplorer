// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import org.json.JSONObject

/**
 * Only lightweight, non-credential routes. Never restore a pending approval or job action, nor a dialog
 * whose own action was [unsettled][DialogAction.unsettled]: in a new process it could not say what came of it, and would offer
 * to do again what may already be done.
 */
internal fun saveRoute(page: Page, overlay: Overlay?, open: DialogRequest?): String {
    val dialog = open?.takeUnless { actionOf(it).unsettled }
    val route = JSONObject().put("page", page.name)
    when (overlay) {
        is Overlay.Search -> route.put("search", overlay.root.toJson()).put("tab", overlay.tabId)
        else -> Unit
    }
    when (dialog) {
        is DialogRequest.Create -> route.put("create", dialog.dir.toJson()).put("owner", dialog.tabId)
        is DialogRequest.Rename -> route.put("rename", dialog.entry.location.toJson()).put("owner", dialog.tabId)
            .put("name", dialog.entry.name).put("type", dialog.entry.type.name)
        is DialogRequest.GoToPath -> route.put("go", dialog.tabId)
        is DialogRequest.Bookmark -> route.put("bookmark", dialog.location.toJson())
        else -> Unit
    }
    if (dialog != null) route.put("opening", openingId(dialog))
    return route.toString()
}

/** Settings was called View up to 0.2.1. */
private fun savedPage(name: String): Page =
    if (name == "VIEW") Page.SETTINGS else Page.entries.firstOrNull { it.name == name } ?: Page.EXPLORE

internal fun restoreRoute(saved: String) {
    val route = JSONObject(saved)
    AppState.page = savedPage(route.getString("page"))
    if (AppState.overlays.isEmpty()) {
        if (route.has("search")) AppState.push(Overlay.Search(Location.fromJson(route.getJSONObject("search")), route.getString("tab")))
        // For a time this was a screen with the places and bookmarks. They are in the tabs list of Explore now.
        if (route.has("places")) AppState.page = Page.EXPLORE
        // Up to 0.2.1 that screen also held storage access, which is in Settings now.
        if (route.has("locations")) AppState.openSettings(SettingsGroup.ACCESS)
    }
    if (AppState.dialog != null) return
    val dialog = when {
        route.has("create") -> DialogRequest.Create(Location.fromJson(route.getJSONObject("create")), route.getString("owner"))
        route.has("rename") -> DialogRequest.Rename(Entry(Location.fromJson(route.getJSONObject("rename")),
            route.getString("name"), EntryType.valueOf(route.getString("type"))), route.getString("owner"))
        route.has("go") -> DialogRequest.GoToPath(route.getString("go"))
        route.has("bookmark") -> DialogRequest.Bookmark(Location.fromJson(route.getJSONObject("bookmark")))
        else -> null
    } ?: return
    if (route.has("opening")) continueOpening(dialog, route.getString("opening"))
    AppState.dialog = dialog
}

internal enum class BackAction { DRAWER, DIALOG, OVERLAY, EXPLORE, SELECTION, HISTORY, EXIT }

internal fun backAction(drawer: Boolean, dialog: Boolean, overlay: Boolean, page: Page, selected: Boolean, history: Boolean) = when {
    drawer -> BackAction.DRAWER
    dialog -> BackAction.DIALOG
    overlay -> BackAction.OVERLAY
    page != Page.EXPLORE -> BackAction.EXPLORE
    selected -> BackAction.SELECTION
    history -> BackAction.HISTORY
    else -> BackAction.EXIT
}

/** Logical form of an absolute local path ("//", "." and ".." resolved without following links), or null. */
internal fun normalizeLocalPath(path: String): String? {
    if (!path.startsWith("/") || '\u0000' in path) return null
    val parts = ArrayDeque<String>()
    for (part in path.split('/')) when (part) {
        "", "." -> Unit
        ".." -> parts.removeLastOrNull()
        else -> parts.addLast(part)
    }
    return parts.joinToString("/", prefix = "/")
}
