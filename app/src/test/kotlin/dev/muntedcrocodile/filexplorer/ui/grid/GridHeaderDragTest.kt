// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui.grid

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import org.junit.Assert.assertEquals
import org.junit.Test

/** A drag from finger position to selected files, with one or several full-width rows above the tiles. */
class GridHeaderDragTest {
    private val names = ('a'..'j').map(Char::toString)
    private val entries = names.map { Entry(Location.Local("/sdcard/$it"), it, EntryType.FILE) }

    /** Holds at one point, drags through the others, and returns the selected names. */
    private fun drag(headers: Int, vararg points: Pair<Float, Float>): Set<String> {
        var selection: Set<Location> = emptySet()
        lateinit var input: GridInput
        fun select(to: Set<Location>) { selection = to; input.selection = to }
        val haptics = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) = Unit
        }
        val onOpen: (Entry) -> Unit = {}
        val onToggle: (Location) -> Unit = { select(if (it in selection) selection - it else selection + it) }
        val onSet: (Set<Location>) -> Unit = { select(it) }
        input = GridInput(haptics, mutableStateOf(onOpen), mutableStateOf(onToggle), mutableStateOf(onSet))
        input.entries = entries
        // Header rows are 40 px; tiles are 100 px, four to a row, with 2 px gaps.
        val items = (0 until headers).map { TileBounds(it, 0, it * 42, 406, 40) } +
            entries.indices.map { TileBounds(headers + it, it % 4 * 102, headers * 42 + it / 4 * 102, 100, 100) }
        points.forEachIndexed { step, (x, y) ->
            val at = GridSelection.entryAt(x, y, items.size, entries.size, items.asSequence())
            if (at != null) { if (step == 0) input.hold(entries[at].location) else input.dragTo(at) }
        }
        return selection.mapTo(mutableSetOf()) { (it as Location.Local).path.removePrefix("/sdcard/") }
    }

    @Test fun theSameTilesAreSelectedWhateverTheNumberOfHeaderRows() {
        for (headers in listOf(1, 3)) {
            val top = headers * 42f
            // From b (row 0) to g (row 1).
            assertEquals("$headers headers", setOf("b", "c", "d", "e", "f", "g"), drag(headers, 110f to top + 10, 210f to top + 110))
            // Up from the last tile to the first.
            assertEquals("$headers headers", names.toSet(), drag(headers, 110f to top + 210, 10f to top + 1))
        }
    }

    @Test fun draggingOntoAHeaderRowKeepsTheRangeAndHoldingOneSelectsNothing() {
        for (headers in listOf(1, 3)) {
            val top = headers * 42f
            assertEquals("$headers headers", setOf("a", "b", "c"), drag(headers, 210f to top + 10, 10f to top + 10, 10f to top - 10))
            assertEquals("$headers headers", emptySet<String>(), drag(headers, 10f to top - 10))
        }
    }
}
