// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.thumbs.ThumbPlans
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BlockReaderTest {
    @Test fun randomAccessAcrossBlocksWithCache() {
        val file = FakeFile(bytes(10_000))
        val blocks = BlockReader(CappedReader({ file.open(it) }, 10_000), 10_000, blockSize = 1000, maxBlocks = 4)
        val buf = ByteArray(2500)
        assertEquals(2500, blocks.readAt(1500, buf, 0, 2500))
        assertArrayEquals(file.data.copyOfRange(1500, 4000), buf)
        val opens = file.opens.get()
        assertEquals(10, blocks.readAt(2000, buf, 5, 10)) // cached block
        assertEquals(opens, file.opens.get())
        assertArrayEquals(file.data.copyOfRange(2000, 2010), buf.copyOfRange(5, 15))
        assertEquals(100, blocks.readAt(9900, buf, 0, 500)) // end of file
        assertEquals(-1, blocks.readAt(10_000, buf, 0, 10))
        assertEquals(0, blocks.readAt(0, buf, 0, 0))
        assertEquals(-1, blocks.readAt(0, buf, 2400, 200)) // bad buffer range
    }

    /**
     * A seek-heavy video over an SFTP-like stream that keeps 17 requests of one read each in flight
     * plus one buffered (SSHJ read-ahead): the bytes the server actually sends stay within the
     * 25 MiB budget, though each reopen wastes read-ahead.
     */
    @Test fun seekHeavyVideoKeepsWireBytesWithinTheBudget() {
        val size = ThumbPlans.REMOTE_MAX_BYTES.toInt()
        val file = ReadAheadFile(bytes(size))
        val reader = CappedReader({ file.open(it) }, size.toLong())
        val blocks = BlockReader(reader, size.toLong())
        val random = java.util.Random(7)
        val buf = ByteArray(CappedReader.CHUNK)
        var reads = 0
        while (blocks.failure == null && reads < 1000) {
            blocks.readAt(random.nextInt(size - CappedReader.CHUNK).toLong(), buf, 0, buf.size)
            reads++
        }
        reader.close()
        assertTrue(blocks.failure is ThumbFetchException) // the budget, not the deadline, stopped it
        assertTrue("wire ${file.wire}", file.wire <= ThumbPlans.REMOTE_MAX_BYTES)
        assertTrue(file.wire <= reader.wireBytes)
        assertTrue(file.opens > 3)
    }

    @Test fun failuresAreKeptNotThrown() {
        val file = FakeFile(bytes(10_000))
        val blocks = BlockReader(CappedReader({ file.open(it) }, 10_000, budget = 1500, readAheadSlack = 0), 10_000, blockSize = 1000)
        val buf = ByteArray(1000)
        assertEquals(1000, blocks.readAt(0, buf, 0, 1000))
        assertEquals(-1, blocks.readAt(5000, buf, 0, 1000))
        assertTrue(blocks.failure is ThumbFetchException)
        assertEquals(-1, blocks.readAt(0, buf, 0, 10)) // stays failed
        try { blocks.rethrow(); throw AssertionError() } catch (e: ThumbFetchException) { /* expected */ }
    }
}

/** Serves [data] like SSHJ's ReadAheadRemoteFileInputStream(16): each read keeps 18 requests of max(1024, len) ahead. */
internal class ReadAheadFile(private val data: ByteArray) {
    /** Bytes the server has sent (or committed to send) over all streams. */
    var wire = 0L
        private set
    var opens = 0
        private set

    fun open(offset: Long): java.io.InputStream {
        opens++
        return object : java.io.InputStream() {
            private var pos = offset
            private var requested = offset

            override fun read(): Int {
                val b = ByteArray(1)
                return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= data.size) return -1
                val ahead = minOf(data.size.toLong(), pos + 18L * maxOf(1024, len))
                if (ahead > requested) { wire += ahead - requested; requested = ahead }
                val n = minOf(len.toLong(), data.size - pos).toInt()
                System.arraycopy(data, pos.toInt(), b, off, n)
                pos += n
                return n
            }
        }
    }
}
