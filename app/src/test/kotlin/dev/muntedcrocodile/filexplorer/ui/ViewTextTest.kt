// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.workspace.SizeFormat
import dev.muntedcrocodile.filexplorer.workspace.SortKey
import dev.muntedcrocodile.filexplorer.workspace.ViewSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ViewTextTest {
    @Test fun anotherSortKeyStartsInItsNaturalDirection() {
        val descending = ViewSettings(sortKey = SortKey.NAME, ascending = false)
        val upwards = SortKey.entries.filter { it != SortKey.NAME && descending.sortedBy(it).ascending }
        assertEquals(listOf(SortKey.TYPE, SortKey.OWNER, SortKey.GROUP, SortKey.EXTENSION), upwards)
        assertEquals(ViewSettings(sortKey = SortKey.SIZE, ascending = false), ViewSettings().sortedBy(SortKey.SIZE))
        assertEquals(ViewSettings(), ViewSettings(sortKey = SortKey.SIZE, ascending = false).sortedBy(SortKey.NAME))
    }

    @Test fun theSameSortKeyTurnsRound() {
        assertEquals(ViewSettings(ascending = false), ViewSettings().sortedBy(SortKey.NAME))
        assertEquals(ViewSettings(), ViewSettings(ascending = false).sortedBy(SortKey.NAME))
    }

    @Test fun theActiveSortKeyIsSpokenWithItsDirection() {
        assertEquals("Sort by Name, ascending", sortDescription(SortKey.NAME, ViewSettings()))
        assertEquals("Sort by Name, descending", sortDescription(SortKey.NAME, ViewSettings(ascending = false)))
        assertEquals("Sort by Size", sortDescription(SortKey.SIZE, ViewSettings()))
    }

    @Test fun zeroIsNotAnEditLimit() {
        for (text in listOf("0", "00")) assertEquals("Enter at least 1 MiB.", editLimitProblem(text))
    }

    @Test fun anEditLimitAboveTheLargestIsRefusedNotChanged() {
        for (text in listOf("", "1", "16", "128")) assertNull(text, editLimitProblem(text))
        for (text in listOf("129", "500", "99999999999999999999")) assertEquals("The largest edit limit is 128 MiB.", editLimitProblem(text))
    }

    @Test fun clearingSaysWhatWentAndWhatStays() {
        fun message(before: Long, after: Long, kept: Long) = clearedMessage(before, after, kept, "protected for other apps", SizeFormat.DECIMAL)
        assertEquals("Cleared 24 MB. 80 MB is still protected for other apps.", message(104_000_000, 80_000_000, 80_000_000))
        assertEquals("Cleared 24 MB.", message(24_000_000, 0, 0))
        assertEquals("Nothing to clear yet.", message(80_000_000, 80_000_000, 80_000_000))
        assertEquals("Nothing to clear yet.", message(0, 0, 0))
    }
}
