// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferTest {
    private val content = ByteArray(200 * 1024).also { Random(1).nextBytes(it) }
    private var millis = 0L
    private val job = object : JobContext by FakeJobContext() {
        override fun nanoTime() = millis * 1_000_000
    }

    /** When each write reached the output, and how many bytes it had. */
    private fun copy(piece: Int, size: Int = content.size, wait: (piece: Int) -> Long): List<Pair<Long, Int>> {
        millis = 0
        val writes = mutableListOf<Pair<Long, Int>>()
        val out = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                super.write(b, off, len)
                writes.add(millis to len)
            }
        }
        val source = content.copyOf(size).inputStream()
        var pieces = 0
        val input = object : InputStream() {
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                millis += wait(pieces++)
                return source.read(b, off, minOf(len, piece))
            }
        }
        assertEquals(size.toLong(), runBlocking { Transfer.copy(input, out, job) })
        assertArrayEquals(content.copyOf(size), out.toByteArray())
        return writes
    }

    private fun List<Pair<Long, Int>>.longestGap() = (listOf(0L) + map { it.first }).zipWithNext { a, b -> b - a }.max()

    @Test fun aSlowSourceDoesNotLeaveTheOutputWithoutAWrite() {
        // About 1 KB/s. Every piece goes out when it comes.
        val slow = copy(piece = 1024, size = 60 * 1024) { 1000 }
        assertEquals(60, slow.size)
        assertEquals(1000L, slow.longestGap())
        // Faster pieces are collected, for 200 ms.
        val steady = copy(piece = 512) { 30 }
        assertTrue("${steady.longestGap()} ms", steady.longestGap() < 200 + 30)
        assertTrue("${steady.size} writes", steady.size < content.size / 512 / 6)
    }

    /** The bytes collected before the stall wait with it, but those are less than 200 ms old. */
    @Test fun aSourceThatStandsStillAddsAtMostTheLimit() {
        for (at in 1..40) {
            val gap = copy(piece = 512) { if (it == at) 25_000 else 30 }.longestGap()
            assertTrue("stall at piece $at: $gap ms", gap < 25_000 + 200)
        }
    }

    @Test fun aFastSourceIsWrittenInLargePieces() {
        val writes = copy(piece = 512) { 0 }
        assertEquals(listOf(64, 64, 64, 8).map { it * 1024 }, writes.map { it.second })
    }
}
