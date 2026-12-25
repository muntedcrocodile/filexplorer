// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import com.termux.terminal.TerminalEmulator
import org.junit.Assert.*
import org.junit.Test

/** The last resort when the emulator throws. A listener that throws on BEL stands in for the unknown defect. */
class TerminalRecoveryTest {
    private class FakeTransport : TerminalTransport {
        private lateinit var onOutput: (ByteArray, Int) -> Unit
        lateinit var exit: (Int) -> Unit
        override fun start(cols: Int, rows: Int, onOutput: (bytes: ByteArray, length: Int) -> Unit, onExit: (code: Int) -> Unit) {
            this.onOutput = onOutput
            exit = onExit
        }
        override fun write(bytes: ByteArray, offset: Int, length: Int) {}
        override fun resize(cols: Int, rows: Int) {}
        override fun close() {}
        fun output(text: String) = text.toByteArray().let { onOutput(it, it.size) }
    }

    private val program = FakeTransport()
    private val session = TerminalSession(60, 10).apply {
        post = { it.run() }
        clock = { 0L }
        attach(program)
    }
    private val text get() = session.emulator.screen.transcriptText

    @Test fun shellAndScreenSurviveAnEmulatorThatThrows() {
        session.addListener(object : TerminalSession.Listener {
            override fun onBell() { throw IllegalStateException("private") }
        })
        program.output("before\r\n")
        program.output("\u0007")
        assertTrue(session.isRunning)
        program.output("after")
        assertTrue(text, text.contains("before"))
        assertEquals(text, 1, text.split(NOTICE).size - 1)
        assertTrue(text, text.contains("after"))
        assertFalse(text, text.contains("private"))
        program.exit(0)
        assertEquals(0, session.exitCode)
    }

    @Test fun recoveryDropsTheModesAndTitleOfTheFailedEmulator() {
        val titles = mutableListOf<String?>()
        session.addListener(object : TerminalSession.Listener {
            override fun onBell() { throw IllegalStateException() }
            override fun onTitleChanged(title: String?) { titles += title }
        })
        program.output("before\r\n\u001b]0;title\u001b\\\u001b[?1049h\u001b[?1h\u001b[2;3r")
        program.output("\u0007")
        assertFalse(session.emulator.isAlternateBufferActive)
        assertFalse(session.emulator.isCursorKeysApplicationMode)
        assertEquals(listOf("title", null), titles)
        assertTrue(text, text.contains("before") && text.contains(NOTICE))
    }

    @Test fun failingNoticeIsNotRetried() {
        // The title callback runs between the reset and the notice.
        session.addListener(object : TerminalSession.Listener {
            override fun onBell() { throw IllegalStateException() }
            override fun onTitleChanged(title: String?) { if (title == null) throw IllegalStateException() }
        })
        program.output("before\r\n\u001b]0;title\u001b\\")
        program.output("\u0007")
        program.output("after")
        assertTrue(session.isRunning)
        assertTrue(text, text.contains("before") && text.contains("after"))
        assertFalse(text, text.contains(NOTICE))
    }

    @Test fun failingResetIsTriedTwiceAtMost() {
        // Every new emulator reports its colours while it is being constructed.
        var armed = false
        var updates = 0
        session.addListener(object : TerminalSession.Listener {
            override fun onBell() { armed = true; throw IllegalStateException() }
            override fun onScreenUpdated() {
                if (armed && ++updates <= 2) throw IllegalStateException()
            }
            override fun onEmulatorReplaced() = fail("nothing was replaced")
        })
        program.output("before\r\n")
        program.output("\u0007")
        assertEquals("two failed resets, then the usual redraw", 3, updates)
        armed = false
        program.output("after")
        assertTrue(session.isRunning)
        assertTrue(text, text.contains("before") && text.contains("after"))
    }

    /** The view's input connection belongs to one emulator, so typing depends on this. */
    @Test fun listenersLearnOnceThatTheEmulatorWasReplaced() {
        var failNextUpdate = false
        val replaced = mutableListOf<TerminalEmulator>()
        session.addListener(object : TerminalSession.Listener {
            override fun onBell() { throw IllegalStateException() }
            override fun onScreenUpdated() {
                if (failNextUpdate) { failNextUpdate = false; throw IllegalStateException() }
            }
            override fun onEmulatorReplaced() { replaced += session.emulator }
        })
        val first = session.emulator
        program.output("fine")
        assertEquals(0, replaced.size)
        program.output("\u0007")
        assertEquals(1, replaced.size)
        assertNotSame(first, replaced[0])
        // Now the first new emulator fails too, while it is being constructed.
        failNextUpdate = true
        program.output("\u0007")
        assertEquals(2, replaced.size)
        assertFalse(failNextUpdate)
        assertNotSame(replaced[0], replaced[1])
        assertSame(session.emulator, replaced[1])
    }

    /** Does what the view does for its announcer. Without the restart, the notice is lost behind the full-screen program. */
    @Test fun restartedAnnouncerSaysTheNoticeAndWhatFollows() {
        val announcer = OutputAnnouncer().apply { start(session.emulator) }
        session.addListener(object : TerminalSession.Listener {
            override fun onBell() { throw IllegalStateException() }
            override fun onScreenUpdated() {
                val emulator = session.emulator
                announcer.onOutput(emulator, emulator.scrollCounter)
                emulator.clearScrollCounter()
            }
            override fun onEmulatorReplaced() = announcer.start(session.emulator)
        })
        fun heard(output: String): String? {
            program.output(output)
            announcer.collect(session.emulator)
            return announcer.take()
        }
        assertEquals("before", heard("before\r\n"))
        assertNull(heard("\u001b[?1049htext"))
        assertEquals(NOTICE, heard("\u0007"))
        assertEquals("after", heard("after\r\n"))
    }

    @Test fun appNoticesSurviveAnEmulatorThatThrows() {
        session.addListener(object : TerminalSession.Listener {
            override fun onBell() { throw IllegalStateException() }
        })
        session.printNotice("\u0007")
        session.printNotice("later")
        assertTrue(text, text.contains(NOTICE) && text.contains("later"))
    }

    private companion object {
        const val NOTICE = "[Terminal reset: some output could not be shown]"
    }
}
