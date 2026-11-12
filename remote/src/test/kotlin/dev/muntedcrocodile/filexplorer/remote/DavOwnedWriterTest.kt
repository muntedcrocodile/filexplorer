package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import okhttp3.*
import okio.buffer
import okio.sink
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.io.FileOutputStream

/** Actual one-shot request body to fsynced private file, NOT HTTP/server success evidence. */
class DavOwnedWriterTest {
    private fun profile() = WebDavProfile(RemoteEndpoint(EndpointId("writer-only"), RemoteProtocol.HTTPS_WEBDAV, "example.invalid", 443), WebDavCredentials { error("No auth/network") })
    @Test fun actualBodyIsBackpressuredByteExactAndCountOnlyKnownAfterCompleteSink() = runBlocking {
        val data = ByteArray(70001) { (it * 17).toByte() }; val path = Files.createTempFile("dav-one-shot", ".private")
        val registry = OwnedIoRegistry("backend"); val lease = DavBackendLease(registry, "backend", OwnedIoOperation.WRITER_PREFLIGHT, operationId = "actual-local-test")
        var count: Long? = null; var known = 0; var preflight = 0
        val p = profile()
        val base = OkHttpClient.Builder().addInterceptor { c ->
            FileOutputStream(path.toFile()).use { file ->
                val sink = file.sink().buffer(); c.request().body!!.writeTo(sink); sink.flush(); file.fd.sync()
            }
            Response.Builder().request(c.request()).protocol(Protocol.HTTP_1_1).code(201).message("Private only").body(ResponseBody.create(null, "")).build()
        }.build()
        val writer = DavObservedWriter(data.size.toLong(), { preflight++ },
            open = { body -> lease.adopt(DavOwnedTransport(p, base, { Request.Builder().url("https://example.invalid/file").put(body).build() })) },
            capture = { assertEquals(201, it.code); known++ }, retire = lease::retire, abortOwner = lease::abort, closeOwner = lease::close,
            complete = { _, actual -> count = actual; davReject(FailureCode.UNSUPPORTED, "No protocol proof in private fixture") })
        try {
            assertEquals(0, preflight)
            writer.write(data, 0, data.size)
            try { writer.finish(); fail() } catch (e: WebDavIoException) { assertEquals(FailureCode.UNSUPPORTED, e.failure.code) }
            writer.closeAndJoin(); writer.closeAndJoin()
            assertEquals(1, preflight); assertEquals(1, known); assertEquals(data.size.toLong(), count)
            assertArrayEquals(data, Files.readAllBytes(path)); assertTrue((registry.inspectOwnedIo() as Outcome.Success).value.entries.isEmpty())
        } finally { writer.closeAndJoin(); Files.delete(path) }
    }
    @Test fun earlyActual201RetainsKnownResultButNeverInventsCompleteBodyCount() = runBlocking {
        val p = profile(); val registry = OwnedIoRegistry("backend"); val lease = DavBackendLease(registry, "backend", OwnedIoOperation.WRITER_PREFLIGHT)
        var capture = 0; var complete = false
        val base = OkHttpClient.Builder().addInterceptor { c -> Response.Builder().request(c.request()).protocol(Protocol.HTTP_1_1).code(201)
            .message("Private early response").body(ResponseBody.create(null, "")).build() }.build()
        val writer = DavObservedWriter(100, {},
            open = { body -> lease.adopt(DavOwnedTransport(p, base, { Request.Builder().url("https://example.invalid/file").put(body).build() })) },
            capture = { capture++ }, retire = lease::retire, abortOwner = lease::abort, closeOwner = lease::close,
            complete = { _, count -> assertNull(count); complete = true; davReject(FailureCode.AMBIGUOUS_OUTCOME, "Unknown body, known result retained") })
        try {
            try { writer.finish(); fail() } catch (e: WebDavIoException) { assertEquals(FailureCode.AMBIGUOUS_OUTCOME, e.failure.code) }
            assertEquals(1, capture); assertTrue(complete); writer.closeAndJoin()
        } finally { writer.closeAndJoin() }
    }
}
