// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TerminalTestCase.MockTerminalOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OutputAnnouncerTest {
    private class Terminal(columns: Int = 20, rows: Int = 6, history: Int = 1000) {
        val emulator = TerminalEmulator(MockTerminalOutput(), columns, rows, history, object : TerminalSessionClient {})
        val announcer = OutputAnnouncer().apply { start(emulator) }

        fun print(output: String) {
            val bytes = output.toByteArray()
            emulator.append(bytes, bytes.size)
            announcer.onOutput(emulator, emulator.scrollCounter)
            emulator.clearScrollCounter()
        }

        fun heard(): String? {
            announcer.collect(emulator)
            return announcer.take()
        }

        fun heard(output: String): String? {
            print(output)
            return heard()
        }
    }

    @Test fun commandOutputIsSaidOnceWithThePrompts() {
        val t = Terminal()
        assertEquals("$", t.heard("$ "))
        assertNull(t.heard("ls"))
        assertEquals("ls\na\nb\n$", t.heard("\r\na\r\nb\r\n$ "))
        assertNull(t.heard())
    }

    @Test fun repeatedOutputIsSaidAgain() {
        val t = Terminal()
        t.heard("$ date\r\nmonday\r\n$ ")
        assertEquals("date\nmonday\n$", t.heard("date\r\nmonday\r\n$ "))
    }

    @Test fun whatIsOnTheScreenAtTheStartIsNotSaid() {
        val t = Terminal()
        t.print("old\r\n$ ")
        t.announcer.start(t.emulator)
        assertEquals("new", t.heard("\r\nnew\r\n"))
    }

    @Test fun inputWithoutEchoStaysSilent() {
        val t = Terminal()
        assertEquals("Password:", t.heard("Password: "))
        // The program reads the password and prints nothing.
        assertNull(t.heard())
        assertEquals("welcome\n$", t.heard("\r\nwelcome\r\n$ "))
    }

    @Test fun progressOnOneLineIsSaidAtTheStartAndTheEnd() {
        val t = Terminal()
        assertEquals("10%", t.heard("10%"))
        for (percent in 20..90 step 10) assertNull(t.heard("\r$percent%"))
        assertEquals("100%\ndone", t.heard("\r100%\r\ndone\r\n"))
    }

    @Test fun redrawingPartOfTheScreenIsSilent() {
        val t = Terminal()
        t.heard("jobs\r\none 1%\r\ntwo 1%\r\n")
        assertNull(t.heard("\u001b[2Aone 50%\r\ntwo 50%\r\n"))
        // A look in the middle of a redraw does not make the rest new.
        assertNull(t.heard("\u001b[2Aone 90%"))
        assertNull(t.heard("\r\ntwo 90%\r\n"))
        assertEquals("done", t.heard("done\r\n"))
    }

    @Test fun clearedScreenSaysOnlyWhatIsNew() {
        val t = Terminal()
        t.heard("old\r\n$ ")
        assertEquals("fresh", t.heard("clear\r\n\u001b[H\u001b[2Jfresh\r\n$ "))
        assertEquals("a\nb\nc", t.heard("clear\r\n\u001b[H\u001b[2Ja\r\nb\r\nc\r\n$ "))
        assertNull(t.heard("clear\r\n\u001b[H\u001b[2J$ "))
        assertEquals("next\n$", t.heard("\r\nnext\r\n$ "))
    }

    @Test fun programThatKeepsRedrawingEverythingIsSaidOnce() {
        val t = Terminal()
        t.heard("tick 1\r\n")
        assertEquals("tick 2", t.heard("\u001b[Htick 2\r\n"))
        assertNull(t.heard("\u001b[Htick 3\r\n"))
        assertNull(t.heard("\u001b[Htick 4\r\n"))
    }

    @Test fun wrappedLineIsSaidWhole() {
        val t = Terminal(columns = 10)
        assertEquals("abcdefghijklmno\n$", t.heard("abcdefghijklmno\r\n$ "))
    }

    @Test fun scrolledOutputIsSaidOnce() {
        val t = Terminal(rows = 4)
        t.heard("1\r\n2\r\n3\r\n4\r\n")
        assertEquals("5\n6\n7\n8", t.heard("5\r\n6\r\n7\r\n8\r\n"))
        assertNull(t.heard())
    }

    @Test fun fastOutputIsCutToTheNewestLines() {
        val t = Terminal()
        val text = t.heard((1..500).joinToString("") { "line $it\r\n" } + "$ ")!!
        assertTrue(text, text.startsWith("463 earlier lines not read\nline 464\n"))
        assertTrue(text, text.endsWith("line 500\n$"))
        assertNull(t.heard())
    }

    @Test fun outputBeyondTheTranscriptIsCounted() {
        val t = Terminal(history = 100)
        val text = t.heard((1..500).joinToString("") { "line $it\r\n" } + "$ ")!!
        assertTrue(text, text.startsWith("463 earlier lines not read\nline 464\n"))
    }

    @Test fun longLineIsCut() {
        val t = Terminal()
        val text = t.heard("x".repeat(1000) + "\r\n$ ")!!
        assertEquals("x".repeat(OutputAnnouncer.MAX_CHARS - 1) + "…\n$", text)
    }

    @Test fun fullScreenProgramIsSilentAndThePromptAfterItIsSaid() {
        val t = Terminal()
        t.heard("$ ")
        assertNull(t.heard("less\r\n\u001b[?1049h\u001b[Hpage one"))
        assertNull(t.heard("\u001b[2J\u001b[H" + (1..20).joinToString("\r\n")))
        assertEquals("$", t.heard("\u001b[?1049l$ "))
        assertEquals("ls\nfile\n$", t.heard("ls\r\nfile\r\n$ "))
    }

    @Test fun startingInsideAFullScreenProgramStillFindsThePrompt() {
        val t = Terminal()
        t.print("$ vi\r\n\u001b[?1049h\u001b[Htext")
        val announcer = OutputAnnouncer().apply { start(t.emulator) }
        t.print("\u001b[?1049l$ ")
        announcer.onOutput(t.emulator, 0)
        announcer.collect(t.emulator)
        assertEquals("$", announcer.take())
    }

    @Test fun outputBeforeAResizeIsKept() {
        val t = Terminal()
        t.heard("$ ")
        t.print("ls\r\nfile\r\n$ ")
        t.announcer.collect(t.emulator)
        t.emulator.resize(10, 5)
        t.announcer.skipToNow(t.emulator)
        assertEquals("ls\nfile\n$", t.heard())
        assertEquals("ok", t.heard("\r\nok\r\n"))
    }

    @Test fun separatorsAreNotSaid() {
        assertEquals("title\ntext", Terminal().heard("title\r\n----------\r\ntext\r\n"))
    }

    @Test fun restOfALineStartsAtAWord() {
        assertEquals("git status", OutputAnnouncer.unheard("$ gi", "$ git status"))
        assertEquals(" done", OutputAnnouncer.unheard("Copying...", "Copying... done"))
        assertEquals("", OutputAnnouncer.unheard("$ ls", "$ ls"))
        assertEquals("other", OutputAnnouncer.unheard("$ ls", "other"))
    }

    @Test fun announcementsAreSpacedByTheirLength() {
        val pacer = AnnouncementPacer()
        assertEquals(200L, pacer.delay(10_000))
        pacer.announced(10_000, chars = 5)
        assertEquals(1_000L, pacer.delay(10_000))
        assertEquals(200L, pacer.delay(10_950))
        assertFalse(pacer.hurry())
        pacer.announced(20_000, chars = 300)
        assertEquals(15_000L, pacer.delay(20_000))
        assertTrue(pacer.hurry())
        assertEquals(1_000L, pacer.delay(20_000))
        assertFalse(pacer.hurry())
    }
}
