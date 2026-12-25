// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui.grid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** A drag over a large selection costs what the finger covered, not what is selected. */
class DragSelectionScaleTest {
    private val keys = List(50_000) { "e$it" }
    private fun drag(base: Set<String>, anchor: Int, current: Int) = GridSelection.dragSelection(base, anchor, current) { keys[it] }

    @Test fun nothingNewKeepsTheSelectionItself() {
        val all = keys.toSet()
        assertSame(all, drag(all, 100, 140))
    }

    @Test fun behavesLikeACopiedSet() {
        val base = keys.subList(0, 200).toSet() - keys.subList(105, 115).toSet()
        val out = drag(base, 100, 300)
        val copied = LinkedHashSet(base).apply { (100..300).forEach { add(keys[it]) } }
        assertEquals(copied, out)
        assertEquals(out, copied)
        assertEquals(copied.hashCode(), out.hashCode())
        assertEquals(copied.size, out.size)
        assertEquals("base first, then the range in order", copied.toList(), out.toList())
        assertTrue(keys[110] in out)
        assertFalse(keys[301] in out)
        // The next toggle copies it into an ordinary set.
        assertEquals(copied - keys[3], out - keys[3])
        assertEquals(copied + keys[400], out + keys[400])
    }

    @Test fun aStepAllocatesForTheRangeOnly() {
        val most = keys.toSet() - keys.subList(105, 115).toSet()
        val cost = PerfProbe.measure("drag step over 40, all but 10 of 50k selected (strings)") { drag(most, 100, 140) }
        // Copying the selection takes well over a megabyte.
        assertTrue("${cost.bytes} bytes", cost.bytes < 100_000)
    }
}
