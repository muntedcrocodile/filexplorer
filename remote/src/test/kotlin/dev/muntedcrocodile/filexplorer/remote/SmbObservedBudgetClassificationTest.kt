package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*

/** Actual owned c.io and private-file bytes, no connect/server/remote mutation proof. */
class SmbObservedBudgetClassificationTest {
    private fun profile() = SmbProfile(RemoteEndpoint(EndpointId("observed-budget-only"), RemoteProtocol.SMB3, "example.invalid", 445, "files"),
        SmbCredentials { error("No network/credentials permitted") })
    private suspend fun <T> connection(action: suspend (SmbConnection) -> T): T {
        val held = SmbOwnedCustody(); val actual = SmbConnection.owned(profile(), {}, held)
        try { return action(actual) } finally { retireSmb(actual); assertEquals(0, held.size()) }
    }
    @Test fun metadataRequestAndPayloadFailuresKeepSameFailureThroughActualMapper() = runBlocking {
        for (kind in 0..2) connection { actual ->
            val budget = ObservedRemoteBudget(ObservedRemoteLimits(maxPayloadBytes = 1, maxMetadataRequests = 1, maxDataRequests = 1))
            var original: Failure? = null
            try {
                smbObservedIo(actual) {
                    try { when(kind) { 0 -> { budget.metadata(); budget.metadata() }; 1 -> { budget.request(); budget.request() }; else -> budget.data(2) } }
                    catch (error: SftpIoException) { original = error.failure; throw error }
                }
                fail("Exhausted observed budget must not succeed")
            } catch (error: SmbIoException) { assertEquals(FailureCode.UNSUPPORTED, error.failure.code); assertSame(original, error.failure) }
        }
    }
    @Test fun quotaExhaustionIsNotEofAndDoesNotIssueAnotherActualFileRead() = runBlocking {
        val path = Files.createTempFile("smb-observed-budget", ".private"); Files.write(path, byteArrayOf(11, 29))
        try { FileChannel.open(path, StandardOpenOption.READ).use { fd -> connection { actual ->
            val budget = ObservedRemoteBudget(ObservedRemoteLimits(maxPayloadBytes = 1)); var reads = 0
            val buffer = ByteBuffer.allocate(8)
            val n = smbObservedIo(actual) { val requested = budget.readRequest(8); buffer.limit(requested); reads++; fd.read(buffer).also { budget.data(it) } }
            assertEquals(1, n); assertEquals(11.toByte(), buffer.array()[0]); assertEquals(1L, fd.position())
            try { smbObservedIo(actual) { val requested = budget.readRequest(8); buffer.clear().limit(requested); reads++; fd.read(buffer) }; fail("Cap is not EOF") }
            catch (error: SmbIoException) { assertEquals(FailureCode.UNSUPPORTED, error.failure.code) }
            assertEquals(1, reads); assertEquals(1L, fd.position()); assertEquals(2L, fd.size())
            try { budget.readRequest(1); fail("No quota reset/refund") } catch (error: SftpIoException) { assertEquals(FailureCode.UNSUPPORTED, error.failure.code) }
        } } } finally { Files.delete(path) }
    }
    @Test fun originalCancellationRemainsCancellationWithOriginalCause() = runBlocking {
        connection { actual ->
            val original = CancellationException("Actual observed cancellation")
            var caught: CancellationException? = null
            try { smbObservedIo(actual) { throw original }; fail() } catch (cancel: CancellationException) { caught = cancel }
            // Coroutine stacktrace recovery can copy exceptions; the wrapper never replaces it.
            assertTrue(generateSequence<Throwable>(caught!!) { it.cause }.any { it === original })
        }
    }
    @Test fun actualWriterGuardStillMakesPostEffectBudgetFailureAmbiguous() = runBlocking {
        for (acknowledged in listOf(false, true)) {
            val path = Files.createTempFile("smb-writer-guard", ".private")
            try { connection { actual ->
                val writer = object : RemoteObservedWriter() {
                    override fun classify(error: Exception) = if (error is SftpIoException) error.failure else smbFailure(error, true)
                    override fun abortTransport() { actual.close() }
                    override suspend fun writeOwned(buffer: ByteArray, offset: Int, length: Int) {
                        if (acknowledged) {
                            FileChannel.open(path, StandardOpenOption.WRITE).use { fd ->
                                val data = ByteBuffer.wrap(buffer, offset, length); while (data.hasRemaining()) check(fd.write(data) > 0); fd.force(true)
                            }
                            effectAcknowledged = true // Actual private effect only, not a simulated SMB ack.
                        }
                        val budget = ObservedRemoteBudget(ObservedRemoteLimits(maxMetadataRequests = 1))
                        smbObservedIo(actual, true) { budget.metadata(); budget.metadata() }
                    }
                    override suspend fun finishOwned(): ObservedPathMutationReceipt = error("No fake mutation receipt")
                    override suspend fun closeOwned() { retireSmb(actual) }
                }
                try {
                    try { writer.write(byteArrayOf(3, 5, 8)); fail() }
                    catch (error: SftpIoException) { assertEquals(if (acknowledged) FailureCode.AMBIGUOUS_OUTCOME else FailureCode.UNSUPPORTED, error.failure.code) }
                    assertArrayEquals(if (acknowledged) byteArrayOf(3, 5, 8) else byteArrayOf(), Files.readAllBytes(path))
                } finally { writer.abort(); writer.closeAndJoin() }
            } } finally { Files.delete(path) }
        }
    }
}
