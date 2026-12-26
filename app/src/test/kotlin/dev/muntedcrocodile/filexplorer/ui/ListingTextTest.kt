// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.workspace.DirState
import dev.muntedcrocodile.filexplorer.workspace.ViewSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ListingTextTest {
    @Test fun afterGrantDidNotHelpTheBannerShowsTheWay() {
        assertFalse("Special app access" in accessOffText(asked = false))
        assertTrue("Apps → Special app access → All files access" in accessOffText(asked = true))
    }

    private val here = Location.Local("/dir")
    private val hidden = Entry(Location.Local("/dir/.h"), ".h", EntryType.FILE)
    private val file = Entry(Location.Local("/dir/a"), "a", EntryType.FILE)
    private val listed = DirState(here, loading = false, loadedAt = 1_000)
    private val utc = ViewSettings(utc = true)

    private fun help(error: FsError, at: Location = here, parent: Boolean = true, needsAnswer: Boolean = false) =
        listingHelp(error, at, parent, needsAnswer)

    @Test fun onlyTheAccessHelpLeadsToSettings() {
        assertEquals(mapOf(ListingHelp.ACCESS to SettingsGroup.ACCESS),
            ListingHelp.entries.mapNotNull { h -> h.settings?.let { h to it } }.toMap())
    }

    @Test fun everyFailureOffersRetryAndTheScreenThatCanFixIt() {
        val remote = Location.Remote("id", "/x")
        for (error in FsError.entries) for (at in listOf(here, remote)) assertEquals(ListingHelp.RETRY, help(error, at).first())
        assertEquals(listOf(ListingHelp.RETRY, ListingHelp.ACCESS), help(FsError.ACCESS_DENIED))
        assertEquals(listOf(ListingHelp.RETRY, ListingHelp.ACCESS), help(FsError.ACCESS_DENIED, Location.Document("content://p/tree/t", "x")))
        assertEquals(listOf(ListingHelp.RETRY, ListingHelp.CONNECTION), help(FsError.AUTH, remote))
        assertEquals(listOf(ListingHelp.RETRY, ListingHelp.PARENT), help(FsError.NOT_FOUND, remote))
        assertEquals(listOf(ListingHelp.RETRY), help(FsError.DISCONNECTED, remote))
        // Android's settings cannot change what a server allows, and a root has no parent.
        assertEquals(listOf(ListingHelp.RETRY), help(FsError.ACCESS_DENIED, remote))
        assertEquals(listOf(ListingHelp.RETRY), help(FsError.NOT_FOUND, parent = false))
    }

    @Test fun anArchiveUsesTheHelpOfItsStorageButNotForItsOwnPassword() {
        val archive = Location.Archive(Location.Remote("id", "/a.zip"), "")
        assertEquals(listOf(ListingHelp.RETRY, ListingHelp.CONNECTION), help(FsError.AUTH, archive))
        assertEquals(listOf(ListingHelp.RETRY), help(FsError.AUTH, archive, needsAnswer = true))
    }

    @Test fun onlyACompleteListingIsCalledEmpty() {
        assertEquals(NothingShown.EMPTY, nothingShown(listed, 0, false))
        assertEquals(NothingShown.UNKNOWN, nothingShown(listed.copy(complete = false), 0, false))
        assertEquals(NothingShown.NO_ACCESS, nothingShown(listed, 0, true))
        assertEquals(NothingShown.HIDDEN, nothingShown(listed.copy(entries = listOf(hidden)), 0, false))
        assertEquals(NothingShown.PARTLY_HIDDEN, nothingShown(listed.copy(entries = listOf(hidden), complete = false), 0, false))
    }

    @Test fun nothingIsSaidWhileLoadingAfterAnErrorOrAboveEntries() {
        assertNull(nothingShown(listed.copy(loading = true), 0, false))
        assertNull(nothingShown(listed.copy(error = FsException(FsError.IO, "x")), 0, false))
        assertNull(nothingShown(listed.copy(entries = listOf(file)), 1, true))
    }

    @Test fun aFailedOrFirstListingClaimsNoCountAndNoTime() {
        val failed = listed.copy(error = FsException(FsError.DISCONNECTED, "x"))
        assertEquals(listOf("Could not list this folder"), statusParts(failed, 0, utc))
        assertEquals(listOf("Listing…"), statusParts(DirState(here), 0, utc))
        // What a refresh publishes after a failure keeps the time of that failure.
        assertEquals(listOf("Listing…"), statusParts(failed.copy(loading = true, error = null), 0, utc))
    }

    @Test fun aRefreshKeepsDescribingTheEntriesOnScreen() {
        val dir = listed.copy(entries = listOf(file, hidden), complete = false, note = "2 unread")
        val parts = listOf("1 shown", "1 hidden", "partial listing", "2 unread", "listed 00:00:01")
        assertEquals(parts, statusParts(dir, 1, utc))
        assertEquals(parts, statusParts(dir.copy(loading = true), 1, utc))
        assertEquals(listOf("0 shown", "listed 00:00:01"), statusParts(listed, 0, utc))
    }
}
