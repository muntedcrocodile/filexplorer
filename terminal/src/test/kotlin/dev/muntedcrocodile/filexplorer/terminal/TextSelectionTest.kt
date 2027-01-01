// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import com.termux.terminal.TerminalEmulator
import com.termux.terminal.restoreScrollback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextSelectionTest {
    private fun select(emulator: TerminalEmulator) = TextSelection(emulator, Cell(0, 0), Cell(1, 0))

    @Test fun outputAndAClearedScrollbackKeepTheScreen() {
        val emulator = newEmulator()
        val screen = select(emulator)
        emulator.show("line\r\n".repeat(20))
        assertTrue(screen.isCurrent(emulator))
        emulator.show("\u001b[H\u001b[2J\u001b[3J")
        assertTrue(screen.isCurrent(emulator))
    }

    @Test fun anyChangeOfSizeEndsIt() {
        for ((columns, rows) in listOf(30 to 8, 50 to 8, 40 to 5, 40 to 12)) {
            val emulator = newEmulator()
            val screen = select(emulator)
            emulator.resize(columns, rows)
            assertFalse("$columns x $rows", screen.isCurrent(emulator))
        }
    }

    @Test fun switchingToOrFromAFullScreenProgramEndsIt() {
        val emulator = newEmulator()
        val normal = select(emulator)
        emulator.show("\u001b[?1049h")
        assertFalse(normal.isCurrent(emulator))
        val alternate = select(emulator)
        assertTrue(alternate.isCurrent(emulator))
        emulator.show("\u001b[?1049l")
        assertFalse(alternate.isCurrent(emulator))
    }

    @Test fun aRestartedOrMissingSessionEndsIt() {
        val old = newEmulator()
        old.show("history\r\n")
        val screen = select(old)
        val fresh = newEmulator().also { it.restoreScrollback(old) }
        assertFalse(screen.isCurrent(fresh))
        assertFalse(screen.isCurrent(null))
    }

    @Test fun bothEndsCanMoveAndKeepTheirTextWhenNewRowsCome() {
        val selection = TextSelection(newEmulator(), Cell(5, 2), Cell(9, 2))
        assertEquals(Cell(5, 2) to Cell(9, 2), selection.first to selection.last)
        selection.moving = Cell(3, 2)
        assertEquals(Cell(3, 2) to Cell(5, 2), selection.first to selection.last)
        selection.moving = Cell(30, 1)
        selection.scroll(3)
        assertEquals(Cell(30, -2) to Cell(5, -1), selection.first to selection.last)
    }
}
