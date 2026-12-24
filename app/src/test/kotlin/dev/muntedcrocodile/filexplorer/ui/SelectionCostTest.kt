// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionCostTest {
    private fun at(name: String): Location = Location.Local("/dir/$name")
    private fun files(vararg names: String) = names.map { Entry(at(it), it, EntryType.FILE) }
    private fun listing(entries: List<Entry>, failed: Boolean = false) = SortedListing("tab", Any(), "key", entries, failed)

    /** Counts how often an entry is read. */
    private class Counted(private val entries: List<Entry>) : AbstractList<Entry>() {
        var reads = 0
        override val size get() = entries.size
        override fun get(index: Int): Entry { reads++; return entries[index] }
    }

    @Test fun anEntryThatVanishedNeverReachesAnAction() {
        val selected = setOf(at("a"), at("gone"))
        val after = listing(files("a", "b"))
        // Even before the selection is trimmed, for example when a drag wrote the old set back.
        assertEquals(files("a"), effectiveSelection(after.entries, selected))
        assertEquals(setOf(at("a")), after.keepListed(selected))
        // It must not come back selected with a later file of the same name.
        assertEquals(files("a"), effectiveSelection(files("a", "b", "gone"), after.keepListed(selected)))
        assertTrue(effectiveSelection(listing(files("b")).entries, selected).isEmpty())
        assertTrue(listing(emptyList()).keepListed(selected).isEmpty())
    }

    @Test fun aFailedListingHidesTheSelectionWithoutLosingIt() {
        val selected = setOf(at("a"))
        val failed = listing(emptyList(), failed = true)
        assertSame(selected, failed.keepListed(selected))
        assertTrue(shownSelection(failed.entries, selected).isEmpty())
        assertTrue(effectiveSelection(failed.entries, selected).isEmpty())
        assertSame(selected, shownSelection(files("a"), listing(files("a")).keepListed(selected)))
    }

    @Test fun aTapReadsNoEntriesAndANewListingReadsEachOnce() {
        for (n in listOf(10_000, 50_000)) {
            val entries = Counted((0 until n).map { Entry(at("f$it"), "f$it", EntryType.FILE) })
            val all = (0 until n).mapTo(HashSet()) { at("f$it") }
            for (selected in listOf(setOf(at("f1")), all)) {
                entries.reads = 0
                assertSame(selected, shownSelection(entries, selected))
                assertEquals(0, entries.reads)
                assertSame(selected, listing(entries).keepListed(selected))
                assertEquals(n, entries.reads)
            }
        }
    }
}
