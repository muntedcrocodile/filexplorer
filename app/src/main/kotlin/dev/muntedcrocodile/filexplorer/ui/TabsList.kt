// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.ui.grid.stableKey
import dev.muntedcrocodile.filexplorer.workspace.Bookmark
import dev.muntedcrocodile.filexplorer.workspace.Tab

/** The two headings of the tabs list that open and close. */
internal enum class FolderSection(val title: String) { PLACES("Places"), BOOKMARKS("Bookmarks") }

/** [number] is the tab's position among all tabs, from 1. */
internal data class ListedTab(val tab: Tab, val number: Int)

/** A place, or a bookmark if [bookmark] is set. */
internal data class ListedFolder(
    val name: String,
    val location: Location,
    val section: FolderSection,
    val bookmark: Bookmark?,
    /** Every tab at [location], also when [listedUnder] says that an earlier entry shows them. */
    val tabs: List<ListedTab>,
    /** The section of an earlier entry with the same location, which has the tabs below it. Null when they are below this one. */
    val listedUnder: FolderSection?,
) {
    val listsItsTabs get() = listedUnder == null
    /** Only a list of several tabs can be closed: a tap on an entry with one tab goes to that tab. */
    val closable get() = listsItsTabs && tabs.size > 1
}

internal data class TabsList(val places: List<ListedFolder>, val bookmarks: List<ListedFolder>, val others: List<ListedTab>) {
    fun folders(section: FolderSection) = if (section == FolderSection.PLACES) places else bookmarks
}

/** Every tab is listed once: under the first place, else the first bookmark, with exactly its location, else under Tabs. */
internal fun tabsList(places: List<Pair<String, Location>>, bookmarks: List<Bookmark>, tabs: List<Tab>): TabsList {
    val at = tabs.mapIndexed { i, tab -> ListedTab(tab, i + 1) }.groupBy { it.tab.location }
    val taken = mutableMapOf<Location, FolderSection>()
    fun folder(name: String, location: Location, section: FolderSection, bookmark: Bookmark?) =
        ListedFolder(name, location, section, bookmark, at[location].orEmpty(), taken.putIfAbsent(location, section))
    val placed = places.map { (name, location) -> folder(name, location, FolderSection.PLACES, null) }
    val marked = bookmarks.map { folder(it.name, it.location, FolderSection.BOOKMARKS, it) }
    return TabsList(placed, marked, at.filterKeys { it !in taken }.values.flatten().sortedBy { it.number })
}

/** What the drawer shows from top to bottom. [key] stays the same while an entry moves. */
internal sealed interface TabsRow {
    val key: String

    /** [hidden] tabs are below it while it is closed. */
    data class Heading(val section: FolderSection, val open: Boolean, val hidden: Int, val hidesActive: Boolean) : TabsRow {
        override val key get() = "heading:$section"
    }
    data object NoBookmarks : TabsRow { override val key get() = "no bookmarks" }
    data class Folder(val folder: ListedFolder, val open: Boolean, val hasActive: Boolean, override val key: String) : TabsRow
    /** [inFolder] when the entry above it already says where the tab is. */
    data class OpenTab(val listed: ListedTab, val inFolder: Boolean) : TabsRow { override val key get() = "tab:${listed.tab.id}" }
    data object TabsHeading : TabsRow { override val key get() = "heading:tabs" }
    data object NewTab : TabsRow { override val key get() = "new tab" }
}

internal fun tabsRows(list: TabsList, closedSections: Set<FolderSection>, closedFolders: Set<Location>, active: String?): List<TabsRow> = buildList {
    for (section in FolderSection.entries) {
        val folders = list.folders(section)
        val inside = folders.filter { it.listsItsTabs }.flatMap { it.tabs }
        val open = section !in closedSections
        add(TabsRow.Heading(section, open, if (open) 0 else inside.size, !open && inside.any { it.tab.id == active }))
        if (!open) continue
        if (section == FolderSection.BOOKMARKS && folders.isEmpty()) add(TabsRow.NoBookmarks)
        // Two bookmarks can have the same location, for example after "Use current connection…".
        val seen = mutableMapOf<Location, Int>()
        for (folder in folders) {
            val folderOpen = !(folder.closable && folder.location in closedFolders)
            val copy = seen.merge(folder.location, 1, Int::plus)
            add(TabsRow.Folder(folder, folderOpen, folder.tabs.any { it.tab.id == active }, "$section:$copy:${stableKey(folder.location)}"))
            if (folder.listsItsTabs && folderOpen) folder.tabs.forEach { add(TabsRow.OpenTab(it, inFolder = true)) }
        }
    }
    add(TabsRow.TabsHeading)
    list.others.forEach { add(TabsRow.OpenTab(it, inFolder = false)) }
    add(TabsRow.NewTab)
}

/** The row of the active tab, or of what hides it: its closed place or bookmark, or the closed heading above that. */
internal fun activeRow(rows: List<TabsRow>, active: String?): Int = rows.indexOfFirst { row ->
    when (row) {
        is TabsRow.OpenTab -> row.listed.tab.id == active
        is TabsRow.Folder -> row.hasActive && !row.open
        is TabsRow.Heading -> row.hidesActive
        else -> false
    }
}

internal sealed interface FolderTap {
    data object OpenTab : FolderTap
    data class GoTo(val tabId: String) : FolderTap
    data object ToggleList : FolderTap
    /** Its tabs are below an earlier entry, so the tap shows that one. */
    data object ShowList : FolderTap
}

/** The same entry with the tabs that are there now, or null when it is gone. */
internal fun TabsList.now(folder: ListedFolder): ListedFolder? =
    folders(folder.section).firstOrNull { it.location == folder.location && it.name == folder.name }

/**
 * Whether the list of tabs in [row] was already shown to the user, so that another tap on a bookmark of its place
 * closes it: it is open, and is [onScreen] or was [lastShown] by a tap, even if the user has scrolled back since.
 */
internal fun listShown(row: TabsRow.Folder?, onScreen: Boolean, lastShown: Location?): Boolean =
    row != null && row.open && (onScreen || row.folder.location == lastShown)

/** [listShown]: the tap closes the list that an earlier entry has, instead of showing it. */
internal fun tapOn(folder: ListedFolder, listShown: Boolean): FolderTap = when {
    folder.tabs.isEmpty() -> FolderTap.OpenTab
    folder.tabs.size == 1 -> FolderTap.GoTo(folder.tabs.single().tab.id)
    folder.listsItsTabs || listShown -> FolderTap.ToggleList
    else -> FolderTap.ShowList
}

/** The menu of a place or bookmark, in this order. */
internal enum class FolderAction(val label: String) {
    BESIDE("Show beside the active tab"), INFO("Info"), CONNECTION(ListingHelp.CONNECTION.label),
    REBIND("Use current connection…"), REMOVE("Remove bookmark"),
}

/** [outdated] when the server's saved connection still exists but no longer fits the bookmark. */
internal fun folderActions(bookmark: Boolean, server: Boolean, outdated: Boolean): List<FolderAction> = FolderAction.entries.filter {
    when (it) {
        FolderAction.BESIDE, FolderAction.INFO -> true
        FolderAction.CONNECTION -> server
        FolderAction.REBIND -> bookmark && server && outdated
        FolderAction.REMOVE -> bookmark
    }
}

/** Where to find the tabs of an entry that does not list them, or null. */
internal fun listedElsewhere(folder: ListedFolder): String? = when (folder.listedUnder?.takeIf { folder.tabs.isNotEmpty() }) {
    null -> null
    FolderSection.PLACES -> "Its tabs are under Places"
    FolderSection.BOOKMARKS -> "Its tabs are under an earlier bookmark"
}

/** On something closed: how many tabs it hides, with the mark of the active tab if that is one of them. */
internal fun hiddenTabs(tabs: Int, hasActive: Boolean): String = count(tabs, "tab") + if (hasActive) "  ●" else ""

private fun spokenTabs(tabs: Int, hasActive: Boolean): String? =
    if (tabs == 0) null else count(tabs, "tab") + if (hasActive) " with the active one" else ""

/** Spoken label of a heading, with the tabs it hides. */
internal fun headingDescription(row: TabsRow.Heading): String =
    listOfNotNull(row.section.title, spokenTabs(row.hidden, row.hidesActive)).joinToString(", ")

/** Spoken label of a place or bookmark, with what only its colour shows. */
internal fun folderDescription(folder: ListedFolder, address: String, unavailable: Boolean, hasActive: Boolean): String =
    listOfNotNull(visibleName(folder.name), visibleName(address), "Unavailable".takeIf { unavailable },
        spokenTabs(folder.tabs.size, hasActive),
        listedElsewhere(folder)).joinToString(", ")
