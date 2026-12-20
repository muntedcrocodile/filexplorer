// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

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
}
