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

    private val program = object : TerminalTransport {
        override fun start(cols: Int, rows: Int, onOutput: (bytes: ByteArray, length: Int) -> Unit, onExit: (code: Int) -> Unit) {
            emit = onOutput
            finish = onExit
        }
        override fun write(bytes: ByteArray, offset: Int, length: Int) {}
        override fun resize(cols: Int, rows: Int) {}
        override fun close() {}
    }

    /** Every look at the clock takes longer than the whole budget. */
    private val session = TerminalSession(60, 10).apply {
        post = { posted.addLast(it) }
        clock = { now += 20; now }
        addListener(object : TerminalSession.Listener {
            override fun onExit(code: Int) { exits.add(code) }
        })
        attach(program)
    }
    private val shown get() = session.emulator.screen.transcriptText.count { it == 'x' }

    private fun send(count: Int) = emit("x".repeat(count).toByteArray(), count)
    private fun runNext() = posted.removeFirst().run()

    @Test fun oneTurnTakesOnlyASliceOfTheOutput() {
        send(4096)
        assertEquals(1, posted.size)
        runNext()
        assertTrue("shown: $shown", shown in 1..32)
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

    /** More than one batch, so that both the batch already taken and the rest of the queue are dropped. */
    @Test fun closingDropsTheOutputThatIsNotShownYet() {
        send(40_000)
        runNext()
        val before = shown
        assertTrue("shown: $before", before in 1..32)
        session.close()
        send(100)
        finish(9)
        while (posted.isNotEmpty()) runNext()
        assertEquals(before, shown)
        assertEquals(listOf(9), exits)
        assertFalse(session.isRunning)
        // The next program starts with an empty queue.
        session.attach(program)
        send(50)
        while (posted.isNotEmpty()) runNext()
        assertEquals(before + 50, shown)
    }

    @Test fun outputLeftOverFromOneTurnStaysWithItsOwnProgram() {
        send(100)
        runNext()
        finish(0)
        while (session.isRunning) runNext()
        assertEquals(100, shown)
        // A turn of the old program may still be waiting when the next one starts.
        session.attach(program)
        send(50)
        while (posted.isNotEmpty()) runNext()
        assertEquals(150, shown)
        assertTrue(session.isRunning)
    }
}
