// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import org.junit.Assert.assertEquals
import org.junit.Test

class OrientationTest {
    /** The side of the shown picture where the stored side with this direction (x, y down) ends up. */
    private fun Orientation.shown(x: Int, y: Int): String {
        var side = x to y
        repeat(degrees / 90) { side = -side.second to side.first }
        if (mirrored) side = -side.first to side.second
        return when (side) { 0 to -1 -> "top"; 0 to 1 -> "bottom"; -1 to 0 -> "left"; else -> "right" }
    }

    /** The EXIF standard says where the first row and the first column of the stored picture are shown. */
    @Test fun turnsTheFirstRowAndColumnToWhereExifSaysTheyAre() {
        val shown = listOf("top" to "left", "top" to "right", "bottom" to "right", "bottom" to "left",
            "left" to "top", "right" to "top", "right" to "bottom", "left" to "bottom")
        for ((i, sides) in shown.withIndex()) {
            val turn = Orientation.of(i + 1)
            assertEquals("orientation ${i + 1}", sides, turn.shown(0, -1) to turn.shown(-1, 0))
        }
        for (unknown in listOf(0, 9)) assertEquals(Orientation(0, false), Orientation.of(unknown))
    }
}
