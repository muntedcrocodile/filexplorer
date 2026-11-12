package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Native retirement + actual private-file/BufferedOutputStream behavior, NOT SMB server/auth proof. */
class SmbOwnedTransportTest {
    private fun profile() = SmbProfile(RemoteEndpoint(EndpointId("owned-construction-only"), RemoteProtocol.SMB3, "example.invalid", 445, "share"),
        SmbCredentials { error("No credentials/network in host lifecycle test") })
    private class FaultSocket(private val fault: String, val output: OutputStream? = null) : OwnedSmbSocket("example.invalid", 445, 1000) {
        val closes = AtomicInteger()
        override fun nativeOutputStream(): OutputStream = output ?: error("No output IO permitted")
        override fun closeNativeSocket() {
            closes.incrementAndGet()
            if (fault == "before") throw IOException("Before actual native close")
            super.closeNativeSocket()
            if (fault == "after") throw IOException("After actual native close")
        }
        fun teardownTestOnly() { super.closeNativeSocket() }
    }
    @Test fun unknownRawCloseNeverRunsLibraryCleanupOrReleasesActualConnection() = runBlocking {
        for (fault in listOf("before", "after")) {
            val socket = FaultSocket(fault); val custody = SmbOwnedCustody(1) { socket }; val released = AtomicInteger()
            val actual = SmbConnection.owned(profile(), { released.incrementAndGet() }, custody)
            try {
                assertSame(actual, custody.connections().single())
                val result = withTimeout(3000) { actual.awaitLocalRetirement() }
                assertFalse(result.retired); assertTrue(result.failed); assertFalse(result.cleanupComplete)
                assertEquals(OwnedSmbSocket.RawClose.FAILED, result.rawClose); assertEquals(0, released.get())
                actual.close(); assertEquals(result, actual.awaitLocalRetirement()); assertEquals(1, socket.closes.get())
                assertSame(actual, custody.connections().single())
                try { SmbConnection.owned(profile(), {}, custody); fail() } catch (_: IOException) { }
            } finally { socket.teardownTestOnly() }
        }
    }
    @Test fun realBufferedBytesCannotReplayOnCleanupAfterPartialWriteAndUnknownRawClose() {
        val file = Files.createTempFile("owned-smb-output-", ".bin")
        val disk = FileOutputStream(file.toFile()); val writes = AtomicInteger()
        val target = object : OutputStream() {
            override fun write(value: Int) { disk.write(value); writes.incrementAndGet(); throw IOException("Injected actual write failure") }
            override fun write(bytes: ByteArray, offset: Int, length: Int) { disk.write(bytes, offset, length); writes.incrementAndGet(); throw IOException("Injected after real file write") }
        }
        val socket = FaultSocket("before", target)
        val buffer = BufferedOutputStream(socket.getOutputStream(), 9000) // Same buffer type/size as pinned DirectTcpTransport.
        try {
            buffer.write(byteArrayOf(1, 2, 3, 4))
            try { buffer.flush(); fail() } catch (_: IOException) { }
            assertTrue(socket.outputRevoked())
            try { socket.close(); fail() } catch (_: IOException) { }
            repeat(2) { try { buffer.close() } catch (_: IOException) { } }
            assertEquals(OwnedSmbSocket.RawClose.FAILED, socket.rawCloseState()) // Library no-op close is NOT retirement proof.
            assertEquals(1, writes.get()); assertArrayEquals(byteArrayOf(1, 2, 3, 4), Files.readAllBytes(file))
            assertEquals(1, socket.closes.get())
        } finally { socket.teardownTestOnly(); disk.close(); Files.delete(file) }
    }
    @Test fun admittedActualCallMustSettleBeforeRetirementAndRelease() = runBlocking {
        val custody = SmbOwnedCustody(); val released = AtomicInteger()
        val actual = SmbConnection.owned(profile(), { released.incrementAndGet() }, custody)
        val entered = CountDownLatch(1); val proceed = CountDownLatch(1)
        val io = async { actual.io { entered.countDown(); check(proceed.await(5, TimeUnit.SECONDS)); 17 } }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(3, TimeUnit.SECONDS) })
            actual.close(); val closing = async { actual.awaitLocalRetirement() }; delay(30)
            assertFalse(closing.isCompleted); assertSame(actual, custody.connections().single()); assertEquals(1, actual.closeDisposition().calls)
            proceed.countDown(); assertEquals(17, io.await())
            val result = withTimeout(3000) { closing.await() }; assertTrue(result.retired); assertTrue(result.cleanupComplete)
            assertEquals(0, result.calls); assertEquals(1, released.get()); assertTrue(custody.connections().isEmpty())
        } finally { proceed.countDown(); io.join(); actual.awaitLocalRetirement() }
    }
    @Test fun cancelledDeliveryStillOwnsActualLateResourceAndFailedDisposal() = runBlocking {
        val custody = SmbOwnedCustody(); val actual = SmbConnection.owned(profile(), {}, custody)
        val entered = CountDownLatch(1); val proceed = CountDownLatch(1); val closes = AtomicInteger()
        val io = launch { actual.io<AutoCloseable> { entered.countDown(); check(proceed.await(5, TimeUnit.SECONDS)); AutoCloseable { closes.incrementAndGet(); throw IOException("Actual late resource close refusal") } } }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(3, TimeUnit.SECONDS) }); io.cancel(); yield(); assertFalse(io.isCompleted)
            proceed.countDown(); io.join()
            val result = withTimeout(3000) { actual.awaitLocalRetirement() }
            assertFalse(result.retired); assertEquals(1, result.heldResults); assertEquals(1, closes.get())
            assertSame(actual, custody.connections().single()); actual.close(); actual.awaitLocalRetirement(); assertEquals(1, closes.get())
        } finally { proceed.countDown(); io.join() }
    }
}
