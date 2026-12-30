// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import org.junit.Assert.*
import org.junit.Test

class SideKeysTest {
    /** Letters 8 wide with 4 on both sides, keys of 48, rows of at least 34: a screen with one pixel per dp. */
    private fun columns(width: Int) = (width - 8) / 8
    private fun beside(width: Int, height: Int, margin: Int = 30) = keysFitBeside(width, height, margin + 5 * 48, 2 * 34, ::columns)

    @Test fun keysStandBesideTheTextOnAPhoneOnItsSide() {
        assertTrue(beside(810, 104))
        assertTrue(beside(704, 86)) // A small phone.
    }

    @Test fun keysStayBelowWithoutRoomForThemOrForTheText() {
        assertFalse("a split screen", beside(423, 104))
        assertFalse("a notice above the text of a small phone", beside(704, 60))
        assertFalse(beside(704, 0))
        val least = 30 + 5 * 48 + LEAST_COLUMNS * 8 + 8
        assertTrue(beside(least, 2 * 34))
        assertFalse(beside(least - 1, 2 * 34))
        assertFalse(beside(least, 2 * 34 - 1))
    }

    @Test fun keysKeepOutOfTheBackAreaWhereverTheCameraIs() {
        assertEquals(30, keysMargin(gesture = 30, safe = 0, least = 4))
        assertEquals(30, keysMargin(gesture = 66, safe = 36, least = 4)) // Camera on the side of the keys.
        assertEquals(4, keysMargin(gesture = 0, safe = 48, least = 4)) // Three buttons there.
        assertEquals(4, keysMargin(gesture = 0, safe = 0, least = 4))
    }

    @Test fun keysAreOnTheRightUntilTheUserChoosesLeft() {
        assertEquals(KeySide.RIGHT, keySide(null))
        assertEquals(KeySide.RIGHT, keySide("TOP"))
        for (side in KeySide.entries) assertEquals(side, keySide(side.name))
    }

    @Test fun theShellHearsOneNewSizePerChangeAndKeepsItsLines() {
        val sizes = mutableListOf<Pair<Int, Int>>()
        lateinit var output: (ByteArray, Int) -> Unit
        val session = TerminalSession(100, 14).apply {
            post = { it.run() }
            attach(object : TerminalTransport {
                override fun start(cols: Int, rows: Int, onOutput: (bytes: ByteArray, length: Int) -> Unit, onExit: (code: Int) -> Unit) { output = onOutput }
                override fun write(bytes: ByteArray, offset: Int, length: Int) {}
                override fun resize(cols: Int, rows: Int) { sizes += cols to rows }
                override fun close() {}
            })
        }
        val text = (1..9).joinToString("\r\n") { "line $it" } + "\r\n~ % ls"
        output(text.toByteArray(), text.length)
        repeat(5) { session.resize(67, 6) } // Every layout while the keyboard slides in has the same size.
        assertEquals(listOf(67 to 6), sizes)
        repeat(5) { session.resize(100, 14) }
        assertEquals(listOf(67 to 6, 100 to 14), sizes)
        assertEquals(text.replace("\r\n", "\n"), session.emulator.screen.transcriptText.trim())
        session.close()
    }
}
