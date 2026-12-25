// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.view.accessibility.AccessibilityNodeInfo
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TerminalTestCase.MockTerminalOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenTextTest {
    private fun screen(columns: Int, rows: Int, output: String): TerminalEmulator {
        val emulator = TerminalEmulator(MockTerminalOutput(), columns, rows, 200, object : TerminalSessionClient {})
        val bytes = output.toByteArray()
        emulator.append(bytes, bytes.size)
        return emulator
    }

    @Test fun trailingBlanksGoAndBlankLinesBetweenTextStay() {
        assertEquals("a\n\nb", screen(10, 6, "a  \r\n\r\nb  \r\n").visibleText(0))
        assertEquals("", screen(10, 6, "").visibleText(0))
    }

    @Test fun wrappedRowsAreOneLine() {
        assertEquals("abcdefghijkl\nnext", screen(5, 6, "abcdefghijkl\r\nnext").visibleText(0))
        assertEquals("abcd efgh", screen(5, 6, "abcd efgh").visibleText(0))
    }

    @Test fun fullRowEndedByANewlineIsNotJoined() {
        assertEquals("abcde\nfgh", screen(5, 6, "abcde\r\nfgh").visibleText(0))
    }

    @Test fun wrapFlagLeftOnAnErasedRowIsIgnored() {
        assertEquals("one\ntwo", screen(5, 6, "abcdefg\u001b[H\u001b[2Jone\r\ntwo").visibleText(0))
    }

    @Test fun wideAndCombiningCharactersStayWhole() {
        assertEquals("e\u0301 漢字 \uD83D\uDE00.", screen(20, 3, "e\u0301 漢字 \uD83D\uDE00.").visibleText(0))
        // The second wide character does not fit in the last cell of the first row.
        assertEquals("ab漢字x", screen(5, 3, "ab漢字x").visibleText(0))
    }

    @Test fun concealedTextIsBlank() {
        assertEquals("pin       ok", screen(20, 3, "pin \u001b[8m12漢\u001b[0m  ok").visibleText(0))
    }

    @Test fun scrolledViewShowsTheTranscript() {
        val emulator = screen(10, 3, "l1\r\nl2\r\nl3\r\nl4\r\nl5\r\nl6")
        assertEquals("l4\nl5\nl6", emulator.visibleText(0))
        assertEquals("l2\nl3\nl4", emulator.visibleText(-2))
    }

    @Test fun lineStartFindsTheFirstWrappedRow() {
        val emulator = screen(5, 6, "one\r\nabcdefghijkl")
        assertEquals(1, emulator.lineStart(3))
        val line = emulator.lineAt(1)
        assertEquals("abcdefghijkl", line.text)
        assertEquals(3, line.end)
    }

    @Test fun fullScreenProgramReplacesTheText() {
        val emulator = screen(10, 3, "shell\u001b[?1049h\u001b[Heditor")
        assertEquals("editor", emulator.visibleText(0))
    }

    @Test fun scrollingStopsAtBothEndsAndIsLeftToFullScreenPrograms() {
        val live = ScrollRange(topRow = 0, transcriptRows = 5, programScrolls = false)
        assertTrue(live.back); assertFalse(live.forward)
        val middle = ScrollRange(topRow = -2, transcriptRows = 5, programScrolls = false)
        assertTrue(middle.back); assertTrue(middle.forward)
        val oldest = ScrollRange(topRow = -5, transcriptRows = 5, programScrolls = false)
        assertFalse(oldest.back); assertTrue(oldest.forward)
        val program = ScrollRange(topRow = -2, transcriptRows = 5, programScrolls = true)
        assertFalse(program.back); assertFalse(program.forward)
    }

    @Test fun readsByLineSkippingBlankLines() {
        val text = "one two\n\nthree"
        fun step(from: Int, forward: Boolean) =
            TextSteps.step(text, AccessibilityNodeInfo.MOVEMENT_GRANULARITY_LINE, from, forward)?.let { text.substring(it) }
        assertEquals("one two", step(0, true))
        assertEquals("three", step(7, true))
        assertNull(step(text.length, true))
        assertEquals("three", step(text.length, false))
        assertEquals("one two", step(9, false))
        assertNull(step(0, false))
        // The screen got shorter since the last step.
        assertNull(step(100, true))
    }

    @Test fun readingContinuesOnTheSameLineWhenOutputScrolls() {
        fun follow(old: String, position: Int, text: String) = TextSteps.follow(old, position, text)
        assertEquals(3, follow("a\nb\nc", 3, "a\nb\nc"))
        // One line scrolled off: the end of "b" is now on the first line.
        assertEquals(1, follow("a\nb\nc", 3, "b\nc\nd"))
        assertEquals(5, follow("a\nb\n$", 5, "a\nb\n$ ls"))
        // Half of a wrapped first line scrolled off.
        assertEquals(5, follow("abcdefghij\nx", 10, "fghij\nx\ny"))
        // A line above was rewritten in place.
        assertEquals(7, follow("10%\nlog\n$", 7, "20%\nlog\n$"))
        // Nothing that was read is left.
        assertEquals(-1, follow("a\nb", 3, "x\ny"))
        assertEquals(-1, follow("a\nb", 3, ""))
    }

    @Test fun readsByWordAndCharacter() {
        fun step(text: String, granularity: Int, from: Int, forward: Boolean) =
            TextSteps.step(text, granularity, from, forward)?.let { text.substring(it) }
        val word = AccessibilityNodeInfo.MOVEMENT_GRANULARITY_WORD
        assertEquals("one", step("one two", word, 0, true))
        assertEquals("two", step("one two", word, 3, true))
        assertEquals("one", step("one two", word, 4, false))
        val character = AccessibilityNodeInfo.MOVEMENT_GRANULARITY_CHARACTER
        assertEquals("e\u0301", step("e\u0301x", character, 0, true))
        assertEquals("b", step("a\nb", character, 1, true))
        assertNull(step("a", character, 1, true))
    }
}
