package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import okhttp3.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DavBackendCustodyTest {
    private fun profile() = WebDavProfile(RemoteEndpoint(EndpointId("owned-only"), RemoteProtocol.HTTPS_WEBDAV, "example.invalid", 443), WebDavCredentials { error("No auth/network") })
    private fun <T> Outcome<T>.ok() = (this as Outcome.Success).value
    private class Fault : OwnedDavSocket("example.invalid", 443, 1000) {
        val closes = AtomicInteger()
        override fun closeNativeSocket() { closes.incrementAndGet(); super.closeNativeSocket(); throw IOException("After actual native close") }
        fun teardown() { super.closeNativeSocket() }
    }
    @Test fun actualReturned201AndFailedCloseKeepSameLeaseWithExactOperationParentAndAddress() = runBlocking {
        val p = profile(); val registry = OwnedIoRegistry("backend")
        val root = Location.Remote(p.endpoint, AbsolutePath("/chosen/"))
        val parent = ObservedPathDirectory(root, PathObservation("chosen", ObjectEvidence(null, null), EntryMetadata(type = Metadata.Reported(EntryType.DIRECTORY))))
        val target = root.copy(path = AbsolutePath("/chosen/file"))
        val lease = DavBackendLease(registry, "backend", OwnedIoOperation.WRITER_PREFLIGHT, parent = parent, attribution = target, operationId = "op-exact")
        val raw = Fault()
        val base = OkHttpClient.Builder().addInterceptor { c -> Response.Builder().request(c.request()).protocol(Protocol.HTTP_1_1).code(201).message("Private only")
            .body(ResponseBody.create(null, "private local representation")).build() }.build()
        val actual = lease.adopt(DavOwnedTransport(p, base, { Request.Builder().url("https://example.invalid/chosen/file").build() }, { raw }))
        try {
            var captured: String? = null
            actual.execute { captured = it.request.url.encodedPath }
            repeat(2) { try { lease.close(); fail() } catch (_: WebDavIoException) {} }
            assertEquals("/chosen/file", captured); assertEquals(1, raw.closes.get())
            val fact = registry.inspectOwnedIo().ok().entries.single()
            assertEquals(parent, fact.parent); assertEquals(target, fact.attribution); assertEquals("op-exact", fact.operationId)
            assertEquals(ObservedReadState.CLOSE_FAILED, fact.phase); assertNotNull(fact.cleanupFailure)
            assertEquals(1, actual.disposition().heldResults); assertFalse(actual.disposition().retired)
        } finally { raw.teardown() }
    }
    @Test fun shutdownJoinsActualLateCallbackBeforeReleasingHealthyLease() = runBlocking {
        val p = profile(); val registry = OwnedIoRegistry("backend"); val lease = DavBackendLease(registry, "backend", OwnedIoOperation.OTHER)
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val base = OkHttpClient.Builder().addInterceptor { c -> Response.Builder().request(c.request()).protocol(Protocol.HTTP_1_1).code(201).message("Private only")
            .body(ResponseBody.create(null, "private")).build() }.build()
        val actual = lease.adopt(DavOwnedTransport(p, base, { Request.Builder().url("https://example.invalid/file").build() }))
        val open = async { runCatching { actual.execute { entered.complete(Unit); release.await() } } }
        try {
            withTimeout(3000) { entered.await() }
            val closing = async { lease.close() }; delay(20); assertFalse(closing.isCompleted)
            assertEquals(1, registry.inspectOwnedIo().ok().entries.size)
            release.complete(Unit); open.await(); withTimeout(3000) { closing.await() }
            assertTrue(actual.disposition().retired); assertTrue(registry.inspectOwnedIo().ok().entries.isEmpty())
            lease.close()
        } finally { release.complete(Unit); open.join() }
    }
    @Test fun concreteDavReadIsRetainedBeforeAcquisitionAndAbortPerformsNoNetwork() = runBlocking {
        val p = profile(); val backend = WebDavStorageBackend(listOf(p))
        val source = ObservedPathSource(Location.Remote(p.endpoint, AbsolutePath("/file")), PathObservation("file", ObjectEvidence(null, null),
            EntryMetadata(type = Metadata.Synthetic(EntryType.REGULAR_FILE, "DAV non-collection representation; POSIX type not reported"))), ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION)
        var read: OwnedObservedRead? = null
        val result = backend.openReadOwnedObserved(ObservedReadRequest(source, java.time.Instant.EPOCH, 100)) {
            read = it; assertEquals(ObservedReadState.OPENING, it.snapshot().state)
            assertEquals(it.id, backend.inspectOwnedIo().ok().entries.single().read!!.id); it.abort()
        }
        assertTrue(result is Outcome.Failed); assertEquals(ObservedReadState.CLOSED, read!!.snapshot().state)
        assertTrue(backend.inspectOwnedIo().ok().entries.isEmpty()); backend.close()
    }
}
