// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.ui.unit.dp
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.ops.Noted
import dev.muntedcrocodile.filexplorer.ops.PasteCheck
import dev.muntedcrocodile.filexplorer.ops.Pasted
import dev.muntedcrocodile.filexplorer.workspace.Tab
import dev.muntedcrocodile.filexplorer.workspace.TransferDefaults
import dev.muntedcrocodile.filexplorer.workspace.WorkspaceState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BarStateTest {
    private val from = Location.Local("/from")
    private val to = Location.Local("/to")
    private fun entry(name: String, type: EntryType = EntryType.FILE, at: Location = Location.Local("/from/$name")) = Entry(at, name, type)
    private fun noted(vararg items: Entry, cut: Boolean = false, pastes: Int = 0) =
        Noted("n", cut, items.toList(), from, "a", TransferDefaults(), pastes)
    private fun usable(selected: Int = 0, listed: Int = 5, readOnly: String? = null, paste: String? = "nothing waits") =
        barState(BarFacts(selected, listed, readOnly, paste)).filterValues { it == null }.keys.toList()
    private fun reason(dest: Location, noted: Noted? = noted(entry("x")), readOnly: String? = null, known: Boolean = true) =
        pasteReason(noted, dest, readOnly) { known }

    @Test fun withNothingSelectedOnlyMoreCanBeUsed() {
        assertEquals(listOf(BarAction.MORE), usable())
        assertEquals(emptyList<BarAction>(), usable(listed = 0))
        assertEquals(listOf(BarAction.PASTE, BarAction.MORE), usable(paste = null))
    }

    @Test fun infoIsForExactlyOneItem() {
        assertTrue(BarAction.INFO in usable(selected = 1))
        assertFalse(BarAction.INFO in usable(selected = 2))
        assertEquals(BarAction.entries - BarAction.PASTE - BarAction.INFO, usable(selected = 2))
    }

    @Test fun aReadOnlyFolderOnlyGivesCopies() {
        assertEquals(listOf(BarAction.SELECTION, BarAction.COPY, BarAction.MORE, BarAction.INFO), usable(selected = 1, readOnly = "read-only"))
    }

    @Test fun theFolderSaysWhyItCannotBeChanged() {
        fun why(at: Location = from, unavailable: Boolean = false, error: FsError? = null, off: Boolean = false, writable: Boolean? = true) =
            readOnlyReason(at, unavailable, error, off, writable)
        assertNull(why())
        assertNull("only trying tells", why(writable = null))
        assertEquals("This folder is read-only.", why(writable = false))
        assertEquals("All-files access is off, so nothing can be changed here.", why(off = true, writable = false))
        assertEquals("This folder no longer exists.", why(error = FsError.NOT_FOUND, writable = false))
        assertEquals("This folder can't be opened.", why(error = FsError.ACCESS_DENIED))
        assertEquals("The connection was changed or deleted.", why(Location.Remote("c", "/"), unavailable = true))
        assertEquals(ARCHIVE_READ_ONLY, why(Location.Archive(Location.Local("/a.zip"), ""), writable = null))
    }

    @Test fun pasteIsGreyWhereItCannotWork() {
        assertNull(reason(to))
        assertNotNull(reason(to, noted = null))
        assertEquals("read-only", reason(to, readOnly = "read-only"))
        assertNotNull(reason(Location.Archive(Location.Local("/a.zip"), "")))
        assertNotNull(reason(Location.Remote("c", "/"), known = false))
        val folder = entry("d", EntryType.DIRECTORY)
        assertEquals("\"d\" can't go into itself.", reason(Location.Local("/from/d/e"), noted(folder)))
        // A copy beside the original gets a new name. A cut has nothing to do there.
        assertNull(reason(from, noted(entry("x"))))
        assertEquals("The cut items are already in this folder.", reason(from, noted(entry("x"), cut = true)))
    }

    @Test fun aNumberTakesThePlaceOfTheLineAfterTheFirstPaste() {
        val two = arrayOf(entry("x"), entry("y"))
        assertFalse(showsLine(null))
        assertEquals(0, pasteNumber(null))
        assertTrue(showsLine(noted(*two)))
        assertEquals(0, pasteNumber(noted(*two)))
        assertFalse(showsLine(noted(*two, pastes = 1)))
        assertEquals(2, pasteNumber(noted(*two, pastes = 1)))
    }

    @Test fun buttonsHaveSpokenNames() {
        assertEquals("Selection 0", barDescription(BarAction.SELECTION, 0, 0))
        assertEquals("Paste", barDescription(BarAction.PASTE, 1, 0))
        assertEquals("Paste, 3 waiting", barDescription(BarAction.PASTE, 1, 3))
        assertEquals("Paste, 3 waiting, unavailable", barDescription(BarAction.PASTE, 1, 3, unavailable = true))
        assertEquals("Copy", barDescription(BarAction.COPY, 1, 3))
    }

    @Test fun theLineAndTheListSayWhatWaits() {
        assertEquals("Copied x from from", waitingText(noted(entry("x"))))
        assertEquals("Cut 2 items from from", waitingText(noted(entry("x"), entry("y"), cut = true)))
        assertEquals("Cut: 1 item waiting", waitingTitle(noted(entry("x"), cut = true)))
        assertTrue(waitingHint(noted(entry("x"), cut = true)).startsWith("Nothing has moved yet."))
        assertTrue(waitingHint(noted(entry("x"), pastes = 1)).endsWith("Paste was started once so far."))
        assertTrue(waitingHint(noted(entry("x"), pastes = 2)).endsWith("Paste was started 2 times so far."))
    }

    private fun check(unchanged: List<Entry> = emptyList(), changed: List<Entry> = emptyList(), gone: List<Entry> = emptyList(),
                      unreadable: List<PasteCheck.Unreadable> = emptyList(), cut: Boolean = false) =
        PasteCheck(noted(entry("x"), cut = cut), unchanged, changed, gone, unreadable, unchanged + changed, emptyMap())
    private val silent = PasteCheck.Unreadable(entry("silent"), "The server does not answer.")

    @Test fun theQuestionNamesEveryItemThatIsDifferent() {
        val found = check(listOf(entry("same")), listOf(entry("new")), listOf(entry("old")), listOf(silent), cut = true)
        assertEquals("Some items are different since Cut", checkTitle(found, true))
        assertEquals(2, pasteCount(found))
        assertEquals(listOf(
            "old" to "No longer exists. It is left out.",
            "silent" to "The server does not answer. It is left out and stays where it is.",
            "new" to "Changed since Cut. The present version is pasted.",
            "same" to null,
        ), checkedItems(found, true).map { it.entry.name to it.note })
        assertEquals("The server does not answer. It is left out.", leftOutText(silent, cut = false))
    }

    @Test fun onlyItemsKnownToBeGoneAreForgotten() {
        assertTrue(allGone(check(gone = listOf(entry("old")))))
        assertEquals("The items no longer exist", checkTitle(check(gone = listOf(entry("old"))), false))
        val unknown = check(gone = listOf(entry("old")), unreadable = listOf(silent))
        assertFalse(allGone(unknown))
        assertEquals("The items can't be read now", checkTitle(unknown, false))
        assertFalse(allGone(check(unchanged = listOf(entry("same")))))
    }

    @Test fun theStartSaysWhatWasLeftOut() {
        assertEquals("Copy started (see Jobs)", pastedText(Pasted("j", emptyList()), false))
        assertEquals("Copy started (see Jobs). 1 item was left out.", pastedText(Pasted("j", listOf(silent)), false))
        assertEquals("Move started (see Jobs). 1 item was left out and stays where it is.", pastedText(Pasted("j", listOf(silent)), true))
        assertEquals("Move started (see Jobs). 2 items were left out and stay where they are.", pastedText(Pasted("j", listOf(silent, silent)), true))
    }

    @Test fun theHeaderScrollsOnlyInALowPaneWithLargeText() {
        for (height in listOf(100.dp, 300.dp, 800.dp)) for (scale in listOf(0.85f, 1f, 1.15f)) assertFalse(headerScrolls(height, scale))
        assertTrue("on its side", headerScrolls(220.dp, 2f))
        assertTrue("upright", headerScrolls(700.dp, 2f))
        assertTrue("one of two", headerScrolls(320.dp, 1.3f))
        assertFalse("upright", headerScrolls(700.dp, 1.5f))
    }

    @Test fun makingTheOtherPaneActiveDoesNotSwapThem() {
        assertEquals(listOf("a", "b"), paneOrder(emptyList(), "a", "b"))
        assertEquals(listOf("a", "b"), paneOrder(listOf("a", "b"), "b", "a"))
        assertEquals("the new one takes the free place", listOf("c", "b"), paneOrder(listOf("a", "b"), "c", "b"))
        assertEquals(listOf("a", "c"), paneOrder(listOf("a", "b"), "c", "a"))
        assertEquals(listOf("c", "d"), paneOrder(listOf("a", "b"), "c", "d"))
    }

    @Test fun theQuestionNamesTheDestination() = assertEquals("Paste into /to", pasteTarget(to))

    @Test fun onlySelectingSomethingMakesTheOtherFolderActive() {
        val x = Location.Local("/from/x")
        val y = Location.Local("/from/y")
        val ws = WorkspaceState(listOf(Tab("a", from), Tab("b", to), Tab("c", to)), active = "a", split = "b")
        assertTrue(activatesPane(ws, "b", emptySet(), setOf(x)))
        assertTrue(activatesPane(ws, "b", setOf(x), setOf(x, y)))
        // A refresh removed one of the selected items, or one was unticked.
        assertFalse(activatesPane(ws, "b", setOf(x, y), setOf(x)))
        assertFalse(activatesPane(ws, "b", setOf(x), setOf(x)))
        assertFalse(activatesPane(ws, "c", emptySet(), setOf(x)))
    }
}
