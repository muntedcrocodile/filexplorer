// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.thumbs.ThumbPlans
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CappedReaderTest {
    /** No read-ahead slack: these tests check delivered bytes; read-ahead has its own tests below. */
    private fun reader(file: FakeFile, reported: Long? = file.data.size.toLong(), budget: Long = ThumbPlans.REMOTE_MAX_BYTES, chunk: Int = 1000) =
        CappedReader({ file.open(it) }, reported, budget, chunk, readAheadSlack = 0)

    // ---- read-ahead: each stream may pull up to the slack past what it delivered ----

    @Test fun everyReopenIsChargedItsReadAhead() {
        val mib = 1024L * 1024
        val file = FakeFile(bytes((10 * mib).toInt()))
        val r = CappedReader({ file.open(it) }, file.data.size.toLong(), budget = 4 * mib, chunk = 64 * 1024, readAheadSlack = mib)
        r.read(0, 64 * 1024)
        r.read(8 * mib, 64 * 1024) // a seek: the first stream's read-ahead stays charged
        r.read(4 * mib, 64 * 1024)
        assertTrue(r.wireBytes <= 4 * mib)
        assertEquals(3, file.opens.get())
        try { r.read(mib + 512 * 1024, 64 * 1024); fail() } catch (e: ThumbFetchException) { assertEquals(CappedReader.OVER_BUDGET, e.message) }
        assertEquals(3, file.opens.get()) // refused before opening
        assertTrue(r.wireBytes <= 4 * mib)
    }

    @Test fun anUnderReportingServerCannotPassTheCapThroughReadAhead() {
        val mib = 1024L * 1024
        val chunk = 64 * 1024
        val cap = ThumbPlans.REMOTE_MAX_BYTES
        val reported = 20 * mib
        val server = ReadAheadFile(bytes((24 * mib).toInt())) // SSHJ-like read-ahead, stopped only by the real end
        val r = CappedReader({ server.open(it) }, reported)
        // Seeks backwards through the last MiB over and over: every read reopens near the reported end.
        var refused: ThumbFetchException? = null
        var block = 0
        while (refused == null && block < 10_000) {
            try { r.read(reported - (block % 16 + 1) * chunk, chunk) } catch (e: ThumbFetchException) { refused = e }
            block++
        }
        assertEquals(CappedReader.OVER_BUDGET, refused?.message)
        assertTrue("wire ${server.wire}", server.wire <= cap)
        assertTrue(server.wire <= r.wireBytes)
        assertTrue(r.wireBytes <= cap)
    }

    @Test fun aShortForwardSeekReadsThroughInsteadOfReopening() {
        val file = FakeFile(bytes(100_000))
        val r = CappedReader({ file.open(it) }, 100_000, chunk = 1000, readAheadSlack = 5000)
        r.read(0, 100)
        assertArrayEquals(file.data.copyOfRange(3000, 3100), r.read(3000, 100))
        assertEquals(1, file.opens.get())
        assertEquals(100L + 2900 + 100, r.bytesRead)
        r.read(50_000, 100) // too far ahead: reopen
        assertEquals(2, file.opens.get())
    }

    @Test fun aWholeFileAtTheBudgetStillFitsBecauseNothingIsLeftInFlightAtEof() {
        val file = FakeFile(bytes(50_000))
        val r = CappedReader({ file.open(it) }, 50_000, budget = 50_000, chunk = 1000, readAheadSlack = 10_000)
        assertArrayEquals(file.data.copyOfRange(0, 1000), r.read(0, 1000)) // a head read, then the rest
        val out = ByteArrayOutputStream()
        assertEquals(49_000L, r.copyTo(out, 1000))
        assertEquals(1, file.opens.get())
        assertEquals(50_000L, r.wireBytes)
    }

    @Test fun rangedReadsReturnExactBytes() {
        val file = FakeFile(bytes(10_000))
        val r = reader(file)
        assertArrayEquals(file.data.copyOfRange(0, 100), r.read(0, 100))
        // Sequential continuation reuses the open stream.
        assertArrayEquals(file.data.copyOfRange(100, 2500), r.read(100, 2400))
        assertEquals(1, file.opens.get())
        // A seek reopens at the right offset.
        assertArrayEquals(file.data.copyOfRange(7000, 7001), r.read(7000, 1))
        assertArrayEquals(file.data.copyOfRange(50, 60), r.read(50, 10))
        assertEquals(listOf(0L, 7000L, 50L), file.opened)
        // Clipped to the reported size; empty past it.
        assertArrayEquals(file.data.copyOfRange(9990, 10_000), r.read(9990, 500))
        assertEquals(0, r.read(10_000, 10).size)
        assertEquals(100L + 2400 + 1 + 10 + 10, r.bytesRead)
        r.close()
        assertTrue(file.streams.all { it.closed })
    }

    @Test fun rangeStopsAtRealEndOfFile() {
        val file = FakeFile(bytes(100))
        assertEquals(40, reader(file, reported = null).read(60, 500).size)
    }

    @Test fun copyEnforcesTheReportedSizeWhenTheServerSendsMore() {
        val file = FakeFile(bytes(50_000))
        val out = CountingOut()
        try {
            reader(file, reported = 1000).copyTo(out)
            fail("over-sending server accepted")
        } catch (e: ThumbFetchException) {
            assertEquals(CappedReader.OVER_REPORTED, e.message)
        }
        assertEquals(1000, out.count) // nothing past the reported size is kept
    }

    @Test fun hardCapHoldsWhateverSizeTheServerReports() {
        // Reports 10 bytes; the "file" is 3 MiB; the budget (scaled-down cap) is 1 MiB.
        val file = FakeFile(ByteArray(3 * 1024 * 1024))
        val r = reader(file, reported = 10L * 1024 * 1024, budget = 1024L * 1024, chunk = 64 * 1024)
        val out = CountingOut()
        try { r.copyTo(out); fail() } catch (e: ThumbFetchException) { assertEquals(CappedReader.OVER_BUDGET, e.message) }
        assertTrue(r.bytesRead <= 1024L * 1024 + 1)
        assertTrue(out.count <= 1024L * 1024)
    }

    @Test fun unknownSizeIsBoundedByTheBudget() {
        val file = FakeFile(ByteArray(5000))
        val r = reader(file, reported = null, budget = 4000)
        try { r.copyTo(CountingOut()); fail() } catch (e: ThumbFetchException) { assertEquals(CappedReader.OVER_BUDGET, e.message) }
        assertTrue(r.bytesRead <= 4001)
    }

    @Test fun budgetIsSharedAcrossRanges() {
        val file = FakeFile(bytes(10_000))
        val r = reader(file, budget = 3000)
        r.read(0, 2000)
        r.read(5000, 1000)
        try { r.read(0, 1); fail() } catch (e: ThumbFetchException) { assertEquals(CappedReader.OVER_BUDGET, e.message) }
        assertEquals(3000L, r.bytesRead)
    }

    @Test fun copyFromOffsetAndShortFile() {
        val file = FakeFile(bytes(5000))
        val out = ByteArrayOutputStream()
        assertEquals(3000L, reader(file).copyTo(out, from = 2000))
        assertArrayEquals(file.data.copyOfRange(2000, 5000), out.toByteArray())
        try { reader(file, reported = 6000).copyTo(CountingOut()); fail() } catch (e: ThumbFetchException) { assertEquals(CappedReader.SHORT, e.message) }
    }

    @Test fun cancellationAbortsABlockedReadAndClosesTheStream() = runBlocking {
        val file = FakeFile(bytes(10_000)).apply { gate = CountDownLatch(1) }
        val r = reader(file)
        val job = async(Dispatchers.Default) { r.cancellable { it.read(0, 5000) } }
        assertTrue(file.reading.await(5, TimeUnit.SECONDS))
        job.cancel()
        try { withTimeout(5000) { job.await() }; fail() } catch (e: CancellationException) { /* expected */ }
        assertTrue(r.aborted)
        assertTrue(file.streams.single().closed)
    }

    @Test fun abortedReaderRefusesFurtherReads() {
        val file = FakeFile(bytes(100))
        val r = reader(file)
        r.read(0, 10)
        r.abort()
        assertTrue(file.streams.single().closed)
        try { r.read(10, 10); fail() } catch (e: CancellationException) { /* expected */ }
        assertEquals(1, file.opens.get())
    }

    @Test fun cancellableClosesOnSuccessToo() = runBlocking {
        val file = FakeFile(bytes(100))
        val r = reader(file)
        assertEquals(10, r.cancellable { it.read(0, 10) }.size)
        assertFalse(r.aborted)
        assertTrue(file.streams.single().closed)
    }

    @Test fun aStreamThatKeepsReturningZeroFailsInsteadOfSpinning() {
        val file = FakeFile(bytes(100)).apply { zeroReads = true }
        try { reader(file).read(0, 50); fail() } catch (e: ThumbFetchException) { assertEquals(CappedReader.STALLED, e.message) }
        try { reader(file).copyTo(CountingOut()); fail() } catch (e: ThumbFetchException) { assertEquals(CappedReader.STALLED, e.message) }
    }

    private class CountingOut : OutputStream() {
        var count = 0L
        override fun write(b: Int) { count++ }
        override fun write(b: ByteArray, off: Int, len: Int) { count += len }
    }
}
