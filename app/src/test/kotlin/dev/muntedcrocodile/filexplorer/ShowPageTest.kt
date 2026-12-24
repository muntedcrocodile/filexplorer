// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer

import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.ui.AppState
import dev.muntedcrocodile.filexplorer.ui.Overlay
import dev.muntedcrocodile.filexplorer.ui.Page
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShowPageTest {
    @After fun reset() {
        AppState.overlays.clear()
        AppState.page = Page.EXPLORE
        AppState.toast = null
    }

    @Test fun ordinaryOverlaysCloseSoThePageIsInFront() {
        val root = Location.Local("/")
        for (overlay in listOf(Overlay.Search(root, "t"), Overlay.Locations("t"), Overlay.Drafts, Overlay.About)) {
            AppState.push(overlay)
            showPage(Page.JOBS)
            assertTrue(AppState.overlays.isEmpty())
            assertEquals(Page.JOBS, AppState.page)
            assertNull(AppState.toast)
        }
    }

    @Test fun theEditorStaysOpenWithThePageDirectlyBehindIt() {
        val editor = Overlay.Editor(Location.Local("/note.txt"), "t")
        AppState.push(Overlay.Search(Location.Local("/"), "t"))
        AppState.push(editor)
        showPage(Page.TERMINAL)
        assertEquals(listOf<Overlay>(editor), AppState.overlays.toList())
        assertEquals(Page.TERMINAL, AppState.page)
        assertEquals("Close the editor to see Terminal.", AppState.toast)
    }

    @Test fun aConnectionFormIsNotDiscarded() {
        AppState.push(Overlay.Connections)
        showPage(Page.JOBS)
        assertEquals(listOf<Overlay>(Overlay.Connections), AppState.overlays.toList())
        assertEquals("Close Connections to see Jobs.", AppState.toast)
    }
}
