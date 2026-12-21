// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FdIoTest {
    private class Clock(var now: Long = 0)

    @Test fun pollingReaderWaitsForDataThenReturnsIt() {
        val clock = Clock()
        var ready = false
        val waits = ArrayList<Int>()
        val reader = PollingReader(
            deadlineNanos = 1_000, clock = { clock.now }, cancelled = { false },
            readOnce = { buf, off, _ -> if (ready) { buf[off] = 7; 1 } else 0 },
            awaitReadable = { ms -> waits += ms; clock.now += 100; if (waits.size == 3) ready = true },
            sliceMs = 50,
        )
        val buf = ByteArray(4)
        assertEquals(1, reader.read(buf, 0, 4))
        assertEquals(7.toByte(), buf[0])
        assertEquals(listOf(50, 50, 50), waits)
    }

    @Test fun pollingReaderTimesOutOnAStalledStream() {
        val clock = Clock()
        var waits = 0
        val reader = PollingReader(
            deadlineNanos = 1_000, clock = { clock.now }, cancelled = { false },
            readOnce = { _, _, _ -> 0 },
            awaitReadable = { waits++; clock.now += 300 },
        )
        val e = assertThrows(InterruptedIOException::class.java) { reader.read(ByteArray(8), 0, 8) }
        assertTrue(e.message!!.contains("Timed out"))
        assertEquals(4, waits) // 0, 300, 600, 900 still inside; 1200 is past
    }

    @Test fun pollingReaderTimesOutOnATricklingStream() {
        val clock = Clock()
        val reader = PollingReader(
            deadlineNanos = 1_000, clock = { clock.now }, cancelled = { false },
            readOnce = { _, _, _ -> clock.now += 400; 1 },
            awaitReadable = { error("never waits") },
        )
        assertThrows(InterruptedIOException::class.java) {
            Bounded.readUpTo(1024 * 1024, reader::read)
        }
    }

    @Test fun pollingReaderStopsWhenCancelled() {
        var cancelled = false
        var waits = 0
        val reader = PollingReader(
            deadlineNanos = Long.MAX_VALUE, clock = { 0 }, cancelled = { cancelled },
            readOnce = { _, _, _ -> 0 },
            awaitReadable = { if (++waits == 2) cancelled = true },
        )
        val e = assertThrows(InterruptedIOException::class.java) { reader.read(ByteArray(8), 0, 8) }
        assertEquals("Cancelled", e.message)
        assertEquals(2, waits)
    }

    @Test fun pollingReaderPassesEndOfInputThrough() {
        val reader = PollingReader(Long.MAX_VALUE, { 0 }, { false }, { _, _, _ -> -1 }, { error("never waits") })
        assertEquals(-1, reader.read(ByteArray(1), 0, 1))
    }

    @Test fun boundedReadGrowsAndStopsAtTheCap() {
        var served = 0L
        val requests = ArrayList<Int>()
        val out = Bounded.readUpTo(200_000) { buf, off, len ->
            requests += len
            buf.fill(1, off, off + len)
            served += len
            len
        }
        assertEquals(200_000, out.size)
        assertEquals(200_000L, served)
        assertTrue(requests.all { it in 1..200_000 })
        assertEquals(200_000, requests.sum())
    }

    @Test fun boundedReadOfAShortStreamKeepsItsBytes() {
        val data = ByteArray(70_000) { (it % 251).toByte() }
        var pos = 0
        val out = Bounded.readUpTo(4 * 1024 * 1024 + 1) { buf, off, len ->
            if (pos == data.size) -1 else {
                val n = minOf(len, 1000, data.size - pos)
                System.arraycopy(data, pos, buf, off, n); pos += n; n
            }
        }
        assertArrayEquals(data, out)
    }

    @Test fun closingOnFailureClosesTheResourceOnlyWhenConstructionThrows() {
        class Res : Closeable { var closed = 0; override fun close() { closed++ } }
        val ok = Res()
        assertEquals("built", closingOnFailure(ok) { "built" })
        assertEquals(0, ok.closed)
        val failed = Res()
        assertThrows(IOException::class.java) { closingOnFailure(failed) { throw IOException("encrypted") } }
        assertEquals(1, failed.closed)
    }
}
