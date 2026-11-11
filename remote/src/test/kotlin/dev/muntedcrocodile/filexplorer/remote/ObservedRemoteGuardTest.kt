package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import net.schmizz.sshj.common.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ObservedRemoteGuardTest {
    @Test fun rawSftpLengthsAreValidatedBeforeCopyAndOpaqueAllocation() {
        for (n in listOf(0L, 5L, 0xffffffffL)) {
            val r = Buffer.PlainBuffer().putUInt32(n).putRawBytes(byteArrayOf(1, 2, 3, 4))
            try { SftpObservedHandle.dataLength(r, 4); fail() } catch (e: SftpIoException) { assertEquals(FailureCode.UNSUPPORTED, e.failure.code) }
            assertEquals(4, r.available())
        }
        val valid = Buffer.PlainBuffer().putUInt32(4).putRawBytes(byteArrayOf(1, 2, 3, 4))
        assertEquals(4, SftpObservedHandle.dataLength(valid, 4))
        val oversized = Buffer.PlainBuffer().putUInt32(4097).putRawBytes(ByteArray(4097))
        try { SftpObservedHandle.boundedBytes(oversized, 4096); fail() } catch (_: SftpIoException) { }
        assertEquals(4097, oversized.available())
    }
    @Test fun attributeDecoderRejectsUnknownFlagsAndPreservesActualTypeAndUnsignedPrincipals() {
        val r = Buffer.PlainBuffer().putUInt32(15).putUInt64(7).putUInt32(0xffffffffL).putUInt32(9).putUInt32(0x81a4).putUInt32(3).putUInt32(4)
        val a = SftpObservedHandle.attributes(r)
        assertEquals(net.schmizz.sshj.sftp.FileMode.Type.REGULAR, a.type); assertEquals(7L, a.size); assertEquals(-1, a.uid)
        try { SftpObservedHandle.attributes(Buffer.PlainBuffer().putUInt32(16)); fail() } catch (_: SftpIoException) { }
    }
    @Test fun budgetsCountActualPayloadAndDoNotInventSizeOrWireBytes() {
        val b = ObservedRemoteBudget(ObservedRemoteLimits(maxPayloadBytes = 4, maxDataRequests = 2, maxMetadataRequests = 1))
        b.request(); b.data(4); b.request(); b.data(0)
        try { b.request(); fail() } catch (_: SftpIoException) { }
        try { b.data(1); fail() } catch (_: SftpIoException) { }
        b.metadata(); try { b.metadata(); fail() } catch (_: SftpIoException) { }
    }
    @Test fun cancellationWaitsActualKnownResultCallbackBeforeReturning() = runBlocking {
        val started = CountDownLatch(1); val release = CountDownLatch(1); val returned = CompletableDeferred<Unit>()
        var captured = false; var aborted = false
        val worker = launch(Dispatchers.Default) {
            try { observedIo({ aborted = true }) { started.countDown(); release.await(5, TimeUnit.SECONDS); captured = true } }
            finally { returned.complete(Unit) }
        }
        assertTrue(withContext(Dispatchers.IO) { started.await(5, TimeUnit.SECONDS) })
        worker.cancel(); delay(20); assertFalse(returned.isCompleted)
        release.countDown(); worker.join(); assertTrue(aborted); assertTrue(captured); assertTrue(returned.isCompleted)
    }
    @Test fun defaultStrictAndWrongContextRefuseBeforeConnectionOrBytes() = runBlocking {
        val endpoint = RemoteEndpoint(EndpointId("sftp"), RemoteProtocol.SFTP, "example.invalid", 22)
        val b = SftpStorageBackend(emptyList())
        val source = ObservedPathSource(Location.Remote(endpoint, AbsolutePath("/file")), PathObservation("file", ObjectEvidence(null, null), EntryMetadata(type = Metadata.Reported(EntryType.REGULAR_FILE))))
        assertEquals(FailureCode.UNSUPPORTED, (b.openReadObserved(source) as Outcome.Failed).failure.code)
        assertEquals(setOf(ObservedPathInterpretation.SFTP_PATH_RESOLUTION), b.observedPathInterpretations())
        assertFalse(ObservedPathVerb.DELETE in b.observedPathCapabilities()); assertFalse(ObservedPathVerb.RENAME in b.observedPathCapabilities())
        b.close()
    }
    @Test fun failedActualTransportClosureStaysStickyEvenAfterLaterFileClosure() = runBlocking {
        val path = java.nio.file.Files.createTempFile("observed-close-", ".bin")
        val fd = java.nio.channels.FileChannel.open(path, java.nio.file.StandardOpenOption.WRITE)
        var closes = 0
        val writer = object : RemoteObservedWriter() {
            override fun abortTransport() { throw java.io.IOException("Injected actual transport close refusal") }
            override suspend fun writeOwned(buffer: ByteArray, offset: Int, length: Int) { fd.write(java.nio.ByteBuffer.wrap(buffer, offset, length)) }
            override suspend fun finishOwned(): ObservedPathMutationReceipt = error("Not finished")
            override suspend fun closeOwned() { closes++; fd.close() }
        }
        try {
            writer.write(byteArrayOf(1))
            try { writer.abort(); fail() } catch (_: java.io.IOException) { }
            repeat(2) { try { writer.closeAndJoin(); fail("Uncertain transport cannot report successful join") } catch (_: Exception) { } }
            assertEquals(1, closes); assertFalse(fd.isOpen); assertArrayEquals(byteArrayOf(1), java.nio.file.Files.readAllBytes(path))
        } finally { fd.close(); java.nio.file.Files.delete(path) }
    }

}
