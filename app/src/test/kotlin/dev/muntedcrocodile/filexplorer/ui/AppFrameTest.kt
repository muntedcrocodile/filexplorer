// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.ConnectionStore
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.Remote
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppFrameTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun onlyATerminalWithTheKeyboardInALowWindowDropsTheBars() {
        assertTrue(lowTerminal(Page.TERMINAL, keyboard = true, 160.dp))
        assertFalse(lowTerminal(Page.TERMINAL, keyboard = false, 160.dp))
        assertFalse(lowTerminal(Page.EXPLORE, keyboard = true, 160.dp))
        assertFalse(lowTerminal(Page.TERMINAL, keyboard = true, 400.dp)) // A phone held upright.
        assertFalse(lowTerminal(Page.TERMINAL, keyboard = true, null))
    }

    @Test fun onlyATerminalOnItsSideIsLaidOutAheadOfTheKeyboard() {
        val side = IntSize(846, 411)
        assertTrue(laidOutAhead(Page.TERMINAL, covered = false, side))
        assertFalse(laidOutAhead(Page.TERMINAL, covered = false, IntSize(411, 846)))
        assertFalse(laidOutAhead(Page.TERMINAL, covered = true, side)) // The editor over it moves with the keyboard.
        for (page in Page.entries - Page.TERMINAL) assertFalse(laidOutAhead(page, covered = false, side))
    }

    @Test fun remoteTerminalGivesItsRealReason() {
        val store = ConnectionStore(folder.root, folder.root, null)
        Remote.init(store)
        fun reason(protocol: Protocol, id: String = "frame-$protocol", refused: Boolean = false): String? {
            val c = Connection(id, protocol, "Server", "host", username = "me", share = if (protocol == Protocol.SMB) "files" else "")
            store.save(c)
            if (refused) Remote.recordShell(id, false)
            val (dir, reason) = Integration.shellDirectory(Location.Remote(id, "/", c.address, c.fingerprint))
            assertNull(dir)
            return reason
        }
        assertEquals("SMB (Windows file share) connections have no terminal", reason(Protocol.SMB))
        assertEquals("WebDAV (HTTPS) connections have no terminal", reason(Protocol.WEBDAV))
        assertEquals("The server refused an interactive terminal for this account", reason(Protocol.SFTP, "frame-refused", refused = true))
        // An SSH connection that allows shells is only unavailable when its address changed.
        assertEquals("This connection has changed. Confirm its address first.", reason(Protocol.SFTP))
        assertEquals("This saved connection no longer exists", Integration.shellDirectory(Location.Remote("frame-gone", "/")).second)
    }

    @Test fun bottomBarSpeaksWhatOnlyColourShows() {
        assertEquals("Jobs 2", navDescription("Jobs 2", needsChoice = false, enabled = true, disabledReason = null))
        assertEquals("Jobs 2, needs your choice", navDescription("Jobs 2", needsChoice = true, enabled = true, disabledReason = null))
        // The reason is also passed while the terminal is available, and must stay silent then.
        assertEquals("Terminal", navDescription("Terminal", needsChoice = false, enabled = true, disabledReason = "why"))
        assertEquals("Terminal, unavailable: why", navDescription("Terminal", needsChoice = false, enabled = false, disabledReason = "why"))
    }

    @Test fun drawerRowsSpeakTheirStateWithoutGlyphs() {
        assertEquals("1. docs, /data/docs", tabDescription(1, "docs", "/data/docs", unavailable = false, shells = emptyList()))
        assertEquals("2. srv, me@host/srv, Unavailable, Shell exited",
            tabDescription(2, "srv", "me@host/srv", unavailable = true, shells = listOf("Shell exited")))
        assertEquals("1. docs, /data/docs, Shell here", tabDescription(1, "docs", "/data/docs", unavailable = false, shells = listOf("Shell in /data/docs")))
        assertEquals("1. docs, /data/docs, Shell in /data", tabDescription(1, "docs", "/data/docs", unavailable = false, shells = listOf("Shell in /data")))
        val ssh = shellLines(null, LiveShells(local = false, ssh = true))
        assertEquals(listOf("SSH shell running"), ssh) // Closing the tab ends it too.
        assertEquals("1. srv, me@host/srv, SSH shell running", tabDescription(1, "srv", "me@host/srv", unavailable = false, shells = ssh))
        assertEquals(listOf("Shell exited", "SSH shell running"), shellLines("Shell exited", LiveShells(local = false, ssh = true)))
        assertEquals(emptyList<String>(), shellLines(null, LiveShells(local = false, ssh = false)))
        assertNull(tabState(active = true, split = false))
        assertEquals("Shown beside the active tab", tabState(active = false, split = true))
        assertNull(tabState(active = false, split = false))
    }

    @Test fun panesAreNamedAfterTheirFolder() {
        assertEquals("Folder docs", folderPaneTitle(Location.Local("/data/docs")))
        assertEquals("Folder /", folderPaneTitle(Location.Local("/")))
        assertEquals("File a.txt", overlayPaneTitle(Overlay.Editor(Location.Local("/data/a.txt"))))
    }

    @Test fun messagesLeaveSpaceForTheBarsBelowThem() {
        assertEquals(48.dp, messageLift(60.dp, 0.dp))
        assertEquals(48.dp, messageLift(0.dp, 0.dp))
        assertEquals(72.dp, messageLift(60.dp, 24.dp))
        // With a line above the bar, and two rows of buttons at a large font size.
        assertEquals(212.dp, messageLift(108.dp, 116.dp))
    }

    @Test fun bottomBarLabelsShrinkOnlyForLargerFonts() {
        assertNull(navLabelAutoSize(0.85f))
        assertNull(navLabelAutoSize(1f))
        assertNotNull(navLabelAutoSize(1.3f))
    }

    @Test fun rejectedShellNamesTheLocation() {
        assertEquals("The shell did not change to \"/data/a\".", shellStayedMessage("/data/a"))
        assertEquals("The shell did not change to \"/data/a\": permission denied.", shellStayedMessage("/data/a", "/data/a: permission denied"))
        assertEquals("The shell did not change to \"/data/a\": Linux cannot see this folder.", shellStayedMessage("/data/a", "Linux cannot see this folder"))
    }

    @Test fun oneMessageNamesEveryEndedShell() {
        assertEquals("The shell in \"docs\" was ended because its connection changed.", endedShellsMessage(listOf("docs")))
        assertEquals("The shells in \"docs\", \"srv\" were ended because their connection changed.", endedShellsMessage(listOf("docs", "srv")))
    }
}
