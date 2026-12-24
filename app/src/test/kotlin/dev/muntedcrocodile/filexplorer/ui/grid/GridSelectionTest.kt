// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui.grid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GridSelectionTest {
    private val keys = (0 until 40).map { "e$it" }
    private fun drag(base: Set<String>, anchor: Int, current: Int) = GridSelection.dragSelection(base, anchor, current) { keys[it] }
    private fun ids(vararg i: Int) = i.map { keys[it] }.toSet()
    private fun ids(r: IntRange) = r.map { keys[it] }.toSet()

    @Test fun forward() {
        assertEquals(2..5, GridSelection.dragRange(2, 5))
        assertEquals(ids(2..5), drag(ids(2), 2, 5))
    }

    @Test fun backward() {
        assertEquals(2..5, GridSelection.dragRange(5, 2))
        assertEquals(ids(2..5), drag(ids(5), 5, 2))
    }

    @Test fun crossRowIsContiguousInIndexOrder() {
        // 4 columns: index 1 is row 0 col 1, index 9 is row 2 col 1; every index between is selected.
        assertEquals(ids(1..9), drag(ids(1), 1, 9))
    }

    @Test fun movingBackPastTheAnchorShrinksAndFlips() {
        val base = ids(5)
        assertEquals(ids(5..8), drag(base, 5, 8))
        assertEquals(ids(5), drag(base, 5, 5))
        assertEquals(ids(3..5), drag(base, 5, 3))
    }

    @Test fun preExistingSelectionIsPreserved() {
        val base = ids(10, 20, 2)
        assertEquals(ids(10, 20, 2, 3, 4), drag(base, 2, 4))
        assertEquals(base, drag(base, 2, 2))
        // Dragging over an already-selected item and back leaves it selected.
        assertEquals(ids(10, 20) + ids(2..12), drag(base, 2, 12))
        assertEquals(ids(10, 20, 2, 3), drag(base, 2, 3))
    }

    @Test fun autoscrollIsZeroOutsideTheEdges() {
        val h = 1000f
        for (y in listOf(48f, 100f, 500f, 900f, 952f)) assertEquals(0f, GridSelection.autoscrollSpeed(y, h, 48f, h), 0f)
    }

    @Test fun autoscrollReachesMaxAtTheEdgeAndClamps() {
        val h = 1000f
        assertEquals(-h, GridSelection.autoscrollSpeed(0f, h, 48f, h), 0.001f)
        assertEquals(-h, GridSelection.autoscrollSpeed(-30f, h, 48f, h), 0.001f)
        assertEquals(h, GridSelection.autoscrollSpeed(h, h, 48f, h), 0.001f)
        assertEquals(h, GridSelection.autoscrollSpeed(h + 200f, h, 48f, h), 0.001f)
        assertEquals(-h / 2, GridSelection.autoscrollSpeed(24f, h, 48f, h), 0.001f)
        assertEquals(h / 2, GridSelection.autoscrollSpeed(h - 24f, h, 48f, h), 0.001f)
    }

    @Test fun autoscrollIsMonotonic() {
        for (h in listOf(1000f, 60f)) {
            var prev = Float.NEGATIVE_INFINITY
            var y = -50f
            while (y <= h + 50f) {
                val v = GridSelection.autoscrollSpeed(y, h, 48f, 800f)
                assertTrue("y=$y h=$h", v >= prev)
                assertTrue(v in -800f..800f)
                prev = v
                y += 0.5f
            }
        }
    }

    @Test fun autoscrollDegenerateInputsAreStill() {
        assertEquals(0f, GridSelection.autoscrollSpeed(0f, 0f, 48f, 100f), 0f)
        assertEquals(0f, GridSelection.autoscrollSpeed(0f, 100f, 0f, 100f), 0f)
    }

    // ---- hit-testing: 4 columns of 100 px tiles with 2 px gaps under full-width header rows ----

    /** [headers] full-width 40 px rows, then [entries] tiles; the first row starts at [top]. */
    private fun layout(headers: Int, entries: Int, top: Int = 0): Sequence<TileBounds> {
        val rows = (0 until headers).map { TileBounds(it, 0, top + it * 42, 406, 40) }
        val tiles = (0 until entries).map { TileBounds(headers + it, it % 4 * 102, top + headers * 42 + it / 4 * 102, 100, 100) }
        return (rows + tiles).asSequence()
    }

    private fun hit(x: Float, y: Float, headers: Int, entries: Int, top: Int = 0) =
        GridSelection.entryAt(x, y, headers + entries, entries, layout(headers, entries, top))

    @Test fun hitTestSkipsTheParentRow() {
        assertNull(hit(10f, 10f, headers = 1, entries = 6))
        assertEquals(0, hit(0f, 42f, headers = 1, entries = 6))
        assertEquals(3, hit(400f, 100f, headers = 1, entries = 6))
        assertEquals(5, hit(150f, 200f, headers = 1, entries = 6))
    }

    @Test fun hitTestSkipsTheParentRowAndTheErrorOrEmptyRow() {
        assertNull(hit(10f, 50f, headers = 2, entries = 6))
        assertEquals(0, hit(10f, 90f, headers = 2, entries = 6))
        assertNull(hit(10f, 10f, headers = 2, entries = 0))
        assertNull(hit(10f, 50f, headers = 2, entries = 0))
    }

    @Test fun hitTestIgnoresGapsAndEmptySpace() {
        assertNull(hit(101f, 60f, headers = 1, entries = 6)) // between columns
        assertNull(hit(10f, 143f, headers = 1, entries = 6)) // between rows
        assertNull(hit(250f, 200f, headers = 1, entries = 6)) // after the last tile
        assertEquals(1, hit(102f, 60f, headers = 1, entries = 6)) // left edge is inside
    }

    @Test fun hitTestWorksWhenScrolled() {
        assertEquals(0, hit(10f, 0f, headers = 1, entries = 6, top = -100))
        assertEquals(4, hit(10f, 60f, headers = 1, entries = 6, top = -100))
    }

    @Test fun pointerPastTheEdgeIsClampedIntoTheViewport() {
        assertEquals(0f, GridSelection.clampToViewport(-80f, 500f), 0f)
        assertEquals(499f, GridSelection.clampToViewport(560f, 500f), 0f)
        assertEquals(250f, GridSelection.clampToViewport(250f, 500f), 0f)
        assertEquals(0f, GridSelection.clampToViewport(5f, 0f), 0f)
    }
}
