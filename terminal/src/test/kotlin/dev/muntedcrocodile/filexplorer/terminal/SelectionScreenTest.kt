// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TerminalTestCase.MockTerminalOutput
import com.termux.terminal.restoreScrollback
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionScreenTest {
    private fun newEmulator() = TerminalEmulator(MockTerminalOutput(), 40, 8, 200, object : TerminalSessionClient {})

    private fun TerminalEmulator.enter(text: String) {
        val bytes = text.toByteArray()
        append(bytes, bytes.size)
    }

    @Test fun outputAndAClearedScrollbackKeepTheScreen() {
        val emulator = newEmulator()
        val screen = SelectionScreen(emulator)
        emulator.enter("line\r\n".repeat(20))
        assertTrue(screen.isCurrent(emulator))
        emulator.enter("\u001b[H\u001b[2J\u001b[3J")
        assertTrue(screen.isCurrent(emulator))
    }

    @Test fun anyChangeOfSizeEndsIt() {
        for ((columns, rows) in listOf(30 to 8, 50 to 8, 40 to 5, 40 to 12)) {
            val emulator = newEmulator()
            val screen = SelectionScreen(emulator)
            emulator.resize(columns, rows)
            assertFalse("$columns x $rows", screen.isCurrent(emulator))
        }
    }

    @Test fun switchingToOrFromAFullScreenProgramEndsIt() {
        val emulator = newEmulator()
        val normal = SelectionScreen(emulator)
        emulator.enter("\u001b[?1049h")
        assertFalse(normal.isCurrent(emulator))
        val alternate = SelectionScreen(emulator)
        assertTrue(alternate.isCurrent(emulator))
        emulator.enter("\u001b[?1049l")
        assertFalse(alternate.isCurrent(emulator))
    }

    @Test fun aRestartedOrMissingSessionEndsIt() {
        val old = newEmulator()
        old.enter("history\r\n")
        val screen = SelectionScreen(old)
        val fresh = newEmulator().also { it.restoreScrollback(old) }
        assertFalse(screen.isCurrent(fresh))
        assertFalse(screen.isCurrent(null))
    }
}
