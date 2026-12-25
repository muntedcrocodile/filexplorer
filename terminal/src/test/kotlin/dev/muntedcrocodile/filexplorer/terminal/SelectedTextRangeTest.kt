// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TerminalTestCase.MockTerminalOutput
import org.junit.Assert.assertEquals
import org.junit.Test

/** A selection can be older than the screen it is read from: the size and the rows may have changed. */
class SelectedTextRangeTest {
    private fun newEmulator(columns: Int, rows: Int, text: String): TerminalEmulator {
        val emulator = TerminalEmulator(MockTerminalOutput(), columns, rows, 200, object : TerminalSessionClient {})
        val bytes = text.toByteArray()
        emulator.append(bytes, bytes.size)
        return emulator
    }

    @Test fun columnsBeyondANarrowerScreenAreEmpty() {
        val emulator = newEmulator(80, 8, "x".repeat(100))
        assertEquals("xxxxxx", emulator.getSelectedText(70, 0, 75, 0))
        emulator.resize(40, 8)
        // Past the end of the row's array.
        assertEquals("", emulator.getSelectedText(70, 0, 75, 0))
        // Inside the array's spare room, but past the end of a wrapped row.
        assertEquals("", emulator.getSelectedText(45, 0, 50, 0))
        assertEquals("xxxx", emulator.getSelectedText(45, 0, 3, 1))
    }

    @Test fun noRangeThrows() {
        // Wide, combining and surrogate characters, with rows in the transcript.
        val emulator = newEmulator(6, 3, "ab\u4e2d\u6587\r\n\uD83D\uDE00e\u0301f\r\n".repeat(4))
        val columns = listOf(Int.MIN_VALUE) + (-3..10) + Int.MAX_VALUE
        val rows = listOf(Int.MIN_VALUE) + (-10..6) + Int.MAX_VALUE
        for (y1 in rows) for (y2 in rows) for (x1 in columns) for (x2 in columns) {
            val text = try {
                emulator.getSelectedText(x1, y1, x2, y2)
            } catch (e: RuntimeException) {
                throw AssertionError("($x1, $y1) to ($x2, $y2)", e)
            }
            if (y1 > y2 || (y1 == y2 && x1 > x2)) assertEquals("($x1, $y1) to ($x2, $y2)", "", text)
        }
    }

    @Test fun rowsOutsideTheScreenAreLeftOutWhole() {
        // The alternate screen has no transcript, so rows that scroll off are gone.
        val emulator = newEmulator(10, 2, "\u001b[?1049habcdef\r\nghijkl")
        // The start column belonged to the lost row. The next row is selected from its beginning.
        assertEquals("abc", emulator.getSelectedText(3, -1, 2, 0))
        assertEquals("abcdef\nghijkl", emulator.getSelectedText(0, 0, 1, 5))
    }

    @Test fun eitherHalfOfAWideCharacterSelectsIt() {
        val emulator = newEmulator(6, 3, "ab\u4e2d\u6587")
        for (column in 2..3) assertEquals("\u4e2d", emulator.getSelectedText(column, 0, column, 0))
        for (column in 4..5) assertEquals("\u6587", emulator.getSelectedText(column, 0, column, 0))
        assertEquals("ab\u4e2d\u6587", emulator.getSelectedText(0, 0, 5, 0))
    }
}
