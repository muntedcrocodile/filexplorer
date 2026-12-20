// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TerminalTestCase.MockTerminalOutput
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class PtyInputQueueTest {
    @Test fun overloadRefusesWholeSubmissionAndCloseDiscardsBacklog() {
        val q = PtyInputQueue(3)
        val keys = byteArrayOf(1, 2)
        assertTrue(q.input(keys, 0, 2))
        keys[0] = 3
        assertFalse(q.input(keys, 0, 2))
        assertArrayEquals(byteArrayOf(1, 2), q.take()!!.data)
        assertTrue(q.input(keys, 0, 2))
        q.close()
        assertNull(q.take())
        assertFalse(q.request(1, keys))
    }

    @Test fun newerRequestFollowsInterveningInput() {
        val q = PtyInputQueue()
        assertTrue(q.request(1, byteArrayOf(1)))
        assertTrue(q.input(byteArrayOf(2), 0, 1))
        assertTrue(q.request(3, byteArrayOf(3)))
        assertFalse(q.request(4, ByteArray(4097)))
        assertNull(q.take()!!.requestId)
        assertEquals(3L, q.take()!!.requestId)
        q.close()
        assertNull(q.take())
    }

    @Test fun pasteIsAdmittedOrRejectedWithBothMarkers() {
        val frame = "\u001b[200~a\rb\u001b[201~"
        for (remaining in listOf(frame.length - 1, frame.length)) {
            val q = PtyInputQueue(remaining)
            val writes = mutableListOf<Boolean>()
            val output = object : MockTerminalOutput() {
                override fun write(data: ByteArray, offset: Int, count: Int) {
                    writes += q.input(data, offset, count)
                }
            }
            val emu = TerminalEmulator(output, 40, 8, 200, object : TerminalSessionClient {})
            emu.doDecSetOrReset(true, 2004)
            emu.paste("a\nb")
            assertEquals(listOf(remaining == frame.length), writes)
            if (remaining == frame.length) assertArrayEquals(frame.toByteArray(), q.take()!!.data)
            else assertTrue(q.input(ByteArray(remaining), 0, remaining))
        }
    }

    @Test fun finalInputSlotAdmitsOneWholeFrameIndependentlyOfTheRequestSlot() {
        val frame = "\u001b[200~paste\u001b[201~".toByteArray()
        for (withRequest in listOf(false, true)) {
            val q = PtyInputQueue()
            if (withRequest) assertTrue(q.request(1, ByteArray(4096)))
            repeat(2047) { assertTrue(q.input(byteArrayOf(1), 0, 1)) }
            assertTrue(q.input(frame, 0, frame.size))
            assertFalse(q.input(frame, 0, frame.size))
            if (withRequest) assertEquals(1L, q.take()!!.requestId)
            repeat(2047) { assertEquals(1, q.take()!!.data.size) }
            assertArrayEquals(frame, q.take()!!.data)
            // A sentinel must immediately follow the admitted frame.
            assertTrue(q.input(byteArrayOf(2), 0, 1))
            assertArrayEquals(byteArrayOf(2), q.take()!!.data)
        }
    }

    @Test fun closingWakesAnEmptyConsumer() {
        val q = PtyInputQueue()
        val stopped = CountDownLatch(1)
        val worker = thread(isDaemon = true) { if (q.take() == null) stopped.countDown() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (worker.state != Thread.State.WAITING && System.nanoTime() < deadline) Thread.sleep(1)
        try {
            assertEquals(Thread.State.WAITING, worker.state)
        } finally {
            q.close()
        }
        assertTrue(stopped.await(3, TimeUnit.SECONDS))
    }
}
