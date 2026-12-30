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

    private val prompt = "\u001b]133;A;click_events=1\u001b\\> \u001b]133;B\u001b\\"

    /** A shell like fish waits with [command] typed. After a resize it goes up by the rows it drew before and draws again. */
    private fun turned(output: String, command: String, from: Int, sizes: List<Pair<Int, Int>>): String {
        var columns = from
        val emulator = TerminalEmulator(MockTerminalOutput(), columns, 8, 200, object : TerminalSessionClient {})
        fun show(text: String) = text.toByteArray().let { emulator.append(it, it.size) }
        show("$output$prompt$command")
        for ((width, height) in sizes) {
            emulator.resize(width, height)
            val up = (2 + command.length - 1) / columns
            show("\r" + "\u001b[A".repeat(up) + "\u001b[J$prompt$command")
            columns = width
        }
        return emulator.screen.transcriptText.trim()
    }

    @Test fun aPromptThatTakesFewerRowsLeavesTheOutputAboveIt() =
        assertEquals("one\nlast\n> $long", turned("one\r\nlast\r\n", long, 20, listOf(40 to 8)))

    @Test fun aPromptThatTakesMoreRowsIsNotShownTwice() {
        assertEquals("one\nlast\n> $long", turned("one\r\nlast\r\n", long, 40, listOf(20 to 8)))
        assertEquals("one\nlast\n> $long", turned("one\r\nlast\r\n", long, 20, listOf(9 to 8, 20 to 8)))
    }

    @Test fun aPromptHigherThanTheNewScreenIsNotLeftInTheScrollback() {
        for (size in listOf(20 to 3, 19 to 3, 20 to 4))
            assertEquals("one\nlast\n> ${"x".repeat(70)}", turned("one\r\nlast\r\n", "x".repeat(70), 20, listOf(size)))
    }

    @Test fun aPromptThatStartsInTheScrollbackLeavesTheOutputAboveIt() {
        val command = "x".repeat(170) // Nine rows on a screen of eight.
        for (size in listOf(40 to 8, 40 to 12, 90 to 8))
            assertEquals("$size", "one\nlast\n> $command", turned("one\r\nlast\r\n", command, 20, listOf(size)))
    }

    /** The screen gets low and high again before the shell draws. It still goes up by the rows of the first size. */
    @Test fun aPromptThatIsNotDrawnBetweenTwoSizesKeepsAllItsRows() {
        val command = "x".repeat(70)
        for (between in listOf(20 to 3, 40 to 2, 9 to 3)) {
            val emulator = TerminalEmulator(MockTerminalOutput(), 20, 8, 200, object : TerminalSessionClient {})
            fun show(text: String) = text.toByteArray().let { emulator.append(it, it.size) }
            show("one\r\nlast\r\n$prompt$command")
            emulator.resize(between.first, between.second)
            emulator.resize(40, 8)
            show("\r" + "\u001b[A".repeat(3) + "\u001b[J$prompt$command")
            assertEquals("$between", "one\nlast\n> $command", emulator.screen.transcriptText.trim())
        }
    }

    /** The last row scrolls the prompt away. The shell goes back to it, reaches only the top, and counts from there. */
    @Test fun aPromptThatTheShellCouldNotReachIsNotShownTwice() {
        for (job in listOf("", "job done\r\n")) {
            val emulator = TerminalEmulator(MockTerminalOutput(), 20, 4, 200, object : TerminalSessionClient {})
            fun show(text: String) = text.toByteArray().let { emulator.append(it, it.size) }
            show("one\r\nlast\r\n$prompt${"x".repeat(90)}\r\u001b[4A$job")
            emulator.resize(40, 8)
            show("\r\u001b[J$prompt${"x".repeat(90)}")
            val shown = emulator.screen.transcriptText.trim()
            if (job.isEmpty()) assertEquals("one\nlast\n> ${"x".repeat(90)}", shown)
            else assertEquals(shown, 1, shown.lines().count { it.startsWith("job done") })
        }
    }

    /** fish fills the row of an unfinished line with blanks, so that its prompt starts a new row. */
    @Test fun aPromptIsNotJoinedWithAnUnfinishedLine() =
        assertEquals("one\nlast\n> ", turned("one\r\nlast${" ".repeat(17)}\r \r", "", 20, listOf(40 to 8)).lines().joinToString("\n") { it.trimEnd() } + " ")

    @Test fun theOutputOfACommandIsJoinedAgain() {
        assertEquals("> run\n$long", widened("${prompt}run\r\n\u001b]133;C;cmdline_url=run\u001b\\$long"))
        // Not every shell says where a command starts, so a prompt without the mark of fish does not count.
        assertEquals("> run\n$long", widened("\u001b]133;A\u001b\\> run\r\n$long"))
    }

    @Test fun aPromptThatNobodyDrawsAgainIsJoinedAgain() {
        val emulator = TerminalEmulator(MockTerminalOutput(), 20, 8, 200, object : TerminalSessionClient {})
        val bytes = "$prompt$long".toByteArray()
        emulator.append(bytes, bytes.size)
        emulator.promptEnded()
        emulator.resize(40, 8)
        assertEquals("> $long", emulator.screen.transcriptText.trim())
    }

    @Test fun aWrappedLineIsStillJoined() = assertEquals("$long\nnext", widened("$long\r\nnext"))
}
