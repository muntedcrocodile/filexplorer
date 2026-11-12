package dev.muntedcrocodile.filexplorer.remote

import kotlinx.coroutines.*
import okhttp3.*
import okio.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.nio.channels.FileChannel
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Actual OkHttp call engine + private file body/task, no HTTP/TLS/server proof. */
class DavOwnedCallTest {
    private class FileBody(val bytes: ByteArray, private val fault: Boolean = false, private val after: Boolean = false) : ResponseBody() {
        private val path = Files.createTempFile("dav-owned-body", ".private")
        private val fd = FileChannel.open(path, java.nio.file.StandardOpenOption.READ, java.nio.file.StandardOpenOption.WRITE)
        val closes = AtomicInteger()
        init { fd.write(ByteBuffer.wrap(bytes)); fd.position(0) }
        private val actual = object : Source {
            override fun timeout() = Timeout.NONE
            override fun read(sink: Buffer, byteCount: Long): Long {
                val buffer = ByteBuffer.allocate(minOf(byteCount, 32768).toInt())
                val n = fd.read(buffer); if (n > 0) sink.write(buffer.array(), 0, n); return n.toLong()
            }
            override fun close() {
                closes.incrementAndGet()
                if (!fault || after) fd.close()
                if (fault) throw IOException("Actual source native close fault")
            }
        }.buffer()
        override fun contentType(): MediaType? = null
        override fun contentLength() = bytes.size.toLong()
        override fun source(): BufferedSource = actual
        fun teardown() { fd.close(); Files.delete(path) }
    }
    private fun client(body: FileBody, enter: CountDownLatch? = null, release: CountDownLatch? = null, guard: (Response) -> Response) =
        OkHttpClient.Builder().addInterceptor { chain -> guard(chain.proceed(chain.request())) }.addInterceptor { chain ->
        enter?.countDown(); check(release?.await(5, TimeUnit.SECONDS) != false)
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(201).message("Private body only").body(body).build()
    }.build()
    private val request = Request.Builder().url("https://example.invalid/chosen/file").build()

    @Test fun lateActualResponseAndKnownResultCallbackAreJoinedBeforeSettlement() = runBlocking {
        val body = FileBody("actual-private-file".toByteArray()); val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val callbackEntered = CompletableDeferred<Unit>(); val callbackRelease = CompletableDeferred<Unit>()
        lateinit var actual: Call
        val owner = DavOwnedCall { guard -> client(body, entered, release, guard).newCall(request).also { actual = it } }
        val open = async { owner.execute { callbackEntered.complete(Unit); callbackRelease.await() } }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(3, TimeUnit.SECONDS) })
            open.cancel(); withTimeout(3000) { while (!actual.isCanceled()) delay(1) }
            release.countDown(); withTimeout(3000) { callbackEntered.await() }
            assertTrue(owner.snapshot().actualResponseCaptured)
            val closing = async { owner.settleCallAndResponse() }; delay(20)
            assertFalse(closing.isCompleted); assertEquals(0, body.closes.get())
            callbackRelease.complete(Unit); withTimeout(3000) { closing.await(); open.join() }
            assertTrue(open.isCancelled); assertEquals(1, body.closes.get())
            assertEquals(DavOwnedCall.Phase.CALL_AND_RESPONSE_SETTLED, owner.snapshot().phase)
            owner.settleCallAndResponse(); assertEquals(1, body.closes.get())
        } finally { release.countDown(); callbackRelease.complete(Unit); owner.settleCallAndResponse(); body.teardown() }
    }
    @Test fun failedActualSourceCloseBeforeOrAfterNativeCloseIsStickyAndResponseRetained() = runBlocking {
        for (after in listOf(false, true)) {
            val body = FileBody("real bytes".toByteArray(), true, after)
            val owner = DavOwnedCall { guard -> client(body, guard = guard).newCall(request) }
            try {
                owner.execute(); assertEquals("real bytes", owner.io { it.body.source().readUtf8() })
                repeat(2) { try { owner.settleCallAndResponse(); fail() } catch (_: IllegalStateException) {} }
                assertEquals(1, body.closes.get()); assertTrue(owner.snapshot().actualResponseCaptured)
                assertEquals(DavOwnedCall.Phase.CLOSE_FAILED, owner.snapshot().phase)
                assertFalse(owner.snapshot().actualTaskRunning)
            } finally { body.teardown() }
        }
    }
    @Test fun abortBeforeFactoryDoesNotAllocateOrExecuteAndIsNotTransportRetirement() = runBlocking {
        val allocations = AtomicInteger(); val owner = DavOwnedCall { allocations.incrementAndGet(); error("Must not allocate") }
        owner.abort()
        try { owner.execute(); fail() } catch (_: IllegalStateException) {}
        owner.settleCallAndResponse()
        assertEquals(0, allocations.get()); assertFalse(owner.snapshot().actualCallCaptured)
        assertEquals(DavOwnedCall.Phase.CALL_AND_RESPONSE_SETTLED, owner.snapshot().phase)
    }

    @Test fun failedKnownResultCallbackKeepsActualResponseAndStickyFailureAfterTaskJoin() = runBlocking {
        val body = FileBody("known acknowledged output".toByteArray())
        val owner = DavOwnedCall { guard -> client(body, guard = guard).newCall(request) }
        val callbacks = AtomicInteger()
        try {
            try { owner.execute { callbacks.incrementAndGet(); throw IOException("Injected custody capture failure") }; fail() }
            catch (_: IOException) { }
            assertEquals(1, callbacks.get()); assertTrue(owner.snapshot().actualResponseCaptured)
            repeat(2) { try { owner.settleCallAndResponse(); fail("Failed capture cannot become settled success") }
                catch (_: IllegalStateException) { } }
            assertEquals(1, body.closes.get())
            assertEquals(DavOwnedCall.Phase.CLOSE_FAILED, owner.snapshot().phase)
            assertFalse(owner.snapshot().actualTaskRunning)
        } finally { body.teardown() }
    }
}
