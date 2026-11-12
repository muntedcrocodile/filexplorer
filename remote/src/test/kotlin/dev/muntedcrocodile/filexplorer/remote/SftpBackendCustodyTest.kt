package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Actual native socket retirement + backend reservation integration. No server/auth/fixture proof. */
class SftpBackendCustodyTest {
    private fun profile(): SftpProfile {
        val wire = ByteArrayOutputStream()
        DataOutputStream(wire).use { it.writeInt(11); it.writeBytes("ssh-ed25519"); it.writeInt(32); it.write(ByteArray(32)) }
        val pin = SftpHostKey.fromOpenSshPublicKey("ssh-ed25519 " + Base64.getEncoder().encodeToString(wire.toByteArray()))
        return SftpProfile(RemoteEndpoint(EndpointId("custody-only"), RemoteProtocol.SFTP, "example.invalid", 22), "test",
            listOf(pin), SftpCredentials { error("No authentication/network in this test") })
    }
    private class FaultSocket(val fault: String) : OwnedSshSocket() {
        val closes = AtomicInteger()
        override fun closeNativeSocket() {
            closes.incrementAndGet()
            if (fault == "before") throw IOException("Before native close")
            super.closeNativeSocket()
            throw IOException("After native close")
        }
        fun disposeTestOnly() { super.closeNativeSocket() }
    }
    private fun <T> Outcome<T>.ok(): T = (this as Outcome.Success).value
    @Test fun failedActualRetirementKeepsSamePreflightFactsAndCannotBecomeLaterSuccessfulClose() = runBlocking {
        for (fault in listOf("before", "after")) {
            val socket = FaultSocket(fault); val custody = SftpOwnedCustody(1, { socket }, { _, _ -> })
            val registry = OwnedIoRegistry("test-backend")
            val location = Location.Remote(profile().endpoint, AbsolutePath("/chosen"))
            val lease = SftpBackendLease(registry, "test-backend", OwnedIoOperation.WRITER_PREFLIGHT,
                parent = ObservedPathDirectory(location, PathObservation("chosen", ObjectEvidence(null, null), EntryMetadata(type = Metadata.Reported(EntryType.DIRECTORY)))),
                attribution = location, operationId = "actual-preflight")
            val c = SftpConnection.owned(profile(), {}, custody); lease.attach(c)
            try {
                repeat(2) { try { lease.close(); fail("Unconfirmed raw close cannot release preflight") } catch (_: SftpIoException) { } }
                val facts = registry.inspectOwnedIo().ok().entries.single()
                assertEquals(ObservedReadState.CLOSE_FAILED, facts.phase); assertEquals("actual-preflight", facts.operationId)
                assertEquals(location, facts.parent!!.location); assertSame(c, lease.actual); assertSame(c, custody.connections().single())
                assertEquals(1, socket.closes.get())
            } finally { socket.disposeTestOnly() }
        }
    }
    @Test fun scheduledCloseCannotReleaseActualPreflightBeforeAdmittedCallSettles() = runBlocking {
        val registry = OwnedIoRegistry("test-backend"); val custody = SftpOwnedCustody()
        val lease = SftpBackendLease(registry, "test-backend", OwnedIoOperation.WRITER_PREFLIGHT, operationId = "pending")
        val c = SftpConnection.owned(profile(), {}, custody); lease.attach(c)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val io = async { c.io { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); 17 } }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(3, TimeUnit.SECONDS) })
            val closing = async { lease.close() }; delay(30)
            assertFalse(closing.isCompleted); assertEquals(1, registry.inspectOwnedIo().ok().entries.size)
            release.countDown(); assertEquals(17, io.await()); withTimeout(3000) { closing.await() }
            lease.close(); assertTrue(registry.inspectOwnedIo().ok().entries.isEmpty()); assertTrue(c.closeDisposition().retired)
        } finally { release.countDown(); io.join(); retireSftp(c) }
    }
    @Test fun realBackendCapturesOwnedReadBeforeAllocatorOrMetadataAndAbortPreventsNetwork() = runBlocking {
        val p = profile(); val b = SftpStorageBackend(listOf(p))
        val source = ObservedPathSource(Location.Remote(p.endpoint, AbsolutePath("/file")), PathObservation("file", ObjectEvidence(null, null), EntryMetadata(type = Metadata.Reported(EntryType.REGULAR_FILE))), ObservedPathInterpretation.SFTP_PATH_RESOLUTION)
        var actual: OwnedObservedRead? = null
        val result = b.openReadOwnedObserved(ObservedReadRequest(source, java.time.Instant.EPOCH, 100)) {
            actual = it
            assertEquals(ObservedReadState.OPENING, it.snapshot().state)
            assertEquals(it.id, b.inspectOwnedIo().ok().entries.single().read!!.id)
            it.abort() // No client/task/credential/network acquisition is permitted afterward.
        }
        assertTrue(result is Outcome.Failed); assertEquals(ObservedReadState.CLOSED, actual!!.snapshot().state)
        assertTrue(b.inspectOwnedIo().ok().entries.isEmpty()); b.close()
    }
}
