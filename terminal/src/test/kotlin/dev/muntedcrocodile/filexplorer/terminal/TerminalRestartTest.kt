// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import com.termux.terminal.restoreScrollback
import org.junit.Assert.*
import org.junit.Test

class TerminalRestartTest {
    @Test fun freshScreenKeepsNormalHistoryAndDropsAlternateModesAndPartialParser() {
        val old = newEmulator(text = "history\r\n\u001b[?1049h\u001b[?1h\u001b[?1000hprivate\u001b]0;partial")
        assertTrue(old.isAlternateBufferActive)
        val fresh = newEmulator()
        fresh.restoreScrollback(old)
        fresh.show("new")
        assertFalse(fresh.isAlternateBufferActive)
        assertFalse(fresh.isCursorKeysApplicationMode)
        assertFalse(fresh.isMouseTrackingActive)
        assertEquals("history", fresh.getSelectedText(0, -1, 39, -1))
        assertEquals("new", fresh.getSelectedText(0, 0, 39, 0))
        assertFalse(fresh.screen.transcriptText.contains("private"))
    }

    @Test fun restartReflowsNormalRowsWithTheSavedCursorAfterAlternateResize() {
        val old = newEmulator(text = "entire normal row\r\n\u001b[?1049hprivate\u001b]0;unfinished")
        old.resize(30, 8)
        val fresh = newEmulator(30)
        fresh.restoreScrollback(old)
        assertEquals("entire normal row", fresh.getSelectedText(0, -1, 29, -1))
        assertFalse(fresh.screen.transcriptText.contains("private"))
    }

    @Test fun restartReflowsTextToTheRightOfTheSavedCursor() {
        for (width in listOf(12, 48)) {
            val old = newEmulator(text = "first\r\ncomplete saved row\r\u001b[?1049hprivate")
            old.resize(width, 8)
            val fresh = newEmulator(width)
            fresh.restoreScrollback(old)
            assertEquals("first\ncomplete saved row", fresh.screen.transcriptText.trim())
            assertFalse(fresh.isAlternateBufferActive)
        }
    }
}
