// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import org.junit.Assert.*
import org.junit.Test

/** Output that is slow to process must leave room for input and drawing on the main thread. */
class TerminalFeedTest {
    private val posted = ArrayDeque<Runnable>()
    private var now = 0L
    private lateinit var emit: (ByteArray, Int) -> Unit
    private lateinit var finish: (Int) -> Unit
    private val exits = mutableListOf<Int>()

    /** Every look at the clock takes longer than the whole budget. */
    private val session = TerminalSession(60, 10).apply {
        post = { posted.addLast(it) }
        clock = { now += 20; now }
        addListener(object : TerminalSession.Listener {
            override fun onExit(code: Int) { exits.add(code) }
        })
        attach(object : TerminalTransport {
            override fun start(cols: Int, rows: Int, onOutput: (bytes: ByteArray, length: Int) -> Unit, onExit: (code: Int) -> Unit) {
                emit = onOutput
                finish = onExit
            }
            override fun write(bytes: ByteArray, offset: Int, length: Int) {}
            override fun resize(cols: Int, rows: Int) {}
            override fun close() {}
        })
    }
    private val shown get() = session.emulator.screen.transcriptText.count { it == 'x' }

    private fun send(count: Int) = emit("x".repeat(count).toByteArray(), count)
    private fun runNext() = posted.removeFirst().run()

    @Test fun oneTurnTakesOnlyASliceOfTheOutput() {
        send(4096)
        assertEquals(1, posted.size)
        runNext()
        assertTrue("shown: $shown", shown in 1..1024)
        assertEquals("the rest waits for the next turn", 1, posted.size)
        while (posted.isNotEmpty()) runNext()
        assertEquals(4096, shown)
    }

    @Test fun exitIsReportedAfterAllOutputWithoutTakingOneLongTurn() {
        send(4096)
        finish(3)
        runNext()
        runNext()
        assertTrue(session.isRunning)
        assertTrue("shown: $shown", shown < 4096)
        assertEquals(emptyList<Int>(), exits)
        while (posted.isNotEmpty()) runNext()
        assertEquals(4096, shown)
        assertEquals(listOf(3), exits)
        assertEquals(3, session.exitCode)
        assertFalse(session.isRunning)
    }
}
