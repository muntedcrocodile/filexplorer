// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.fs.Location
import org.junit.Assert.*
import org.junit.Test

class EditBudgetTest {
    @Test fun inputGrowthAndLineLimits() {
        val b = EditBudget(64L shl 20)
        assertTrue(b.maxChars < EditorSettings.DEFAULT_EDIT_LIMIT)
        assertTrue(b.permits("a", remainingChars = b.maxChars - 1))
        assertFalse(b.permits("ab", remainingChars = b.maxChars - 1))
        assertFalse(b.permits("", prefix = b.maxLine, suffix = 1))
        assertTrue(b.permits("\r\n", remainingLines = b.maxLines - 1))
        assertFalse(b.permits("\r\n\r", remainingLines = b.maxLines - 1))
        val bytes = "a".repeat(b.maxLine + 1).toByteArray()
        assertTrue(Documents.reinterpret(Location.Local("/note"), bytes,
            Baseline(bytes.size.toLong(), null, ""), TextEncoding.UTF8) is Opened.LargeText)
    }

    @Test fun oversizedPasteLeavesSelectionAndUndoIntact() {
        val b = EditBudget(64L shl 20)
        var refused = 0
        val content = BoundedContent("original", b) { refused++ }
        content.insert(0, 8, "!")
        content.replace(0, 0, 0, 8, "x".repeat(b.maxLine + 1))
        assertEquals(1, refused)
        assertEquals("original!", content.toString())
        content.undo()
        assertEquals("original", content.toString())
    }

    @Test fun undoChargesDeletesAndInsertsTogether() {
        val b = EditBudget(64L shl 20)
        val history = UndoBudget(b.undoBytes)
        assertFalse(history.needsReset(b.maxChars, b.maxChars))
        assertTrue(history.needsReset(0, 1))
        assertFalse(history.needsReset(1, 0))
    }

    @Test fun replacementStopsAtOutputCeilingIncludingGroupExpansion() {
        val q = SearchQuery("(ab)", regex = true)
        assertEquals("abab", TextSearch.replaceAll("ab", q, "$1$1", maxChars = 4).text)
        assertThrows(SearchPatternException::class.java) {
            TextSearch.replaceAll("ab", q, "$1".repeat(1000), maxChars = 4)
        }
        assertThrows(SearchPatternException::class.java) {
            TextSearch.replaceAll("aa", SearchQuery("a"), "xxx", maxChars = 5)
        }
    }
}
