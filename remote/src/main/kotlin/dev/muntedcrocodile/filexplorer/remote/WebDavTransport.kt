package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.IOException
import java.net.Proxy
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.*

class WebDavIoException(val failure: Failure) : IOException(failure.message)
internal fun davReject(code: FailureCode, message: String): Nothing = throw WebDavIoException(Failure(code, message))
internal fun davFailure(e: Exception, mutation: Boolean): Failure = when (e) {
    is WebDavIoException -> e.failure
    is SSLException -> Failure(FailureCode.DENIED, "HTTPS certificate, hostname or TLS negotiation rejected")
    is IllegalArgumentException -> Failure(FailureCode.INVALID_INPUT, "Invalid DAV argument")
    else -> Failure(if (mutation) FailureCode.AMBIGUOUS_OUTCOME else FailureCode.DISCONNECTED, "HTTPS DAV IO failed")
}
internal suspend fun <T> davOutcome(location: Location?, mutation: Boolean = false, action: suspend () -> T): Outcome<T> = try {
    currentCoroutineContext().ensureActive()
    Outcome.Success(action())
} catch (e: CancellationException) { throw e
} catch (e: Exception) {
    val failure = davFailure(e, mutation)
    // Invalid URI input may itself contain userinfo/query secrets. Do not reflect it in errors.
    Outcome.Failed(failure.copy(location = if (failure.code == FailureCode.INVALID_INPUT) null else location))
}

internal class DavTransport(val profile: WebDavProfile) : AutoCloseable {
    private val lock = Any()
    private var closed = false
    private val calls = mutableSetOf<Call>()
    private val client: OkHttpClient
    init {
        val builder = OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).fastFallback(false)
            .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE).proxy(Proxy.NO_PROXY)
            .protocols(listOf(Protocol.HTTP_1_1)).connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
            .connectTimeout(profile.timeoutMillis.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(profile.timeoutMillis.toLong(), TimeUnit.MILLISECONDS)
            .writeTimeout(profile.timeoutMillis.toLong(), TimeUnit.MILLISECONDS)
            .callTimeout(profile.timeoutMillis.toLong(), TimeUnit.MILLISECONDS)
        if (profile.trust is WebDavTrust.PrivateCa) {
            val certificates = CertificateFactory.getInstance("X.509").generateCertificates(profile.trust.pem.inputStream())
            require(certificates.isNotEmpty()) { "Private CA certificates required" }
            val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) }
            certificates.forEachIndexed { i, certificate ->
                require(certificate is X509Certificate && certificate.basicConstraints >= 0) { "CA certificate required" }
                store.setCertificateEntry("profile-ca-$i", certificate)
            }
            val manager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
                .trustManagers.filterIsInstance<X509TrustManager>().single()
            val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }
            builder.sslSocketFactory(context.socketFactory, manager)
        }
        // Default hostname verification, no global trust store or security-provider edits.
        client = builder.build()
    }
    fun request(location: Location.Remote, method: String, headers: Map<String, String> = emptyMap(), data: ByteArray? = null): DavCall =
        requestBody(location, method, headers, if (method in setOf("PUT", "MKCOL")) object : RequestBody() {
            private val bytes = data ?: byteArrayOf()
            override fun contentType(): MediaType? = null
            override fun contentLength() = bytes.size.toLong()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
        } else data?.toRequestBody())
    /** Observed streaming only: one-shot caller body, no spool or placeholder. */
    fun requestBody(location: Location.Remote, method: String, headers: Map<String, String>, body: RequestBody?): DavCall {
        val url = DavPaths.url(profile, location.path.value)
        val builder = Request.Builder().url(url).header("Accept-Encoding", "identity").header("Cache-Control", "no-store")
        profile.credentials.acquire().use {
            builder.header("Authorization", Credentials.basic(it.username, String(it.password), Charsets.UTF_8))
        }
        headers.forEach { (name, value) -> builder.header(name, value) }
        builder.method(method, body)
        synchronized(lock) {
            if (closed) davReject(FailureCode.DISCONNECTED, "DAV backend closed")
            return DavCall(client.newCall(builder.build()).also { calls.add(it) }) { call -> synchronized(lock) { calls.remove(call) } }
        }
    }
    /** Constructed/adopted by the actual backend lease BEFORE execution/credentials/socket
     * allocation. Derived owned clients have separate pools/dispatchers; legacy is unchanged. */
    fun ownedRequest(location: Location.Remote, method: String, headers: Map<String, String> = emptyMap(),
        data: ByteArray? = null, body: RequestBody? = null): DavOwnedTransport {
        val url = DavPaths.url(profile, location.path.value)
        return DavOwnedTransport(profile, client, {
            synchronized(lock) { if (closed) davReject(FailureCode.DISCONNECTED, "DAV backend closed") }
            val builder = Request.Builder().url(url).header("Accept-Encoding", "identity").header("Cache-Control", "no-store")
            profile.credentials.acquire().use { builder.header("Authorization", Credentials.basic(it.username, String(it.password), Charsets.UTF_8)) }
            headers.forEach { (name, value) -> builder.header(name, value) }
            builder.method(method, body ?: data?.toRequestBody()).build()
        })
    }
    override fun close() {
        val current = synchronized(lock) { closed = true; calls.toList() }
        current.forEach { it.cancel() }
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }
}
internal class DavCall(private val call: Call, private val release: (Call) -> Unit) : AutoCloseable {
    @Volatile private var response: Response? = null
    private var closed = false
    suspend fun executeJoined(): Response = observedIo({ close() }) { executeBlocking() }
    private fun executeBlocking(): Response {
        val result = call.execute()
        synchronized(this) {
            if (closed) { result.close(); davReject(FailureCode.DISCONNECTED, "DAV call cancelled") }
            response = result
        }
        return result
    }
    suspend fun execute(mutation: Boolean = false): Response = io(mutation) {
        val result = call.execute()
        synchronized(this) {
            if (closed) { result.close(); davReject(FailureCode.DISCONNECTED, "DAV call cancelled") }
            response = result
        }
        result
    }
    suspend fun <T> io(mutation: Boolean = false, block: () -> T): T = try {
        blocking({ close() }, block)
    } catch (e: CancellationException) { throw e
    } catch (e: Exception) { throw WebDavIoException(davFailure(e, mutation)) }
    @Synchronized override fun close() {
        if (!closed) {
            closed = true
            call.cancel()
            response?.close()
            release(call)
        }
    }
}
internal fun davStatus(response: Response, mutation: Boolean = false, expected: Set<Int>) {
    if (response.code in expected) return
    val code = when (response.code) {
        401, 403 -> FailureCode.DENIED
        404, 410 -> FailureCode.NOT_FOUND
        412 -> FailureCode.CHANGED
        409, 405 -> FailureCode.CONFLICT
        423 -> FailureCode.DENIED
        in 300..399 -> if (mutation) FailureCode.AMBIGUOUS_OUTCOME else FailureCode.UNSUPPORTED
        501 -> FailureCode.UNSUPPORTED
        else -> if (mutation) FailureCode.AMBIGUOUS_OUTCOME else FailureCode.IO
    }
    davReject(code, if (response.code in 300..399) "DAV redirects are forbidden" else "DAV request rejected (HTTP ${response.code})")
}
