// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.remote.RemoteCancellation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** CL-5: a failed read in the hex viewer must not reach the composition's scope. */
class BlockCacheTest {
    /** A plain Job, like the one behind rememberCoroutineScope: any failed child would cancel it. */
    private val parent = CoroutineScope(Job())

    @After fun stop() = parent.cancel()

    private fun bounded(block: suspend CoroutineScope.() -> Unit) = runBlocking<Unit> { withTimeout(20_000, block) }

    @Test fun failedReadLeavesTheParentActiveAndIsRetried() = bounded {
        val reads = AtomicInteger()
        val cache = BlockCache(parent) { index ->
            if (index == 1L && reads.incrementAndGet() == 1) throw FsException(FsError.DISCONNECTED, "Connection lost")
            byteArrayOf(index.toByte())
        }
        assertEquals("Connection lost", cache.block(1).exceptionOrNull()?.message)
        assertTrue(parent.isActive)
        assertArrayEquals(byteArrayOf(2), cache.block(2).getOrThrow())
        assertArrayEquals(byteArrayOf(1), cache.block(1).getOrThrow())
        // The good block is cached.
        assertArrayEquals(byteArrayOf(1), cache.block(1).getOrThrow())
        assertEquals(2, reads.get())
    }

    @Test fun errorsAndForeignCancellationAreFailuresToo() = bounded {
        val cache = BlockCache(parent) { index ->
            if (index == 0L) throw OutOfMemoryError("too large") else throw CancellationException("Connection cancelled")
        }
        assertEquals("too large", cache.block(0).exceptionOrNull()?.message)
        assertEquals("Connection cancelled", cache.block(1).exceptionOrNull()?.message)
        assertTrue(parent.isActive)
    }

    @Test fun rowsOfOneBlockShareItsReadAndItsFailure() = bounded {
        val reads = AtomicInteger()
        val gate = CountDownLatch(1)
        val cache = BlockCache(parent) {
            reads.incrementAndGet()
            gate.await(10, TimeUnit.SECONDS)
            throw IOException("gone")
        }
        val rows = List(3) { async(start = CoroutineStart.UNDISPATCHED) { cache.block(0) } }
        gate.countDown()
        rows.forEach { assertEquals("gone", it.await().exceptionOrNull()?.message) }
        assertEquals(1, reads.get())
    }

    @Test fun failureNobodyWaitedForIsNotKept() = bounded {
        val reads = AtomicInteger()
        val gate = CountDownLatch(1)
        val cache = BlockCache(parent) {
            if (reads.incrementAndGet() == 1) {
                gate.await(10, TimeUnit.SECONDS)
                throw IOException("gone")
            }
            byteArrayOf(7)
        }
        val row = async(start = CoroutineStart.UNDISPATCHED) { cache.block(0) }
        row.cancelAndJoin()
        assertTrue(row.isCancelled)
        gate.countDown()
        // The first read may still be ending; a kept failure would never go away.
        while (cache.block(0).isFailure) delay(5)
        assertEquals(2, reads.get())
    }

    @Test fun closingTheViewerCancelsReadsInFlight() = bounded {
        readInFlight { it.close() }
        assertTrue(parent.isActive)
    }

    @Test fun leavingTheCompositionCancelsReadsInFlight() = bounded { readInFlight { parent.cancel() } }

    /** The read blocks as a socket does, until cancellation closes it. */
    private suspend fun CoroutineScope.readInFlight(leave: (BlockCache) -> Unit) {
        val started = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val cache = BlockCache(parent) {
            RemoteCancellation.current!!.onCancel { closed.countDown() }
            started.countDown()
            if (!closed.await(10, TimeUnit.SECONDS)) throw AssertionError("The read was not cancelled")
            throw IOException("Socket closed")
        }
        val row = async(start = CoroutineStart.UNDISPATCHED) { cache.block(0) }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        leave(cache)
        row.join()
        // Cancelled, not reported as a failed read.
        assertTrue(row.isCancelled)
        assertEquals(0L, closed.count)
        try {
            cache.block(1)
            fail("A closed cache must not read")
        } catch (_: CancellationException) {
        }
    }

    @Test fun retryAsksForUnreadBlocksAgain() {
        val failed = UnreadBlocks().failed(3, "first").failed(5, "second")
        assertEquals("second", failed.message)
        assertTrue(3L in failed && 5L in failed)
        assertFalse(4L in failed)
        val again = failed.retry()
        assertNull(again.message)
        assertFalse(3L in again)
        assertNotEquals(failed.attempt, again.attempt)
        assertEquals(again.attempt, again.failed(3, "third").attempt)
    }

    @Test fun failureTextSaysTheFileIsUnchangedAndHidesClassNames() {
        val base = "Could not read part of the file. The file was not changed."
        assertEquals("$base Connection lost", readFailure(FsException(FsError.DISCONNECTED, "Connection lost")))
        assertEquals(base, readFailure(IOException()))
    }
}
