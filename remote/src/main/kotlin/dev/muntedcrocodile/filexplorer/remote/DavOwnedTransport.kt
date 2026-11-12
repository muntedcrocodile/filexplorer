package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import java.io.IOException
import java.util.concurrent.TimeUnit

internal data class DavLocalDisposition(val rawClose: OwnedDavSocket.RawClose?, val actualCalls: Int,
    val actualTlsCalls: Int, val nativeOutputCalls: Int, val heldResults: Int,
    val responseSourceClosed: Boolean, val tlsCleanupComplete: Boolean, val clientCleanupComplete: Boolean,
    val retired: Boolean, val failed: Boolean)

/** One actual HTTP request/candidate. Enclosing backend must retain this object BEFORE
 * execute or credentials/client/socket allocation. Legacy client itself remains untouched.
 */
internal class DavOwnedTransport(private val profile: WebDavProfile, private val base: OkHttpClient,
    private val request: () -> Request,
    private val socketFactory: () -> OwnedDavSocket = { OwnedDavSocket(profile.endpoint.host, profile.endpoint.port, profile.timeoutMillis) }) {
    private val lock = Any()
    private val closing = Mutex()
    @Volatile private var stopped = false
    @Volatile private var constructing = false
    @Volatile private var constructionFailed = false
    @Volatile private var raw: OwnedDavSocket? = null
    @Volatile private var tls: DavTlsCustody? = null
    @Volatile private var client: OkHttpClient? = null
    private var cleanupAttempted = false
    private var clientCleanupComplete = false
    private var failed = false
    private var final: DavLocalDisposition? = null
    private val call = DavOwnedCall(beforeCancel = ::revokeBeforeCancel) { guard ->
        constructing = true
        try {
            if (stopped) throw IOException("Owned DAV stopped before allocation")
            val actualRaw = socketFactory(); raw = actualRaw
            val actualTls = DavTlsCustody(actualRaw); tls = actualTls
            if (stopped) { actualTls.signalClose(); throw IOException("Owned DAV stopped during allocation") }
            val manager = base.x509TrustManager ?: throw IOException("Owned DAV original trust manager unavailable")
            val actualClient = base.newBuilder()
                .socketFactory(OwnedDavSocketFactory(actualRaw))
                .sslSocketFactory(OwnedDavTlsFactory(base.sslSocketFactory, actualTls, profile.endpoint.host, profile.endpoint.port), manager)
                .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
                .dispatcher(Dispatcher())
                .apply { interceptors().add(0, Interceptor { chain -> guard(chain.proceed(chain.request())) }) }
                .build()
            client = actualClient
            if (stopped) { actualTls.signalClose(); throw IOException("Owned DAV stopped before request") }
            actualClient.newCall(request())
        } catch (error: Throwable) { if (raw == null || client == null) constructionFailed = true; throw error }
        finally { constructing = false }
    }
    /** No blocking native close or TLS cleanup on the invoking (possibly Main) thread. */
    private fun revokeBeforeCancel() {
        stopped = true
        tls?.signalClose() ?: raw?.close()
    }
    fun signalClose() { revokeBeforeCancel(); call.abort() }
    suspend fun execute(onResponse: suspend (Response) -> Unit = {}) = call.execute(onResponse)
    suspend fun <T> io(action: (Response) -> T): T = call.io(action)
    fun disposition(): DavLocalDisposition = synchronized(lock) {
        final ?: run {
            val c = call.snapshot(); val t = tls; val r = raw
            DavLocalDisposition(r?.rawCloseState(), if (c.actualTaskRunning || constructing) 1 else 0,
                t?.actualCalls() ?: 0, r?.nativeOutputCalls() ?: 0, if (c.actualResponseCaptured) 1 else 0,
                c.responseSourceCloseAttempted && c.phase == DavOwnedCall.Phase.CALL_AND_RESPONSE_SETTLED,
                t?.cleanupComplete() ?: !constructing, clientCleanupComplete, false,
                failed || constructionFailed || t?.failed() == true || c.phase == DavOwnedCall.Phase.CLOSE_FAILED)
        }
    }
    suspend fun awaitLocalRetirement(): DavLocalDisposition = withContext(NonCancellable + Dispatchers.IO) { closing.withLock {
        synchronized(lock) { final }?.let { return@withLock it }
        signalClose(); call.joinActualCalls()
        val t = tls; val r = raw
        val confirmed = if (t != null) t.awaitTlsCleanup()
            else if (r != null) r.awaitRawClose() == OwnedDavSocket.RawClose.CONFIRMED else !constructing && !constructionFailed
        // Unknown raw suppresses source drain/client cleanup. Keep every exact concrete ref.
        if (r == null && !constructionFailed || r?.rawCloseState() == OwnedDavSocket.RawClose.CONFIRMED) {
            try { call.settleCallAndResponse() } catch (_: Throwable) { failed = true }
            if (!cleanupAttempted) {
                cleanupAttempted = true
                try {
                    client?.connectionPool?.evictAll()
                    client?.dispatcher?.executorService?.shutdown()
                    clientCleanupComplete = true // Actual method completion, not thread death.
                } catch (_: Throwable) { failed = true }
            }
        } else failed = true
        val c = call.snapshot()
        val success = confirmed && !constructing && !constructionFailed && !failed && t?.failed() != true &&
            c.phase == DavOwnedCall.Phase.CALL_AND_RESPONSE_SETTLED && clientCleanupComplete
        val result = DavLocalDisposition(r?.rawCloseState(), if (c.actualTaskRunning) 1 else 0, t?.actualCalls() ?: 0,
            r?.nativeOutputCalls() ?: 0, if (success) 0 else if (c.actualResponseCaptured) 1 else 0,
            c.phase == DavOwnedCall.Phase.CALL_AND_RESPONSE_SETTLED, t?.cleanupComplete() ?: confirmed,
            clientCleanupComplete, success, !success)
        synchronized(lock) { final = result }; result
    } }
}
