// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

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

    /** A local shell that has ended waits only a second for its last output to be taken. Drawing can take longer. */
    @Test(timeout = 30_000) fun lastOutputIsTakenBeforeAnythingIsDrawn() {
        session.clock = { 0L }
        repeat(17) { send(16 * 1024) }
        assertEquals(0, shown)
        finish(0)
        while (posted.isNotEmpty()) runNext()
        assertEquals(17 * 16 * 1024, shown)
        assertEquals(listOf(0), exits)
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

    /** More than the buffer holds, as numbered titles, so that a lost or misplaced byte shows. */
    private fun flood(turns: LinkedBlockingQueue<Runnable>): Thread {
        session.post = { turns.add(it) }
        session.clock = { 0L }
        val sender = thread {
            (0 until 40_000).chunked(400).forEach { part ->
                val bytes = part.joinToString("") { "\u001b]0;$it\u0007" }.toByteArray()
                emit(bytes, bytes.size)
            }
            finish(0)
        }
        while (sender.state != Thread.State.WAITING) Thread.sleep(1)
        return sender
    }

    @Test(timeout = 30_000) fun aFloodingProgramWaitsForRoomAndLosesNothing() {
        val titles = mutableListOf<String?>()
        session.addListener(object : TerminalSession.Listener {
            override fun onTitleChanged(title: String?) { titles += title }
        })
        val turns = LinkedBlockingQueue<Runnable>()
        flood(turns)
        while (session.isRunning) turns.take().run()
        assertEquals((0 until 40_000).map { "$it" }, titles)
        assertEquals(listOf(0), exits)
    }

    @Test(timeout = 30_000) fun closingReleasesAProgramThatWaitsForRoom() {
        val turns = LinkedBlockingQueue<Runnable>()
        val sender = flood(turns)
        session.close()
        sender.join()
        while (session.isRunning) turns.take().run()
        assertEquals(listOf(0), exits)
    }
}
