package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import okhttp3.*
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.net.Socket
import java.net.SocketOption
import java.net.StandardSocketOptions
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.*

/** Actual private sinks/socket calls and public TLS delegates. No authenticated HTTP/TLS proof. */
class DavOwnedTransportTest {
    private open class Raw(private val fault: Int = 0, val closeGate: CountDownLatch? = null) : OwnedDavSocket("example.invalid", 443, 1000) {
        val closes = AtomicInteger(); val entered = CountDownLatch(1)
        val path = Files.createTempFile("dav-raw", ".private")
        val sink = FileOutputStream(path.toFile())
        override fun nativeOutputStream(): OutputStream = sink
        override fun nativeInputStream(): InputStream = ByteArrayInputStream(byteArrayOf(1))
        override fun closeNativeSocket() {
            closes.incrementAndGet(); entered.countDown(); check(closeGate?.await(5, TimeUnit.SECONDS) != false)
            if (fault == 1) throw IOException("Native close before")
            super.closeNativeSocket()
            if (fault == 2) throw IOException("Native close after")
        }
        fun teardown() { super.closeNativeSocket(); sink.close(); Files.delete(path) }
    }
    private class CleanupTls(private val raw: Raw, private val closeFault: Int = 0) : SSLSocket() {
        val closes = AtomicInteger(); val notifyAttempts = AtomicInteger(); val handshakes = AtomicInteger()
        private val actual = SSLContext.getDefault().socketFactory.createSocket() as SSLSocket
        private val leased = raw.outputStream
        override fun close() { closes.incrementAndGet(); if (closeFault == 1) throw IOException("Before TLS cleanup"); notifyAttempts.incrementAndGet(); try { leased.write("close_notify".toByteArray()) } catch (_: IOException) {} ; actual.close(); if (closeFault == 2) throw IOException("After TLS cleanup") }
        override fun getInputStream() = raw.inputStream
        override fun getOutputStream() = leased
        override fun startHandshake() { handshakes.incrementAndGet() }
        override fun getSession() = actual.session
        override fun getSupportedCipherSuites() = actual.supportedCipherSuites
        override fun getEnabledCipherSuites() = actual.enabledCipherSuites
        override fun setEnabledCipherSuites(v: Array<String>) { actual.enabledCipherSuites = v }
        override fun getSupportedProtocols() = actual.supportedProtocols
        override fun getEnabledProtocols() = actual.enabledProtocols
        override fun setEnabledProtocols(v: Array<String>) { actual.enabledProtocols = v }
        override fun addHandshakeCompletedListener(v: HandshakeCompletedListener) = actual.addHandshakeCompletedListener(v)
        override fun removeHandshakeCompletedListener(v: HandshakeCompletedListener) = actual.removeHandshakeCompletedListener(v)
        override fun setUseClientMode(v: Boolean) { actual.useClientMode = v }
        override fun getUseClientMode() = actual.useClientMode
        override fun setNeedClientAuth(v: Boolean) { actual.needClientAuth = v }
        override fun getNeedClientAuth() = actual.needClientAuth
        override fun setWantClientAuth(v: Boolean) { actual.wantClientAuth = v }
        override fun getWantClientAuth() = actual.wantClientAuth
        override fun setEnableSessionCreation(v: Boolean) { actual.enableSessionCreation = v }
        override fun getEnableSessionCreation() = actual.enableSessionCreation
        override fun getSSLParameters() = actual.sslParameters
        override fun setSSLParameters(v: SSLParameters) { actual.sslParameters = v }
        override fun <T : Any?> setOption(name: SocketOption<T>, value: T): Socket = actual.setOption(name, value)
        override fun <T : Any?> getOption(name: SocketOption<T>): T = actual.getOption(name)
        override fun supportedOptions(): Set<SocketOption<*>> = actual.supportedOptions()
    }
    private fun factory(tls: SSLSocket) = object : SSLSocketFactory() {
        override fun getDefaultCipherSuites() = tls.enabledCipherSuites
        override fun getSupportedCipherSuites() = tls.supportedCipherSuites
        override fun createSocket(s: Socket, h: String, p: Int, close: Boolean) = tls
        override fun createSocket(h: String, p: Int): Socket = error("No network")
        override fun createSocket(h: String, p: Int, l: java.net.InetAddress, lp: Int): Socket = error("No network")
        override fun createSocket(h: java.net.InetAddress, p: Int): Socket = error("No network")
        override fun createSocket(h: java.net.InetAddress, p: Int, l: java.net.InetAddress, lp: Int): Socket = error("No network")
    }
    @Test fun everyPublicClosePathRevokesBeforeCleanupAndUnknownRawRemainsSticky() = runBlocking {
        for (fault in listOf(1, 2)) for (path in 0..5) {
            val raw = Raw(fault); val owner = DavTlsCustody(raw); val actual = CleanupTls(raw)
            val wrapped = owner.create(factory(actual), "example.invalid", 443)
            val out = wrapped.outputStream; val input = wrapped.inputStream
            out.write("before".toByteArray()); val before = Files.readAllBytes(raw.path)
            try {
                when(path) { 0 -> wrapped.close(); 1 -> out.close(); 2 -> input.close(); 3 -> wrapped.shutdownInput(); 4 -> wrapped.shutdownOutput(); else -> raw.close() }
                assertTrue(owner.revoked()); assertFalse(owner.awaitTlsCleanup()); assertFalse(owner.awaitTlsCleanup())
                try { out.write('X'.code); fail() } catch (_: IOException) {}
                assertEquals(1, raw.closes.get()); assertEquals(0, actual.closes.get()); assertEquals(0, actual.notifyAttempts.get())
                assertArrayEquals(before, Files.readAllBytes(raw.path)); assertTrue(owner.failed())
            } finally { raw.teardown() }
        }
    }
    @Test fun signalDoesNotWaitForNativeCloseAndFinalChunkFlushCannotGrowActualSink() = runBlocking {
        val gate = CountDownLatch(1); val raw = Raw(closeGate = gate); val owner = DavTlsCustody(raw); val actual = CleanupTls(raw)
        val wrapped = owner.create(factory(actual), "example.invalid", 443)
        val buffered = BufferedOutputStream(wrapped.outputStream, 9000)
        buffered.write("0\r\n\r\n".toByteArray()) // HTTP/1 final chunk buffered before cancellation.
        try {
            wrapped.close() // Must return before the actual native task is allowed to finish.
            assertTrue(withContext(Dispatchers.IO) { raw.entered.await(3, TimeUnit.SECONDS) })
            assertEquals(OwnedDavSocket.RawClose.IN_PROGRESS, raw.rawCloseState())
            try { buffered.close(); fail() } catch (_: IOException) {}
            assertEquals(0, Files.size(raw.path)); assertEquals(0, actual.closes.get())
            val finishing = async { owner.awaitTlsCleanup() }; delay(20); assertFalse(finishing.isCompleted)
            gate.countDown(); assertTrue(withTimeout(3000) { finishing.await() })
            assertEquals(1, actual.closes.get()); assertEquals(1, actual.notifyAttempts.get()); assertEquals(0, Files.size(raw.path))
        } finally { gate.countDown(); raw.teardown() }
    }
    @Test fun exactFactoriesRejectSecondCandidateAndTlsParametersRemainActualDelegateValues() = runBlocking {
        val raw = Raw(); val owner = DavTlsCustody(raw); val actual = CleanupTls(raw)
        val rawFactory = OwnedDavSocketFactory(raw); val tlsFactory = OwnedDavTlsFactory(factory(actual), owner, "example.invalid", 443)
        try {
            assertSame(raw, rawFactory.createSocket())
            try { raw.bind(null); fail() } catch (_: IOException) {}
            try { raw.sendUrgentData(1); fail() } catch (_: IOException) {}
            try { rawFactory.createSocket(); fail() } catch (_: IOException) {}
            val wrapped = tlsFactory.createSocket(raw, "example.invalid", 443, true) as SSLSocket
            assertArrayEquals(actual.enabledCipherSuites, wrapped.enabledCipherSuites)
            val parameters = actual.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS"; serverNames = listOf(SNIHostName("example.invalid")) }
            wrapped.sslParameters = parameters
            assertEquals("HTTPS", actual.sslParameters.endpointIdentificationAlgorithm)
            assertEquals(parameters.serverNames, wrapped.sslParameters.serverNames)
            wrapped.startHandshake(); assertEquals(1, actual.handshakes.get()); assertEquals(0, owner.actualCalls())
            try { tlsFactory.createSocket(raw, "other.invalid", 443, true); fail() } catch (_: IOException) {}
            try { wrapped.addHandshakeCompletedListener { error("Must not escape actual socket") }; fail() } catch (_: UnsupportedOperationException) {}
            assertNull(wrapped.channel)
        } finally { owner.awaitTlsCleanup(); raw.teardown() }
    }
    @Test fun actualOwnedTransportRetainsLate201CallbackAndNativeCloseFailureWithoutTlsClaim() = runBlocking {
        val p = WebDavProfile(RemoteEndpoint(EndpointId("test"), RemoteProtocol.HTTPS_WEBDAV, "example.invalid", 443), WebDavCredentials { error("No auth") })
        val bodyEntered = CountDownLatch(1); val bodyRelease = CountDownLatch(1)
        val returned = CompletableDeferred<Unit>(); val callbackRelease = CompletableDeferred<Unit>()
        val base = OkHttpClient.Builder().addInterceptor { c ->
            bodyEntered.countDown(); check(bodyRelease.await(5, TimeUnit.SECONDS))
            Response.Builder().request(c.request()).protocol(Protocol.HTTP_1_1).code(201).message("Private resource only").body(ResponseBody.create(null, "actual private response")).build()
        }.build()
        val raw = Raw(2)
        val transport = DavOwnedTransport(p, base, { Request.Builder().url("https://example.invalid/file").build() }, { raw })
        val open = async { runCatching { transport.execute { returned.complete(Unit); callbackRelease.await() } } }
        try {
            assertTrue(withContext(Dispatchers.IO) { bodyEntered.await(3, TimeUnit.SECONDS) })
            transport.signalClose(); bodyRelease.countDown(); withTimeout(3000) { returned.await() }
            val closing = async { transport.awaitLocalRetirement() }; delay(20); assertFalse(closing.isCompleted)
            callbackRelease.complete(Unit); assertTrue(open.await().isFailure); val disposition = withTimeout(3000) { closing.await() }
            assertFalse(disposition.retired); assertTrue(disposition.failed); assertEquals(1, disposition.heldResults)
            assertEquals(OwnedDavSocket.RawClose.FAILED, disposition.rawClose); assertEquals(1, raw.closes.get())
            assertEquals(disposition, transport.awaitLocalRetirement())
        } finally { bodyRelease.countDown(); callbackRelease.complete(Unit); raw.teardown() }
    }
    @Test fun revokeHookRunsBeforeActualCancelAndHookFaultNeverBecomesHealthySettlement() = runBlocking {
        val raw = Raw(1); val owner = DavTlsCustody(raw)
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val cancelCount = AtomicInteger()
        val base = OkHttpClient.Builder().addInterceptor { c ->
            entered.countDown(); check(release.await(5, TimeUnit.SECONDS))
            Response.Builder().request(c.request()).protocol(Protocol.HTTP_1_1).code(201).message("Private only")
                .body(ResponseBody.create(null, "known private result")).build()
        }.build()
        val helper = DavOwnedCall(beforeCancel = { owner.signalClose(); throw IOException("Injected after revoke") }) { guard ->
            val actual = base.newBuilder().apply { interceptors().add(0, Interceptor { c -> guard(c.proceed(c.request())) }) }.build()
                .newCall(Request.Builder().url("https://example.invalid/file").build())
            object : Call by actual {
                override fun cancel() { assertTrue(owner.revoked()); assertNotEquals(OwnedDavSocket.RawClose.UNATTEMPTED, raw.rawCloseState()); cancelCount.incrementAndGet(); actual.cancel() }
            }
        }
        val open = async { runCatching { helper.execute() } }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(3, TimeUnit.SECONDS) })
            helper.abort(); release.countDown(); assertTrue(open.await().isFailure)
            assertFalse(owner.awaitTlsCleanup())
            repeat(2) { try { helper.settleCallAndResponse(); fail() } catch (_: IllegalStateException) {} }
            assertEquals(1, cancelCount.get()); assertEquals(1, raw.closes.get())
            assertEquals(DavOwnedCall.Phase.CLOSE_FAILED, helper.snapshot().phase)
            assertTrue(helper.snapshot().actualResponseCaptured)
        } finally { release.countDown(); raw.teardown() }
    }

    @Test fun actualTlsCleanupFailureBeforeOrAfterCloseRemainsStickyAfterConfirmedRaw() = runBlocking {
        for (fault in listOf(1, 2)) {
            val raw = Raw(); val owner = DavTlsCustody(raw); val actual = CleanupTls(raw, fault)
            owner.create(factory(actual), "example.invalid", 443)
            try {
                assertFalse(owner.awaitTlsCleanup()); assertFalse(owner.awaitTlsCleanup())
                assertEquals(OwnedDavSocket.RawClose.CONFIRMED, raw.rawCloseState())
                assertEquals(1, raw.closes.get()); assertEquals(1, actual.closes.get()); assertTrue(owner.failed())
                assertFalse(owner.cleanupComplete()); assertEquals(0, Files.size(raw.path))
            } finally { raw.teardown() }
        }
    }

    @Test fun actualAdmittedTlsReadMustSettleEvenAfterRawCloseIsConfirmed() = runBlocking {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val file = Files.createTempFile("dav-read", ".private"); Files.write(file, byteArrayOf(23))
        val input = FileInputStream(file.toFile())
        val raw = object : Raw() {
            override fun nativeInputStream() = object : InputStream() {
                override fun read(): Int { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); return input.read() }
            }
        }
        val owner = DavTlsCustody(raw); val actual = CleanupTls(raw)
        val wrapped = owner.create(factory(actual), "example.invalid", 443)
        val read = async(Dispatchers.IO) { wrapped.inputStream.read() }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(3, TimeUnit.SECONDS) }); assertEquals(1, owner.actualCalls())
            wrapped.shutdownInput(); assertEquals(OwnedDavSocket.RawClose.CONFIRMED, raw.awaitRawClose())
            val closing = async { owner.awaitTlsCleanup() }; delay(20)
            assertFalse(closing.isCompleted); assertEquals(0, actual.closes.get())
            release.countDown(); assertEquals(23, read.await()); assertTrue(withTimeout(3000) { closing.await() })
            assertEquals(0, owner.actualCalls()); assertEquals(1, actual.closes.get())
        } finally { release.countDown(); read.join(); input.close(); Files.delete(file); raw.teardown() }
    }

    @Test fun genericSocketOptionsUseActualTlsDelegateWithoutReturningIt() = runBlocking {
        val raw = Raw(); val owner = DavTlsCustody(raw); val actual = CleanupTls(raw)
        val wrapped = owner.create(factory(actual), "example.invalid", 443)
        try {
            actual.setOption(StandardSocketOptions.TCP_NODELAY, false)
            assertSame(wrapped, wrapped.setOption(StandardSocketOptions.TCP_NODELAY, true))
            assertTrue(actual.getOption(StandardSocketOptions.TCP_NODELAY))
            assertEquals(actual.getOption(StandardSocketOptions.TCP_NODELAY), wrapped.getOption(StandardSocketOptions.TCP_NODELAY))
            assertEquals(actual.supportedOptions(), wrapped.supportedOptions()); assertEquals(0, owner.actualCalls())
            wrapped.close(); assertTrue(owner.awaitTlsCleanup())
            try { wrapped.getOption(StandardSocketOptions.TCP_NODELAY); fail() } catch (_: IOException) { }
        } finally { owner.awaitTlsCleanup(); raw.teardown() }
    }

}
