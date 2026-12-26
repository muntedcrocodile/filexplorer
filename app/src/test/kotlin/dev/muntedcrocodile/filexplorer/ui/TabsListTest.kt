// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.ConnectionStore
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.workspace.Bookmark
import dev.muntedcrocodile.filexplorer.workspace.Tab
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TabsListTest {
    @get:Rule val folder = TemporaryFolder()

    private val shared = Location.Local("/shared")
    private val downloads = Location.Local("/shared/Download")
    private val music = Location.Local("/shared/Music")
    private val server = Location.Remote("c", "/files", "sftp://host", "one")
    private val document = Location.Document("content://tree", "root:Docs")
    private val places = listOf("Shared storage" to shared, "Downloads" to downloads)

    private fun list(bookmarks: List<Bookmark>, vararg tabs: Pair<String, Location>) =
        tabsList(places, bookmarks, tabs.map { (id, at) -> Tab(id, at) })
    private fun ids(tabs: List<ListedTab>) = tabs.map { it.tab.id }
    private fun rows(list: TabsList, active: String?, sections: Set<FolderSection> = emptySet(), folders: Set<Location> = emptySet()) =
        tabsRows(list, sections, folders, active)
    private fun openTabs(rows: List<TabsRow>) = rows.filterIsInstance<TabsRow.OpenTab>().map { it.listed.tab.id }

    @Test fun eachTabIsUnderExactlyItsLocationAndKeepsItsNumber() {
        val list = list(listOf(Bookmark("Music", music)), "a" to music, "b" to downloads, "c" to Location.Local("/shared/Music/Live"),
            "d" to downloads, "e" to Location.Local("/"))
        assertEquals(listOf(emptyList(), listOf("b", "d")), list.places.map { ids(it.tabs) })
        assertEquals(listOf(2, 4), list.places[1].tabs.map { it.number })
        assertEquals(listOf("a"), ids(list.bookmarks.single().tabs))
        assertEquals(listOf("c", "e"), ids(list.others)) // A folder inside a bookmark is not that bookmark.
        assertEquals(listOf("b", "d", "a", "c", "e"), openTabs(rows(list, "a")))
    }

    @Test fun aBookmarkOfAPlaceLeavesItsTabsThere() {
        val list = list(listOf(Bookmark("DL", downloads)), "a" to downloads)
        val bookmark = list.bookmarks.single()
        assertEquals(FolderSection.PLACES, bookmark.listedUnder)
        assertEquals("Its tabs are under Places", listedElsewhere(bookmark))
        assertEquals(listOf("a"), openTabs(rows(list, "a")))
        assertNull(listedElsewhere(list(listOf(Bookmark("DL", downloads))).bookmarks.single()))
    }

    @Test fun equalBookmarksShowTheirTabsOnceAndHaveTheirOwnKeys() {
        val list = list(listOf(Bookmark("One", music), Bookmark("Two", music), Bookmark("One", music)), "a" to music, "b" to music)
        assertEquals(listOf(null, FolderSection.BOOKMARKS, FolderSection.BOOKMARKS), list.bookmarks.map { it.listedUnder })
        assertEquals("Its tabs are under an earlier bookmark", listedElsewhere(list.bookmarks[1]))
        val rows = rows(list, "a")
        assertEquals(listOf("a", "b"), openTabs(rows))
        assertEquals(rows.size, rows.map { it.key }.toSet().size)
    }

    @Test fun aTabMovesWhenItsFolderChanges() {
        val marks = listOf(Bookmark("Music", music))
        assertEquals(listOf("a"), ids(list(marks, "a" to shared).places[0].tabs))
        assertEquals(listOf("a"), ids(list(marks, "a" to music).bookmarks[0].tabs))
        assertEquals(listOf("a"), ids(list(marks, "a" to Location.Local("/tmp")).others))
    }

    @Test fun serversAndDocumentFoldersMatchOnlyTheSameIdentity() {
        val inside = Location.Archive(server, "dir")
        val marks = listOf(Bookmark("Server", server), Bookmark("Docs", document), Bookmark("Zip", inside))
        val list = list(marks, "same" to server.copy(), "changed" to server.copy(fingerprint = "two"), "path" to server.copy(path = "/"),
            "doc" to document.copy(), "other doc" to document.copy(treeUri = "content://other"), "zip" to inside.copy())
        assertEquals(listOf(listOf("same"), listOf("doc"), listOf("zip")), list.bookmarks.map { ids(it.tabs) })
        assertEquals(listOf("changed", "path", "other doc"), ids(list.others))
    }

    @Test fun closedHeadingsAndListsSayWhatTheyHide() {
        val list = list(listOf(Bookmark("DL", downloads), Bookmark("Music", music)), "a" to downloads, "b" to downloads, "c" to music, "d" to shared)
        val closed = rows(list, "a", FolderSection.entries.toSet())
        val (first, second) = closed.filterIsInstance<TabsRow.Heading>()
        assertEquals(3 to true, first.hidden to first.hidesActive)
        assertEquals(1 to false, second.hidden to second.hidesActive) // The bookmark of Downloads hides none.
        assertEquals(listOf(first, second, TabsRow.TabsHeading, TabsRow.NewTab), closed)

        // One tab cannot be hidden: a tap on its folder goes to it, so nothing would show it again.
        val lists = rows(list, "a", folders = setOf(downloads, music, shared))
        assertEquals(listOf("d", "c"), openTabs(lists))
        assertEquals(listOf(true, false, true, true), lists.filterIsInstance<TabsRow.Folder>().map { it.open })
    }

    @Test fun theListOpensAtTheActiveTabOrWhatHidesIt() {
        val list = list(listOf(Bookmark("DL", downloads)), "a" to downloads, "b" to downloads, "c" to music)
        fun shown(active: String?, sections: Set<FolderSection> = emptySet(), folders: Set<Location> = emptySet()) =
            rows(list, active, sections, folders).let { it.getOrNull(activeRow(it, active)) }
        assertEquals("tab:b", shown("b")?.key)
        assertEquals("tab:c", shown("c", FolderSection.entries.toSet())?.key)
        assertEquals("Downloads", (shown("b", folders = setOf(downloads)) as TabsRow.Folder).folder.name)
        assertEquals(FolderSection.PLACES, (shown("b", setOf(FolderSection.PLACES), setOf(downloads)) as TabsRow.Heading).section)
        assertNull(shown(null))
    }

    @Test fun aLongListHasEveryTabOnce() {
        val marks = (1..60).map { Bookmark("B$it", Location.Local("/b/$it")) }
        val tabs = (1..60).map { "t$it" to Location.Local(if (it % 2 == 0) "/b/$it" else "/t/$it") }
        val rows = rows(list(marks, *tabs.toTypedArray()), "t60")
        assertEquals(tabs.map { it.first }.toSet(), openTabs(rows).toSet())
        assertEquals(60, openTabs(rows).size)
        assertEquals(rows.size, rows.map { it.key }.toSet().size)
        assertEquals(TabsRow.NewTab, rows.last())
        assertTrue(rows[1 + places.size] is TabsRow.Heading)
    }

    @Test fun aTapDependsOnTheTabsThere() {
        val marks = listOf(Bookmark("DL", downloads), Bookmark("Music", music))
        val list = list(marks, "a" to downloads, "b" to downloads, "c" to music)
        assertEquals(listOf(FolderTap.OpenTab, FolderTap.ToggleList), list.places.map { tapOn(it, false) })
        assertEquals(listOf(FolderTap.ShowList, FolderTap.GoTo("c")), list.bookmarks.map { tapOn(it, false) })
    }

    @Test fun aSecondTapOnABookmarkOfAPlaceClosesTheListToo() {
        val bookmark = list(listOf(Bookmark("DL", downloads)), "a" to downloads, "b" to downloads).bookmarks.single()
        assertEquals(FolderTap.ShowList, tapOn(bookmark, listShown = false))
        assertEquals(FolderTap.ToggleList, tapOn(bookmark, listShown = true))
    }

    @Test fun aListShownByATapCountsAsShownAlsoAfterScrollingBack() {
        fun row(closed: Set<Location> = emptySet()) = rows(list(emptyList(), "a" to downloads, "b" to downloads), "a", folders = closed)
            .filterIsInstance<TabsRow.Folder>().single { it.folder.location == downloads }
        assertFalse(listShown(row(), onScreen = false, lastShown = null)) // The first tap still shows it.
        assertTrue(listShown(row(), onScreen = false, lastShown = downloads))
        assertTrue(listShown(row(), onScreen = true, lastShown = null))
        assertFalse(listShown(row(), onScreen = false, lastShown = music))
        assertFalse(listShown(row(closed = setOf(downloads)), onScreen = true, lastShown = downloads))
        assertFalse(listShown(null, onScreen = false, lastShown = downloads))
    }

    @Test fun aTapUsesTheTabsThatAreThereNow() {
        val marks = listOf(Bookmark("Music", music))
        val drawn = list(marks, "a" to music).bookmarks.single()
        assertEquals(FolderTap.OpenTab, tapOn(list(marks).now(drawn)!!, false))
        assertEquals(FolderTap.GoTo("b"), tapOn(list(marks, "b" to music).now(drawn)!!, false))
        assertNull(list(emptyList(), "a" to music).now(drawn))
    }

    @Test fun theMenuOffersOnlyWhatFits() {
        fun labels(bookmark: Boolean, server: Boolean, outdated: Boolean) = folderActions(bookmark, server, outdated).map { it.label }
        val always = listOf("Show beside the active tab", "Info")
        assertEquals(always, labels(bookmark = false, server = false, outdated = false))
        assertEquals(always + "Remove bookmark", labels(bookmark = true, server = false, outdated = false))
        // Also when the server is gone.
        assertEquals(always + "Connection settings…" + "Remove bookmark", labels(bookmark = true, server = true, outdated = false))
        assertEquals(always + "Connection settings…" + "Use current connection…" + "Remove bookmark", labels(bookmark = true, server = true, outdated = true))
    }

    @Test fun closedEntriesSayThatTheyHideTheActiveTab() {
        val list = list(emptyList(), "a" to downloads, "b" to downloads)
        fun heading(active: String?, vararg closed: FolderSection) = rows(list, active, closed.toSet()).first() as TabsRow.Heading
        assertEquals("Places, 2 tabs with the active one", headingDescription(heading("a", FolderSection.PLACES)))
        assertEquals("Places, 2 tabs", headingDescription(heading("other", FolderSection.PLACES)))
        assertEquals("Places", headingDescription(heading("a")))
        assertEquals("2 tabs  ●", hiddenTabs(2, hasActive = true))
        assertEquals("1 tab", hiddenTabs(1, hasActive = false))
    }

    @Test fun foldersSpeakWhatOnlyColourShows() {
        val list = list(listOf(Bookmark("DL", downloads)), "a" to downloads, "b" to downloads)
        assertEquals("Shared storage, /shared", folderDescription(list.places[0], "/shared", unavailable = false, hasActive = false))
        assertEquals("Downloads, /shared/Download, 2 tabs with the active one", folderDescription(list.places[1], "/shared/Download", unavailable = false, hasActive = true))
        assertEquals("DL, /shared/Download, Unavailable, 2 tabs, Its tabs are under Places",
            folderDescription(list.bookmarks[0], "/shared/Download", unavailable = true, hasActive = false))
    }

    @Test fun infoNeverAsksAServerThatIsNotTheSavedOne() {
        val store = ConnectionStore(folder.root, folder.root, null)
        Remote.init(store)
        val old = Connection("info", Protocol.SFTP, "Server", "old", username = "me")
        store.save(old.copy(host = "new"))
        for (location in listOf(Location.Remote("info", "/", old.address, old.fingerprint), Location.Remote("gone", "/"))) {
            val problem = runBlocking { runCatching { readFolderInfo(DialogRequest.FolderInfo("B", location, "t")) } }.exceptionOrNull()
            assertEquals(FsError.INVALID, (problem as FsException).error)
            assertEquals("Could not read this folder. Its saved connection has changed or was removed.", folderInfoProblem(problem))
        }
    }
}
