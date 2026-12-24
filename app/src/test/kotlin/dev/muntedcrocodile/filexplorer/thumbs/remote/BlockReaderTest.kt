// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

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

    @Test fun failuresAreKeptNotThrown() {
        val file = FakeFile(bytes(10_000))
        val blocks = BlockReader(CappedReader({ file.open(it) }, 10_000, budget = 1500), 10_000, blockSize = 1000)
        val buf = ByteArray(1000)
        assertEquals(1000, blocks.readAt(0, buf, 0, 1000))
        assertEquals(-1, blocks.readAt(5000, buf, 0, 1000))
        assertTrue(blocks.failure is ThumbFetchException)
        assertEquals(-1, blocks.readAt(0, buf, 0, 10)) // stays failed
        try { blocks.rethrow(); throw AssertionError() } catch (e: ThumbFetchException) { /* expected */ }
    }
}
