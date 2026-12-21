// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TerminalTestCase.MockTerminalOutput
import com.termux.terminal.restoreScrollback
import org.junit.Assert.*
import org.junit.Test

class TerminalRestartTest {
    @Test fun freshScreenKeepsNormalHistoryAndDropsAlternateModesAndPartialParser() {
        fun emulator() = TerminalEmulator(MockTerminalOutput(), 40, 8, 200, object : TerminalSessionClient {})
        val old = emulator()
        val data = "history\r\n\u001b[?1049h\u001b[?1h\u001b[?1000hprivate\u001b]0;partial".toByteArray()
        old.append(data, data.size)
        assertTrue(old.isAlternateBufferActive)
        val fresh = emulator()
        fresh.restoreScrollback(old)
        fresh.append("new".toByteArray(), 3)
        assertFalse(fresh.isAlternateBufferActive)
        assertFalse(fresh.isCursorKeysApplicationMode)
        assertFalse(fresh.isMouseTrackingActive)
        assertEquals("history", fresh.getSelectedText(0, -1, 39, -1))
        assertEquals("new", fresh.getSelectedText(0, 0, 39, 0))
        assertFalse(fresh.screen.transcriptText.contains("private"))
    }

    @Test fun restartReflowsNormalRowsWithTheSavedCursorAfterAlternateResize() {
        fun emulator(cols: Int) = TerminalEmulator(MockTerminalOutput(), cols, 8, 200, object : TerminalSessionClient {})
        val old = emulator(40)
        val data = "entire normal row\r\n\u001b[?1049hprivate\u001b]0;unfinished".toByteArray()
        old.append(data, data.size)
        old.resize(30, 8)
        val fresh = emulator(30)
        fresh.restoreScrollback(old)
        assertEquals("entire normal row", fresh.getSelectedText(0, -1, 29, -1))
        assertFalse(fresh.screen.transcriptText.contains("private"))
    }

    @Test fun restartReflowsTextToTheRightOfTheSavedCursor() {
        fun emulator(cols: Int) = TerminalEmulator(MockTerminalOutput(), cols, 8, 200, object : TerminalSessionClient {})
        for (width in listOf(12, 48)) {
            val old = emulator(40)
            val data = "first\r\ncomplete saved row\r\u001b[?1049hprivate".toByteArray()
            old.append(data, data.size)
            old.resize(width, 8)
            val fresh = emulator(width)
            fresh.restoreScrollback(old)
            assertEquals("first\ncomplete saved row", fresh.screen.transcriptText.trim())
            assertFalse(fresh.isAlternateBufferActive)
        }
    }
}
