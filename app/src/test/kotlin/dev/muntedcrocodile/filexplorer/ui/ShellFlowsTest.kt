// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.workspace.Tab
import dev.muntedcrocodile.filexplorer.workspace.WorkspaceState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class ShellFlowsTest {
    @Test fun overlappingConsentIsFifoAndCancellationUnblocksNext() = runBlocking {
        withTimeout(5000) {
            val first = async(start = CoroutineStart.UNDISPATCHED) { Consent.ask("one", null) }
            val middle = async(start = CoroutineStart.UNDISPATCHED) { Consent.ask("two", 128) }
            val last = async(start = CoroutineStart.UNDISPATCHED) { Consent.ask("three", 32) }
            assertEquals("one", Consent.pending.value?.name)
            middle.cancelAndJoin()
            Consent.pending.value!!.answer.complete(true)
            assertTrue(first.await())
            assertEquals("three", Consent.pending.value?.name)
            last.cancelAndJoin()
            assertNull(Consent.pending.value)
        }
    }

    @Test fun closingHostRejectsBothActiveAndQueuedConsent() = runBlocking {
        withTimeout(5000) {
            val first = async(start = CoroutineStart.UNDISPATCHED) { Consent.ask("one", null) }
            val next = async(start = CoroutineStart.UNDISPATCHED) { Consent.ask("two", 42) }
            Consent.dismissAll()
            assertFalse(first.await())
            assertFalse(next.await())
            assertNull(Consent.pending.value)
        }
    }

    @Test fun backAtRootExitsAndOnlyVisibleSelectionIsCleared() {
        fun action(page: Page, selected: Boolean = false, history: Boolean = false) =
            backAction(false, false, false, page, selected, history)
        assertEquals(BackAction.EXIT, action(Page.EXPLORE))
        assertEquals(BackAction.HISTORY, action(Page.EXPLORE, history = true))
        assertEquals(BackAction.SELECTION, action(Page.EXPLORE, selected = true, history = true))
        assertEquals(BackAction.EXPLORE, action(Page.JOBS, selected = true))
        assertEquals(BackAction.OVERLAY, backAction(false, false, true, Page.VIEW, true, true))
    }

    @Test fun splitDestinationIsRelativeToInitiator() {
        val tabs = listOf("a", "b", "c").map { Tab(it, Location.Local("/$it")) }
        val ws = WorkspaceState(tabs, active = "b", split = "c")
        assertEquals("Other pane" to tabs[1].location, transferDestinations(ws, "c").first())
        assertEquals("Other pane" to tabs[2].location, transferDestinations(ws, "b").first())
    }

    @Test fun hiddenOrMissingSelectionCannotEnableActions() {
        val shown = Entry(Location.Local("/dir/shown"), "shown", EntryType.FILE)
        val hidden = Location.Local("/dir/.hidden")
        assertTrue(effectiveSelection(listOf(shown), setOf(hidden)).isEmpty())
        assertEquals(listOf(shown), effectiveSelection(listOf(shown), setOf(hidden, shown.location)))
    }

    @Test fun goToPathIsNormalisedLogically() {
        assertEquals("/a/c", normalizeLocalPath("//a/./b/../c/"))
        assertEquals("/", normalizeLocalPath("/../.."))
        assertEquals("/", normalizeLocalPath("/"))
        assertNull(normalizeLocalPath("a/b"))
        assertNull(normalizeLocalPath("/a\u0000b"))
    }

    @Test fun grantsReleaseOnlyFlagsActuallyHeld() {
        assertEquals(1, grantFlags(true, false))
        assertEquals(3, grantFlags(true, true))
        assertEquals(2, grantFlags(false, true))
    }

    @Test fun restoreLightweightRoutesWithoutRestoringConsent() {
        val name = "résumé"
        val rename = DialogRequest.Rename(Entry(Location.Local("/$name"), name, EntryType.FILE), "peer")
        try {
            restoreRoute(saveRoute(Page.EXPLORE, null, rename))
            assertEquals(rename, AppState.dialog)
            AppState.dialog = null
            restoreRoute(saveRoute(Page.VIEW, Overlay.Locations("peer"),
                DialogRequest.ArchivePassword(Location.Local("/sensitive"), false, "peer")))
            assertEquals(Page.VIEW, AppState.page)
            assertEquals(Overlay.Locations("peer"), AppState.overlays.single())
            assertNull(AppState.dialog)
        } finally {
            AppState.overlays.clear()
            AppState.page = Page.EXPLORE
            AppState.dialog = null
        }
    }
}
