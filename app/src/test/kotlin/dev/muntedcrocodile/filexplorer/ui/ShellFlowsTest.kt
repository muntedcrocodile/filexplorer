// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.workspace.DirState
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
        assertEquals(BackAction.OVERLAY, backAction(false, false, true, Page.SETTINGS, true, true))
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

    @Test fun revealAndPruneWaitForTheRefreshedListing() {
        val dir = Location.Local("/dir")
        val old = Entry(Location.Local("/dir/old"), "old", EntryType.FILE)
        val fresh = Entry(Location.Local("/dir/new.txt"), "new.txt", EntryType.FILE)
        val hidden = Entry(Location.Local("/dir/.h"), ".h", EntryType.FILE)
        val key = listOf(false)
        val before = DirState(dir, loading = false, entries = listOf(old))
        val after = DirState(dir, loading = false, entries = listOf(old, fresh, hidden))
        val stale = SortedListing("tab", before.contentId, key, listOf(old))
        val sorted = SortedListing("tab", after.contentId, key, listOf(fresh, old))
        // The refreshed listing is published but its sort has not landed: no decision yet.
        assertEquals(RevealDecision.Wait, revealDecision(after, stale, key, fresh.location))
        assertFalse(stale.currentFor(after, key))
        assertEquals(RevealDecision.Wait, revealDecision(after.copy(loading = true), sorted, key, fresh.location))
        assertEquals(RevealDecision.Wait, revealDecision(after, sorted, listOf(true), fresh.location))
        assertTrue(sorted.currentFor(after, key))
        assertEquals(RevealDecision.Show(0), revealDecision(after, sorted, key, fresh.location))
        assertEquals(RevealDecision.Hidden, revealDecision(after, sorted, key, hidden.location))
        assertEquals(RevealDecision.Missing, revealDecision(after, sorted, key, Location.Local("/dir/gone")))
        val failed = DirState(dir, loading = false, error = dev.muntedcrocodile.filexplorer.fs.FsException(
            dev.muntedcrocodile.filexplorer.fs.FsError.IO, "boom"))
        assertEquals(RevealDecision.Drop, revealDecision(failed, SortedListing("tab", failed.contentId, key, emptyList()), key, fresh.location))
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
            restoreRoute(saveRoute(Page.SETTINGS, Overlay.Search(Location.Local("/"), "peer"),
                DialogRequest.ArchivePassword(Location.Local("/sensitive"), false, "peer")))
            assertEquals(Page.SETTINGS, AppState.page)
            assertEquals(Overlay.Search(Location.Local("/"), "peer"), AppState.overlays.single())
            assertNull(AppState.dialog)
        } finally {
            AppState.overlays.clear()
            AppState.page = Page.EXPLORE
            AppState.dialog = null
        }
    }

    /** As 0.2.1 wrote them: `{"page":"VIEW"}`, with "locations" while that screen was open. */
    @Test fun routesSavedByEarlierVersionsOpenSettings() {
        try {
            restoreRoute("{\"page\":\"VIEW\"}")
            assertEquals(Page.SETTINGS, AppState.page)
            assertNull(AppState.settingsTarget)
            for (page in listOf("EXPLORE", "VIEW", "JOBS")) {
                AppState.settingsTarget = null
                restoreRoute("{\"page\":\"$page\",\"locations\":\"peer\"}")
                assertEquals(Page.SETTINGS, AppState.page)
                assertEquals(SettingsGroup.ACCESS, AppState.settingsTarget)
                assertTrue(AppState.overlays.isEmpty())
            }
            // The screen with only the places and bookmarks, which came after 0.2.1.
            restoreRoute("{\"page\":\"SETTINGS\",\"places\":\"peer\"}")
            assertEquals(Page.EXPLORE, AppState.page)
            assertTrue(AppState.overlays.isEmpty())
            restoreRoute("{\"page\":\"A_PAGE_THAT_IS_GONE\"}")
            assertEquals(Page.EXPLORE, AppState.page)
        } finally {
            AppState.overlays.clear()
            AppState.settingsTarget = null
            AppState.page = Page.EXPLORE
        }
    }
}
