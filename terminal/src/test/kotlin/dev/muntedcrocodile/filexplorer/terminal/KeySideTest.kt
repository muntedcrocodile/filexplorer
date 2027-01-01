// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import dev.muntedcrocodile.filexplorer.terminal.TerminalKeys.Extra
import org.junit.Assert.*
import org.junit.Test

class KeySideTest {
    private fun labels(side: KeySide, more: Boolean) = side.rows.map { row ->
        row.map { it.shown(more)?.label ?: if (it == SideKey.MORE) ExtraKeysView.MORE_KEY else ExtraKeysView.MENU_KEY }
    }

    @Test fun keysStandInTheAgreedOrder() {
        assertEquals(listOf(listOf("ESC", "CTRL", "ALT", "↑", "•••"), listOf("TAB", ">_", "←", "↓", "→")), labels(KeySide.RIGHT, more = false))
        assertEquals(listOf(listOf("/", "CTRL", "ALT", "PGUP", "•••"), listOf("-", ">_", "HOME", "PGDN", "END")), labels(KeySide.RIGHT, more = true))
        assertEquals(listOf(listOf("•••", "↑", "ESC", "CTRL", "ALT"), listOf("←", "↓", "→", "TAB", ">_")), labels(KeySide.LEFT, more = false))
        assertEquals(listOf(listOf("•••", "PGUP", "/", "CTRL", "ALT"), listOf("HOME", "PGDN", "END", "-", ">_")), labels(KeySide.LEFT, more = true))
    }

    @Test fun everyKeyOfTheStripIsReachableOnceOnBothSides() {
        for (side in KeySide.entries) {
            val places = side.rows.flatten()
            assertEquals(SideKey.entries.toSet(), places.toSet())
            assertEquals(SideKey.entries.size, places.size)
            assertEquals(Extra.entries.sorted(), places.flatMap { listOfNotNull(it.key, it.second) }.sorted())
        }
    }

    @Test fun anArmedModifierWorksOnTheSecondKeys() {
        val latch = ModifierLatch()
        latch.tap(Extra.CTRL)
        // The places of the modifiers do not change, and the second keys take the modifier like the first.
        for (key in listOf(SideKey.CTRL, SideKey.ALT)) assertEquals(key.shown(false), key.shown(true))
        assertTrue(latch.ctrlActive)
        assertEquals("\u001b[1;5F", TerminalKeys.encodeExtra(SideKey.RIGHT.shown(more = true)!!, latch.ctrlActive, latch.altActive, false, false))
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
