// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer

import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.ui.AppState
import dev.muntedcrocodile.filexplorer.ui.Overlay
import dev.muntedcrocodile.filexplorer.ui.Page
import dev.muntedcrocodile.filexplorer.workspace.Tab
import dev.muntedcrocodile.filexplorer.workspace.WorkspaceState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ShowPageTest {
    @After fun reset() {
        AppState.overlays.clear()
        AppState.page = Page.EXPLORE
        AppState.toast = null
    }

    @Test fun overlaysThatHoldNothingCloseSoThePageIsInFront() {
        for (overlay in listOf(Overlay.Locations("t"), Overlay.About)) {
            AppState.push(overlay)
            showPage(Page.JOBS)
            assertTrue(AppState.overlays.isEmpty())
            assertEquals(Page.JOBS, AppState.page)
            assertNull(AppState.toast)
        }
    }

    @Test fun overlaysWithTypedTextOrASearchStayOpen() {
        val messages = mapOf(
            Overlay.Editor(Location.Local("/note.txt"), "t") to "Close the editor to see Jobs.",
            Overlay.Drafts to "Close \"Unsaved changes\" to see Jobs.",
            Overlay.Search(Location.Local("/"), "t") to "Close Search to see Jobs.",
            Overlay.Connections to "Close Connections to see Jobs.",
        )
        for ((overlay, message) in messages) {
            AppState.overlays.clear()
            AppState.push(overlay)
            showPage(Page.JOBS)
            // The same object: a search runs in its overlay.
            assertSame(overlay, AppState.overlays.single())
            assertEquals(Page.JOBS, AppState.page)
            assertEquals(message, AppState.toast)
        }
    }

    @Test fun theMessageNamesEverythingInFrontOfThePage() {
        val search = Overlay.Search(Location.Local("/"), "t")
        val editor = Overlay.Editor(Location.Local("/note.txt"), "t")
        listOf(Overlay.Locations("t"), search, editor).forEach(AppState::push)
        showPage(Page.TERMINAL)
        assertEquals(listOf(search, editor), AppState.overlays.toList())
        assertEquals("Close the editor and Search to see Terminal.", AppState.toast)
    }

    @Test fun aTerminalTapChangesNothingBehindAScreenThatStaysOpen() {
        val activated = mutableListOf<String>()
        val screens = listOf(Overlay.Connections, Overlay.Search(Location.Local("/"), "t"), Overlay.Drafts,
            Overlay.Editor(Location.Local("/note.txt"), "t"))
        for (overlay in screens) {
            AppState.overlays.clear()
            AppState.push(overlay)
            showShell({ activated += it }) { home }
            assertSame(overlay, AppState.overlays.single())
            assertEquals(Page.EXPLORE, AppState.page)
        }
        assertEquals(emptyList<String>(), activated)
    }

    @Test fun aTerminalTapShowsTheTabThatHasAShell() {
        val activated = mutableListOf<String>()
        showShell({ activated += it }) { null }
        assertEquals(Page.EXPLORE, AppState.page)
        AppState.push(Overlay.Locations("t"))
        showShell({ activated += it }) { home }
        assertEquals(listOf("home"), activated)
        assertEquals(Page.TERMINAL, AppState.page)
        assertTrue(AppState.overlays.isEmpty())
    }

    private val home = Tab("home", Location.Local("/home"))
    private val other = Tab("other", Location.Local("/other"))
    private val server = Tab("server", Location.Remote("c", "/", fingerprint = "f"))
    private val document = Tab("document", Location.Document("content://tree", "id"))
    private val local = TabShells(local = true)
    private val ssh = TabShells(ssh = "c" to "f")

    private fun shell(active: Tab, vararg shells: Pair<Tab, TabShells>, sshAvailable: Boolean = true): String? {
        val byTab = shells.associate { (tab, held) -> tab.id to held }
        return tabWithShell(WorkspaceState(listOf(server, document, home, other), active.id), { sshAvailable }) {
            byTab[it] ?: TabShells()
        }?.id
    }

    @Test fun theActiveTabIsKeptWhenItShowsItsShell() {
        assertEquals("other", shell(other, home to local, other to local))
        assertEquals("server", shell(server, home to local, server to ssh))
    }

    @Test fun anotherTabWithAShellIsShownInsteadOfStartingOne() {
        for (active in listOf(server, document, other)) assertEquals("home", shell(active, home to local))
        assertEquals("server", shell(home, server to ssh))
        // The notification counts local shells, so one of those is shown first.
        assertEquals("home", shell(other, server to ssh, home to local))
    }

    @Test fun noTabIsShownWhenThePageWouldStartAShell() {
        assertNull(shell(home))
        // The page follows the tab's location, not the shells it holds.
        assertNull(shell(server, server to local))
        assertNull(shell(home, home to ssh))
        assertNull(shell(document, document to local))
        assertNull(shell(server, server to TabShells(ssh = "c" to "changed")))
        assertNull(shell(server, server to TabShells(ssh = "old" to "f")))
        assertNull(shell(server, server to ssh, sshAvailable = false))
        assertNull(tabWithShell(WorkspaceState(), { true }) { local })
    }
}
