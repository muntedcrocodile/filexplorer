// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TerminalTestCase.MockTerminalOutput
import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalReflowTest {
    private val long = "x".repeat(30)

    /** Ends a text with the cursor on an empty row: a resize drops what is right of the cursor. */
    private val away = "\u001b[8;1H"

    private fun widened(text: String): String {
        val emulator = TerminalEmulator(MockTerminalOutput(), 20, 8, 200, object : TerminalSessionClient {})
        val bytes = text.toByteArray()
        emulator.append(bytes, bytes.size)
        emulator.resize(40, 8)
        return emulator.screen.transcriptText.trim()
    }

    @Test fun aClearedScreenDoesNotJoinNewLines() =
        assertEquals("one\ntwo", widened("$long\u001b[H\u001b[2Jone\r\ntwo"))

    @Test fun aLineErasedToItsEndIsNotJoined() =
        assertEquals("one\ntwo", widened("$long\u001b[H\u001b[Jone\r\ntwo"))

    @Test fun rowsUsedAgainAfterAFullScrollbackAreNotJoined() {
        val lines = (1..400).map { "line $it" }
        assertEquals(lines.takeLast(20), widened("$long\r\n" + lines.joinToString("\r\n")).lines().takeLast(20))
    }

    @Test fun aDeletedRowTakesItsMarkAlong() =
        assertEquals("${"x".repeat(10)}\none\ntwo", widened("$long\r\none\r\ntwo\u001b[H\u001b[M$away"))

    @Test fun aLineMovedDownIsStillJoined() =
        assertEquals("top\n$long\nnext", widened("$long\r\nnext\u001b[H\u001b[Ltop"))

    /** The second half leaves the scroll region, so the first half must not be joined with the row below the region. */
    @Test fun halfALineLeftInAScrollRegionIsNotJoined() =
        assertEquals("top\n${"x".repeat(20)}\nnext", widened("$long\r\nnext\u001b[1;2r\u001b[H\u001bMtop"))

    @Test fun erasingTheStartOfALineKeepsItJoined() =
        assertEquals(" ".repeat(5) + "x".repeat(25), widened("first\r\n$long\u001b[2;5H\u001b[1K$away").removePrefix("first\n"))

    @Test fun aClearedAlternateScreenDoesNotJoinNewLines() =
        assertEquals("one\ntwo", widened("\u001b[?1049h\u001b[H$long\u001b[?1049l\u001b[?1049h\u001b[Hone\r\ntwo"))

    @Test fun theAlternateScreenLeavesTheLinesBelowItAlone() =
        assertEquals("$long\nnext", widened("$long\r\nnext\u001b[?1049h\u001b[H\u001b[2Jother\u001b[?1049l"))

    @Test fun narrowerAndWiderAgainGivesTheSameLines() {
        val emulator = TerminalEmulator(MockTerminalOutput(), 20, 8, 200, object : TerminalSessionClient {})
        val lines = (1..300).map { "$it:" + "y".repeat(it % 50) }
        val bytes = lines.joinToString("\r\n").toByteArray()
        emulator.append(bytes, bytes.size)
        for (columns in listOf(9, 60, 13, 80)) emulator.resize(columns, 8)
        assertEquals(lines.takeLast(20), emulator.screen.transcriptText.trim().lines().takeLast(20))
    }

    private val half = "x".repeat(20)

    /** The first half is above the cursor or the scroll region, and the second half moves away from it. */
    @Test fun theRowAboveMovedRowsIsNotJoined() {
        assertEquals("$half\nnext", widened("$long\r\nnext\u001b[2H\u001b[M$away"))
        assertEquals("$half\nnew\n${"x".repeat(10)}\nnext", widened("$long\r\nnext\u001b[2H\u001b[Lnew$away"))
        assertEquals("$half\nnew\n${"x".repeat(10)}", widened("$long\u001b[2;4r\u001b[2H\u001bMnew\u001b[r$away"))
        assertEquals("$half\nnew\n${"x".repeat(10)}", widened("$long\u001b[2;4r\u001b[T\u001b[2Hnew\u001b[r$away"))
        assertEquals("$half\nnext", widened("$long\r\nnext\u001b[2;4r\u001b[S\u001b[r$away").removePrefix("${"x".repeat(10)}\n"))
    }

    @Test fun theLastRowInTheScrollbackIsNotJoinedWithAnInsertedOne() {
        val filled = "$long\r\n" + (3..8).joinToString("\r\n") { "$it" } + "\r\nlast" // The first half has just left the screen.
        assertEquals("$half\nnew", widened("$filled\u001b[H\u001b[Lnew$away").lines().take(2).joinToString("\n"))
    }

    @Test fun erasingCharactersUpToTheEndSeparatesTheRow() =
        assertEquals("one\nxxxxxxxxxx", widened("$long\u001b[Hone\u001b[30X$away"))

    @Test fun textRightOfTheCursorIsKept() {
        assertEquals("printed line\nnext", widened("printed line\r\nnext\u001b[H"))
        assertEquals("progress 10%", widened("progress 10%\r"))
        assertEquals(long, widened("$long\u001b[1;5H"))
    }

    @Test fun theCursorKeepsItsPlaceInTheText() {
        val emulator = TerminalEmulator(MockTerminalOutput(), 20, 8, 200, object : TerminalSessionClient {})
        val bytes = "one two three 4.\u001b[1;13H".toByteArray() // On the last e of "three".
        emulator.append(bytes, bytes.size)
        emulator.resize(10, 8)
        assertEquals(listOf(1, 2), listOf(emulator.cursorRow, emulator.cursorCol))
        assertEquals("one two three 4.", emulator.screen.transcriptText.trim())
    }

    @Test fun insertingAndDeletingBelowTheScrollRegionMovesNothing() {
        for (command in listOf("L", "M"))
            assertEquals(command, long, widened("\u001b[3H$long\u001b[1;2r\u001b[4H\u001b[$command\u001b[r$away"))
    }

    /** The cursor is on the first row of a full screen, and the text right of it takes another row when narrower. */
    private fun narrowedWithCursorOnTop(start: String): TerminalEmulator {
        val emulator = TerminalEmulator(MockTerminalOutput(), 20, 8, 200, object : TerminalSessionClient {})
        val bytes = "${start}one two three 4.\r\n${(2..8).joinToString("\r\n") { "row $it" }}\u001b[1;3H".toByteArray()
        emulator.append(bytes, bytes.size)
        emulator.resize(10, 8)
        return emulator
    }

    @Test fun theAlternateScreenKeepsItsFirstRowAndCursor() {
        val emulator = narrowedWithCursorOnTop("\u001b[?1049h\u001b[H")
        assertEquals("one\nrow 2", emulator.screen.transcriptText.lines().take(2).joinToString("\n"))
        assertEquals(listOf(0, 2), listOf(emulator.cursorRow, emulator.cursorCol))
    }

    @Test fun theNormalScreenKeepsTheTextInTheScrollback() =
        assertEquals("one two three 4.\nrow 2", narrowedWithCursorOnTop("").screen.transcriptText.lines().take(2).joinToString("\n"))

    @Test fun aWrappedLineIsStillJoined() = assertEquals("$long\nnext", widened("$long\r\nnext"))
}
