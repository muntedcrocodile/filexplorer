// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyRowsTest {
    private fun keysHeight(rows: Int) = if (rows == 0) 0 else rows * 34 + 6

    /** With 4 above and below, as the terminal has. */
    private fun textHeight(lines: Int) = lines * 16 + 8

    @Test fun rowsOfKeysGoBeforeTheLastLinesOfText() {
        fun rows(height: Int) = keyRows(height, ::textHeight, ::keysHeight)
        assertEquals(2, rows(400))
        assertEquals(1, rows(120)) // A phone on its side with the keyboard open.
        assertEquals(0, rows(60))
        assertEquals(0, rows(0))
        assertEquals(0, rows(textHeight(3) + keysHeight(1) - 1))
        assertEquals(1, rows(textHeight(3) + keysHeight(1)))
        for (height in textHeight(3)..400) assertTrue("$height", height - keysHeight(rows(height)) >= textHeight(3))
    }
}
