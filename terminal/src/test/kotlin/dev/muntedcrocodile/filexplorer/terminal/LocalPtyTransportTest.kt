// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class LocalPtyTransportTest {
    private fun transport() = LocalPtyTransport("unused", emptyList(), emptyList(), ".")

    @Test fun readAndWriteFailuresStopTheLifecycleAndKeepTheirCause() {
        for (write in listOf(true, false)) {
            val t = transport()
            val error = IOException("poll")
            val exited = CountDownLatch(1)
            t.startWorker(80, 24, { exited.countDown() }) {
                if (write) t.writeLoop { throw error } else t.runIo { throw error }
                t.resizeLoop(80, 24) { _, _ -> fail() }
                0
            }
            if (write) t.write(byteArrayOf(1), 0, 1)
            assertTrue(exited.await(3, TimeUnit.SECONDS))
            assertSame(error, t.ioFailure)
        }
    }

    @Test fun closeDuringInputBackPressureAndResizeDoesNotWaitForIoctl() {
        val t = transport()
        val exited = CountDownLatch(1)
        val writing = CountDownLatch(1)
        val resizing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writes = mutableListOf<Byte>()
        t.startWorker(80, 24, { exited.countDown() }) {
            val writer = thread(isDaemon = true) {
                t.writeLoop {
                    writes += it.data.first()
                    writing.countDown()
                    release.await()
                    true
                }
            }
            t.resizeLoop(80, 24) { _, _ ->
                resizing.countDown()
                release.await()
            }
            writer.join()
            0
        }
        try {
            t.write(byteArrayOf(1), 0, 1)
            t.resize(81, 24)
            assertTrue(writing.await(3, TimeUnit.SECONDS))
            assertTrue(resizing.await(3, TimeUnit.SECONDS))
            val closed = CountDownLatch(1)
            thread(isDaemon = true) {
                t.write(byteArrayOf(2), 0, 1)
                t.resize(82, 24)
                t.close()
                closed.countDown()
            }
            assertTrue(closed.await(3, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
        assertTrue(exited.await(3, TimeUnit.SECONDS))
        assertEquals(listOf(1.toByte()), writes)
        assertNull(t.ioFailure)
    }

    @Test fun startupInputWaitsForTheLatestPendingSize() {
        val t = transport()
        val handshake = CountDownLatch(1)
        val resizing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val exited = CountDownLatch(1)
        val writes = mutableListOf<Pair<Int, Int>>()
        var applied = 80 to 24
        t.startWorker(80, 24, { exited.countDown() }) {
            handshake.await()
            var writer: Thread? = null
            t.resizeLoop(80, 24, onReady = {
                writer = thread(isDaemon = true) {
                    t.writeLoop {
                        writes += applied
                        t.close()
                        false
                    }
                }
            }) { w, h ->
                resizing.countDown()
                release.await()
                applied = w to h
            }
            writer?.join()
            0
        }
        try {
            t.resize(90, 30)
            t.write(byteArrayOf(1), 0, 1)
            handshake.countDown()
            assertTrue(resizing.await(5, TimeUnit.SECONDS))
            t.resize(100, 32)
            release.countDown()
            assertTrue(exited.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(100 to 32), writes)
        } finally {
            handshake.countDown()
            release.countDown()
            t.close()
        }
    }
}
