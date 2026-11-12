package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Actual backend custody + native socket failures. No SMB auth/server byte success is simulated. */
class SmbBackendCustodyTest {
    private fun profile() = SmbProfile(RemoteEndpoint(EndpointId("backend-owned-only"), RemoteProtocol.SMB3, "example.invalid", 445, "chosen"),
        SmbCredentials { error("No credentials/network permitted") })
    private fun <T> Outcome<T>.ok(): T = (this as Outcome.Success).value
    private class Fault(val after: Boolean) : OwnedSmbSocket("example.invalid", 445, 1000) {
        val attempts = AtomicInteger()
        override fun closeNativeSocket() { attempts.incrementAndGet(); if (after) super.closeNativeSocket(); throw IOException("Native close fault") }
        fun teardownTestOnly() { super.closeNativeSocket() }
    }
    @Test fun actualPreflightRemainsInspectableWithExactParentOperationAfterUnknownNativeClose() = runBlocking {
        for (after in listOf(false, true)) {
            val socket = Fault(after); val held = SmbOwnedCustody(1) { socket }; val registry = OwnedIoRegistry("backend")
            val root = Location.Remote(profile().endpoint, AbsolutePath("/chosen"))
            val parent = ObservedPathDirectory(root, PathObservation("chosen", ObjectEvidence(null, null), EntryMetadata(type = Metadata.Reported(EntryType.DIRECTORY))))
            val lease = SmbBackendLease(registry, "backend", OwnedIoOperation.WRITER_PREFLIGHT, parent = parent, operationId = "caller-op")
            val c = SmbConnection.owned(profile(), {}, held); lease.attach(c)
            try {
                repeat(2) { try { lease.close(); fail() } catch (_: SmbIoException) { } }
                val fact = registry.inspectOwnedIo().ok().entries.single()
                assertEquals(parent, fact.parent); assertEquals("caller-op", fact.operationId); assertEquals(ObservedReadState.CLOSE_FAILED, fact.phase)
                assertSame(c, lease.actual); assertSame(c, held.connections().single()); assertEquals(1, socket.attempts.get())
            } finally { socket.teardownTestOnly() }
        }
    }
    @Test fun localRetirementCannotRemoveBackendReservationUntilActualAdmittedCallEnds() = runBlocking {
        val held = SmbOwnedCustody(); val registry = OwnedIoRegistry("backend")
        val lease = SmbBackendLease(registry, "backend", OwnedIoOperation.READ)
        val c = SmbConnection.owned(profile(), {}, held); lease.attach(c)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val call = async { c.io { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); 17 } }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(3, TimeUnit.SECONDS) })
            val closing = async { lease.close() }; delay(30)
            assertFalse(closing.isCompleted); assertEquals(1, registry.inspectOwnedIo().ok().entries.size)
            release.countDown(); assertEquals(17, call.await()); withTimeout(3000) { closing.await() }
            assertTrue(registry.inspectOwnedIo().ok().entries.isEmpty()); assertTrue(c.closeDisposition().retired)
            lease.close()
        } finally { release.countDown(); call.join(); retireSmb(c) }
    }
    @Test fun actualSmbBackendRetainsReadBeforeAnyAcquisitionAndAbortPreventsNetwork() = runBlocking {
        val p = profile(); val backend = SmbStorageBackend(listOf(p))
        val source = ObservedPathSource(Location.Remote(p.endpoint, AbsolutePath("/file")), PathObservation("file", ObjectEvidence(null, null),
            EntryMetadata(type = Metadata.Synthetic(EntryType.REGULAR_FILE, "Unmodified observed SMB provenance"))), ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE)
        var reader: OwnedObservedRead? = null
        val opened = backend.openReadOwnedObserved(ObservedReadRequest(source, java.time.Instant.EPOCH, 100)) {
            reader = it; assertEquals(ObservedReadState.OPENING, it.snapshot().state)
            assertEquals(it.id, backend.inspectOwnedIo().ok().entries.single().read!!.id); it.abort()
        }
        assertTrue(opened is Outcome.Failed); assertEquals(ObservedReadState.CLOSED, reader!!.snapshot().state)
        assertTrue(backend.inspectOwnedIo().ok().entries.isEmpty()); assertEquals(0, backend.activeConnectionCount); backend.close()
    }
}
