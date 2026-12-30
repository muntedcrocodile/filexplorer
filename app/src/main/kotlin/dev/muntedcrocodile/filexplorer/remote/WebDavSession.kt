// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.opaqueEntityTag
import dev.muntedcrocodile.filexplorer.fs.sameValidator
import dev.muntedcrocodile.filexplorer.fs.strongEntityTag
import dev.muntedcrocodile.filexplorer.fs.validateName
import dev.muntedcrocodile.filexplorer.fs.weakEntityTag
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.Pipe
import okio.buffer
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeoutException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** WebDAV over HTTPS. Paths are relative to the connection's server folder ("/" = that folder). */
class WebDavSession internal constructor(
    private val conn: Connection,
    private val client: OkHttpClient,
    private val base: HttpUrl,
    val auth: HttpAuth,
) : ProtocolSession {
    // The dispatcher stops tracking synchronous calls as soon as headers arrive.
    // Keep tracking through response-body reads, including streaming downloads.
    private val calls = ConcurrentHashMap.newKeySet<Call>()
    private val pipes = ConcurrentHashMap.newKeySet<Pipe>()
    private val waits = ConcurrentHashMap.newKeySet<CountDownLatch>()
    private val listener = object : EventListener() {
        override fun callStart(call: Call) {
            calls.add(call)
            if (closed) call.cancel()
        }
        override fun callEnd(call: Call) { calls.remove(call) }
        override fun callFailed(call: Call, ioe: IOException) { calls.remove(call) }
    }

    /** When the server last began an answer on each connection. A slow download counts as a pause. */
    private val answered = ConcurrentHashMap<okhttp3.Connection, Long>()

    // WebDAV methods must never turn into a GET or move to another resource.
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).eventListener(listener)
        .authenticator { route, response ->
            // After a challenge, no second automatic follow-up is safe for a mutation.
            if (response.request.method.isMutation() && response.priorResponse != null) null
            else auth.authenticate(route, response)
        }
        .addInterceptor { chain ->
            // WebDAV also connects in the middle of a session. Android can block that before anything was sent.
            val sent = chain.request().tag(Sent::class.java) ?: Sent()
            val request = chain.request().newBuilder().tag(Sent::class.java, sent).build()
            var response: Response? = null
            while (response == null) {
                try {
                    response = chain.proceed(request)
                } catch (e: IOException) {
                    val blocked = if (sent.value || closed) null else LocalNetwork.blocked(conn, networkError(conn.host, e))
                    if (blocked == null || !LocalNetwork.waited(conn, blocked)) throw e
                }
            }
            response
        }
        .addNetworkInterceptor(auth)
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            request.tag(Sent::class.java)?.value = true
            // An upload sends its headers first. TCP would hold back its contents until the server confirms them.
            chain.connection()?.socket()?.tcpNoDelay = true
            val response = chain.proceed(request)
            chain.connection()?.let { answered[it] = clock() }
            // OkHttp repeats a request after "Retry-After: 0". For a mutation that is unsafe, and
            // for any request it could send a wrong password a second time.
            if (response.code == 503) return@addNetworkInterceptor response.newBuilder().removeHeader("Retry-After").build()
            if (!request.method.isMutation()) return@addNetworkInterceptor response
            // Inspect the actual wire request here, after preemptive authentication. OkHttp
            // can restore the original request (without Authorization) before authenticate().
            val sent = request.header("Authorization")
            when {
                response.code == 401 && sent != null -> {
                    val stale = sent.startsWith("Digest ", true) && response.challenges().any {
                        it.scheme.equals("Digest", true) && it.authParams["stale"].equals("true", true)
                    }
                    if (stale) response else response.newBuilder().removeHeader("WWW-Authenticate").build()
                }
                else -> response
            }
        }.build()
    @Volatile private var closed = false

    companion object {
        private val XML = "application/xml; charset=utf-8".toMediaType()
        private val OCTETS = "application/octet-stream".toMediaType()

        /** Some servers wait only two seconds. The steps of a job follow each other faster than this. */
        private const val MAX_IDLE_MS = 1_000L

        fun baseUrl(conn: Connection): HttpUrl {
            val b = HttpUrl.Builder().scheme("https").host(conn.host.removePrefix("[").removeSuffix("]")).port(conn.port)
            RemotePaths.normalize(conn.basePath).split('/').filter { it.isNotEmpty() }.forEach { b.addPathSegment(it) }
            return b.build()
        }

        internal fun resourceUrl(base: HttpUrl, path: String, collection: Boolean = false): HttpUrl {
            val b = base.newBuilder()
            RemotePaths.normalize(path).split('/').filter { it.isNotEmpty() }.forEach { b.addPathSegment(it) }
            if (collection) b.addPathSegment("")
            return b.build()
        }

        /** The platform trust store, plus [caPem] (if given) trusted for this connection only. */
        fun trustManager(caPem: String): X509TrustManager {
            // Android builds even the platform trust manager on a BKS store, which only "BC" supplies.
            // Wait for an SSH or SMB session that is replacing that provider, or replace it now.
            Ssh.ensureCrypto()
            val system = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                .apply { init(null as KeyStore?) }.trustManagers.filterIsInstance<X509TrustManager>().first()
            if (caPem.isBlank()) return system
            val certs = try {
                CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(normalizeCa(caPem).toByteArray())).filterIsInstance<X509Certificate>()
            } catch (e: Exception) {
                throw FsException(FsError.INVALID, "The private certificate authority could not be read. Paste a PEM certificate (-----BEGIN CERTIFICATE-----).", e)
            }
            if (certs.isEmpty()) throw FsException(FsError.INVALID, "No certificate was found in the private certificate authority field.")
            val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
            certs.forEachIndexed { i, c -> ks.setCertificateEntry("private-ca-$i", c) }
            val private = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                .apply { init(ks) }.trustManagers.filterIsInstance<X509TrustManager>().first()
            return object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = system.checkClientTrusted(chain, authType)
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    try {
                        system.checkServerTrusted(chain, authType)
                    } catch (e: CertificateException) {
                        try { private.checkServerTrusted(chain, authType) } catch (_: CertificateException) { throw e }
                    }
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers + private.acceptedIssuers
            }
        }

        fun open(conn: Connection, creds: RemoteCredentials): WebDavSession = creds.signIn(conn) { signIn(conn, it) }

        private fun signIn(conn: Connection, login: RemoteCredentials): WebDavSession {
            val tm = trustManager(conn.caCertificatePem)
            val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
            val base = baseUrl(conn)
            var attempt = 0
            while (true) {
                val pw = login.password(conn, retry = attempt > 0)
                val auth = HttpAuth(conn.username, pw, base.host, base.port,
                    onAuthenticated = { login.authenticated(conn) }, onSending = { login.sendingPassword(conn) })
                val http = OkHttpClient.Builder()
                    .socketFactory(LocalNetworkSockets)
                    .sslSocketFactory(ssl.socketFactory, tm)
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(60, TimeUnit.SECONDS)
                    .writeTimeout(60, TimeUnit.SECONDS)
                    .build()
                val s = WebDavSession(conn, http, base, auth)
                val hook = RemoteCancellation.current?.onCancel(s::abort)
                try {
                    s.stat("/").also { if (it.type != EntryType.DIRECTORY) throw FsException(FsError.NOT_DIRECTORY, "The server folder ${conn.basePath} is not a WebDAV folder") }
                    return s
                } catch (e: FsException) {
                    s.close()
                    if (e.error == FsError.AUTH && (e.cause as? HttpStatus)?.code == 401 && auth.rejectedPassword) {
                        RemoteCancellation.current?.check()
                        login.rejected(conn, password = true)
                        if (++attempt < 3) continue
                        throw FsException(FsError.AUTH, "The server did not accept the user name or password.", e)
                    }
                    throw e
                } catch (e: Throwable) {
                    s.close()
                    throw e
                } finally {
                    hook?.close()
                }
            }
        }
    }

    /** Carries an HTTP status as a cause, for diagnostics without bodies or headers. */
    class HttpStatus(val code: Int) : IOException("HTTP $code")

    override val alive: Boolean get() = !closed
    override val moveChangesValidators: Boolean get() = true

    // ---- URLs and errors ----

    fun url(path: String, collection: Boolean = false): HttpUrl = resourceUrl(base, path, collection)

    private val basePath = RemotePaths.normalize(conn.basePath)

    /** Maps a decoded server path back to a connection path, or null when outside the server folder. */
    fun relative(serverPath: String): String? {
        val p = WebDavXml.trimSlash(serverPath)
        return when {
            basePath == "/" -> p
            p == basePath -> "/"
            p.startsWith("$basePath/") -> p.removePrefix(basePath)
            else -> null
        }
    }

    private fun statusError(code: Int, path: String, op: String): FsException {
        val (err, msg) = when (code) {
            401 -> FsError.AUTH to "The server did not accept the user name or password"
            403 -> FsError.ACCESS_DENIED to "Permission denied: $path"
            404, 410 -> FsError.NOT_FOUND to "Not found: $path"
            405 -> if (op == "MKCOL") FsError.EXISTS to "Already exists: $path" else FsError.UNSUPPORTED to "The server does not allow this here: $path"
            409 -> FsError.IO to "WebDAV conflict on $path (HTTP 409)"
            412 -> FsError.IO to "The item changed or a WebDAV condition failed: $path"
            423 -> FsError.ACCESS_DENIED to "The item is locked on the server: $path"
            507 -> FsError.IO to "The server is out of space"
            else -> FsError.IO to "The server refused the operation on $path (HTTP $code)"
        }
        return FsException(err, msg, HttpStatus(code))
    }

    private fun networkError(path: String, e: Throwable): FsException {
        if (e is FsException) return e
        // OkHttp reports the first failed route (e.g. IPv6 refused) and attaches the others as suppressed.
        val chain = (listOf(e) + e.suppressed).flatMap { generateSequence(it) { c -> c.cause }.toList() }
        if (chain.any { it is javax.net.ssl.SSLException }) {
            val text = chain.joinToString(" ") { it.message ?: "" }
            return when {
                chain.any { it is SSLPeerUnverifiedException } || text.contains("hostname", true) || text.contains("subject alternative", true) ->
                    FsException(FsError.AUTH, "The server's certificate does not match the address ${conn.host}.", e)
                chain.any { it is CertificateException || it is java.security.cert.CertPathValidatorException || it is java.security.cert.CertPathBuilderException } ||
                    text.contains("trust anchor", true) || text.contains("PKIX", false) || text.contains("certification path", true) ->
                    FsException(FsError.AUTH, "The server's certificate is not trusted. If the server uses a private certificate authority, add that authority's certificate to this connection.", e)
                else -> FsException(FsError.DISCONNECTED, "A secure connection to ${conn.host} could not be set up.", e)
            }
        }
        val mapped = Ssh.networkError(conn, e)
        return if (mapped.error == FsError.DISCONNECTED && e is IOException && e !is java.net.ConnectException && e !is java.net.UnknownHostException && e !is java.net.SocketTimeoutException)
            FsException(FsError.DISCONNECTED, "The connection to ${conn.host} failed while working on $path.", e)
        else mapped
    }

    /**
     * Servers close idle connections, Apache after five seconds. OkHttp only notices that after ten,
     * and a change that failed on such a connection must not be sent again. So after a pause every
     * request gets a new connection. OkHttp's own idle limit would not do, because its clock stops
     * while the phone sleeps.
     */
    private fun dropIdleConnections() {
        answered.keys.removeAll { it.socket().isClosed }
        val now = clock()
        if (answered.values.any { now - it !in 0..MAX_IDLE_MS }) http.connectionPool.evictAll()
    }

    private fun execute(req: Request, path: String): Response {
        if (closed) throw FsException(FsError.DISCONNECTED, "The connection was closed")
        dropIdleConnections()
        return try { http.newCall(req).execute() } catch (e: Exception) { throw networkError(path, e) }
    }

    private inline fun <T> call(req: Request, path: String, block: (Response) -> T): T = execute(req, path).use(block)

    // ---- PROPFIND ----

    /** [date] is the server's Date header, used only to judge how recent a weak validator is. */
    private data class Props(val items: List<Pair<String, DavResource>>, val complete: Boolean, val date: Long?)

    private fun propfind(path: String, depth: Int): Props {
        val props = readProperties(path, depth)
        if (!props.complete) throw FsException(FsError.IO, "Incomplete WebDAV response")
        return props
    }

    private fun readProperties(path: String, depth: Int): Props {
        val u = url(path, collection = depth == 1 || path == "/")
        val req = Request.Builder().url(u).header("Depth", depth.toString())
            .method("PROPFIND", WebDavXml.PROPFIND_BODY.toRequestBody(XML)).build()
        val first = execute(req, path)
        val canonical = u.newBuilder().addPathSegment("").build()
        val redirect = first.code in setOf(301, 308) && !u.encodedPath.endsWith('/') &&
            first.headers.values("Location").singleOrNull()?.let { u.resolve(it) } == canonical
        val response = if (redirect) {
            first.close()
            execute(req.newBuilder().url(canonical).build(), path)
        } else first
        return response.use { r ->
            if (r.code != 207) throw statusError(r.code, path, "PROPFIND")
            val body = r.body.byteStream()
            val list = try { WebDavXml.listing(body, r.request.url.toString()) } catch (e: Exception) {
                throw FsException(FsError.IO, "The server sent a folder listing that could not be read", e)
            }
            val items = list.resources.map { res ->
                val name = relative(res.serverPath) ?: throw FsException(FsError.IO, "Unexpected WebDAV resource")
                // A decoded name must round-trip to the same resource before it can be used for I/O.
                val expected = if (depth == 0) r.request.url else url(name)
                if (!WebDavXml.samePath(res.encodedPath, expected.encodedPath, res.collection) ||
                    (redirect && !res.collection)) {
                    throw FsException(FsError.IO, "Unexpected WebDAV href for $path")
                }
                name to res
            }
            Props(items, list.complete, r.headers.getDate("Date")?.time)
        }
    }

    private fun toStat(path: String, r: DavResource) = RemoteStat(
        path = path, name = if (path == "/") "/" else RemotePaths.name(path),
        type = if (r.collection) EntryType.DIRECTORY else EntryType.FILE,
        size = if (r.collection) null else r.size, modified = r.modified, etag = r.etag,
        mimeType = if (r.collection) null else r.contentType,
    )

    override fun stat(path: String): RemoteStat = observe(path).stat

    /** One look at a resource, with the server's clock when it sent one. */
    private class Observation(val stat: RemoteStat, val date: Long?)

    private fun observe(path: String): Observation {
        val p = RemotePaths.normalize(path)
        val props = propfind(p, 0)
        val self = props.items.singleOrNull()?.takeIf { it.first == p }
            ?: throw FsException(FsError.IO, "Missing or ambiguous WebDAV response for $p")
        return Observation(toStat(p, self.second), props.date)
    }

    override fun list(path: String): List<RemoteStat> {
        val result = listing(path)
        if (!result.complete) throw FsException(FsError.IO, "Incomplete WebDAV listing")
        return result.entries
    }

    override fun listing(path: String): RemoteListing {
        val p = RemotePaths.normalize(path)
        val (items, complete) = readProperties(p, 1)
        val self = items.singleOrNull { it.first == p }
        if (self != null && !self.second.collection) throw FsException(FsError.NOT_DIRECTORY, "Not a folder: $p")
        val children = items.filter { it.first != p && RemotePaths.parent(it.first) == p }
        return RemoteListing(children.map { toStat(it.first, it.second) },
            complete && self != null && items.size == children.size + 1)
    }

    // ---- content ----

    private fun strongEtag(value: String?): String? = strongEntityTag(value)

    // ---- weak validators ----

    private fun weakEtag(value: String?): String? = weakEntityTag(value)

    private fun opaque(value: String?): String? = opaqueEntityTag(value)

    /** Two looks differ at most in the W/ prefix of the same validator (folders have no size). */
    private fun sameVersion(a: RemoteStat, b: RemoteStat) =
        a.type == b.type && a.size == b.size && a.modified == b.modified &&
            opaque(a.etag) != null && opaque(a.etag) == opaque(b.etag)

    /** The caller's [expected] version, under the shared ADR-0013 equivalence. */
    private fun matches(expected: Entry, actual: RemoteStat) =
        expected.type == actual.type && expected.size == actual.size && expected.modified == actual.modified &&
            sameValidator(expected.etag, expected.size, expected.modified, actual.etag, actual.size, actual.modified)

    /** A weak validator for a change within [WeakValidatorWait.windowMs] of the server's (else our) clock. */
    private fun recentlyWeak(look: Observation): Boolean {
        if (weakEtag(look.stat.etag) == null) return false
        val modified = look.stat.modified ?: return false
        val policy = weakWait
        val now = look.date ?: clock()
        // HTTP dates have one-second resolution. Our own clock may also be skewed.
        val skew = if (look.date != null) 1_000 else policy.localSkewMs
        return modified >= now - policy.windowMs - skew && modified <= now + skew
    }

    internal data class WeakValidatorWait(
        val windowMs: Long = 2_000,
        val localSkewMs: Long = 5_000,
        val stepMs: Long = 500,
        val attempts: Int = 5,
        val totalMs: Long = 3_000,
    )
    internal var weakWait = WeakValidatorWait()
    internal var clock: () -> Long = System::currentTimeMillis

    private class Settled(val stat: RemoteStat, val sameVersion: Boolean)

    /**
     * Apache serves W/ for anything modified within the last second. When [first] is such a
     * fresh weak validator, wait briefly and [look] again, within a small bound. Each later look
     * must be the same version apart from the W/ prefix; otherwise it is reported as a change.
     * The result is the observation to bind to. Callers still require a strong validator.
     */
    private fun settle(first: Observation, look: () -> Observation): Settled {
        val policy = weakWait
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(policy.totalMs)
        var current = first
        var attempts = 0
        while (recentlyWeak(current) && attempts < policy.attempts) {
            val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (left <= 0) break
            pause(minOf(policy.stepMs, left))
            attempts++
            val next = look()
            if (!sameVersion(current.stat, next.stat)) return Settled(next.stat, false)
            current = next
        }
        return Settled(current.stat, true)
    }

    /**
     * The one gate for every operation that needs a strong validator. Binds [first] to
     * [expected], settles a fresh weak validator, then requires the strong form.
     */
    private fun bindStrong(
        path: String, first: Observation, expected: (RemoteStat) -> Boolean,
        unsupported: String, changed: String, look: () -> Observation = { observe(path) },
    ): RemoteStat {
        if (!expected(first.stat)) throw FsException(FsError.IO, changed)
        val settled = settle(first, look)
        if (!settled.sameVersion) throw FsException(FsError.IO, changed)
        strongEtag(settled.stat.etag) ?: throw FsException(FsError.UNSUPPORTED, unsupported)
        return settled.stat
    }

    /** Waits for [ms], or less when the operation is cancelled or the session aborts. */
    private fun pause(ms: Long) {
        val scope = RemoteCancellation.current
        val latch = CountDownLatch(1)
        waits.add(latch)
        val hook = scope?.onCancel(latch::countDown)
        try {
            if (closed) latch.countDown()
            latch.await(ms, TimeUnit.MILLISECONDS)
        } finally {
            hook?.close()
            waits.remove(latch)
        }
        scope?.check()
        if (closed) throw FsException(FsError.DISCONNECTED, "The connection was closed")
    }

    /** A settled look for publication, so later version checks compare the strong validator. */
    override fun statForPublication(path: String): RemoteStat {
        val first = observe(path)
        return settle(first) { observe(path) }.stat
    }

    override fun openInput(path: String, offset: Long): InputStream = openInput(path, offset, null, null, null)

    internal fun openInput(
        path: String, offset: Long, expectedEtag: String?, expectedSize: Long?, expectedModified: Long?,
    ): InputStream {
        if (offset < 0) throw FsException(FsError.INVALID, "Negative file offset")
        val st = stat(path)
        if (st.type == EntryType.DIRECTORY) throw FsException(FsError.IS_DIRECTORY, "Is a folder: $path")
        val b = Request.Builder().url(url(path)).get().header("Accept-Encoding", "identity")
        if (offset > 0) b.header("Range", "bytes=$offset-")
        if (expectedEtag != null &&
            !sameValidator(expectedEtag, expectedSize, expectedModified, st.etag, st.size, st.modified)) {
            throw FsException(FsError.IO, "WebDAV representation changed")
        }
        (strongEtag(expectedEtag) ?: strongEtag(st.etag))?.let { b.header("If-Match", it) }
        val r = execute(b.build(), path)
        try {
            if (r.header("Content-Encoding")?.equals("identity", true) == false ||
                // A fresh Apache W/ validator can turn strong between PROPFIND and GET.
                (st.etag != null && r.header("ETag")?.let { it != st.etag && (opaque(it) == null || opaque(it) != opaque(st.etag)) } == true) ||
                (expectedEtag != null && r.header("ETag")?.let {
                    sameValidator(expectedEtag, expectedSize, expectedModified, it, st.size, st.modified)
                } != true)) {
                throw FsException(FsError.IO, "WebDAV representation changed")
            }
            var rangeLength: Long? = null
            when {
                r.code == 206 && offset > 0 -> {
                    val parts = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)
                        .matchEntire(r.header("Content-Range").orEmpty())?.groupValues
                        ?: throw FsException(FsError.IO, "Invalid WebDAV response range")
                    val first = parts[1].toLongOrNull()
                    val last = parts[2].toLongOrNull()
                    val total = parts[3].toLongOrNull()
                    val length = r.body.contentLength()
                    if (first != offset || last == null || last < offset ||
                        (total == null && parts[3] != "*") || (total != null && last != total - 1) ||
                        (st.size != null && last != st.size - 1) || (length >= 0 && length != last - offset + 1)) {
                        throw FsException(FsError.IO, "Invalid WebDAV response range")
                    }
                    if (length < 0) rangeLength = last - offset + 1
                }
                r.code == 416 && offset > 0 && st.size == offset && r.header("Content-Range") == "bytes */$offset" -> {
                    r.close()
                    return ByteArrayInputStream(ByteArray(0))
                }
                r.code != 200 -> throw statusError(r.code, path, "GET")
            }
            val stream = r.body.byteStream()
            if (rangeLength != null) return ExactRange(r, stream, rangeLength)
            if (r.code == 200 && offset > 0) {
                val length = r.body.contentLength()
                if (st.size != null && (offset > st.size || (length >= 0 && length != st.size))) {
                    throw FsException(FsError.IO, "Unexpected full WebDAV response length")
                }
                var left = offset
                while (left > 0) {
                    val n = stream.skip(left)
                    if (n > 0) left -= n
                    else if (stream.read() >= 0) left--
                    else throw FsException(FsError.IO, "WebDAV response ended before the requested offset")
                }
                if (length < 0 && st.size != null) return ExactRange(r, stream, st.size - offset)
            }
            return object : FilterInputStream(stream) {
                override fun close() { try { super.close() } finally { r.close() } }
            }
        } catch (failure: Throwable) {
            r.close()
            throw failure
        }
    }

    /** PUT can truncate on arrival, even if later cancelled. Only create a new stage here. */
    override fun writeWithReceipt(path: String, write: (OutputStream) -> Unit): String? =
        put(path, createOnly = true, write)

    /** Whether a request got a connection, so that some of it may have reached the server. */
    private class Sent { @Volatile var value = false }

    private fun uploadFailure(path: String, e: Throwable, sent: Sent): FsException {
        val error = networkError(path, e)
        if (error.error != FsError.DISCONNECTED) return error
        if (!sent.value) LocalNetwork.blocked(conn, error)?.let { return it }
        return FsException(FsError.IO, "Upload not confirmed. Check $path on the server before retrying.", error)
    }

    private fun put(path: String, createOnly: Boolean, write: (OutputStream) -> Unit): String? {
        if (closed) throw FsException(FsError.DISCONNECTED, "The connection was closed")
        lateinit var call: okhttp3.Call
        var writerFailure: Throwable? = null
        val body = object : RequestBody() {
            override fun contentType() = OCTETS
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                // Send the headers now. The server must not see an idle connection while the source is read.
                sink.flush()
                // Only OkHttp may complete the request body, after the callback returns.
                val stream = object : FilterOutputStream(sink.outputStream()) {
                    override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
                    override fun close() = flush()
                }
                try {
                    write(stream)
                } catch (failure: Throwable) {
                    writerFailure = failure
                    call.cancel()
                    throw failure
                }
            }
        }
        val sent = Sent()
        val request = Request.Builder().url(url(path)).put(body).tag(Sent::class.java, sent)
        if (createOnly) request.header("If-None-Match", "*")
        call = http.newCall(request.build())
        dropIdleConnections()
        try {
            return call.execute().use {
                checkMutation(it, path)
                it.header("ETag")
            }
        } catch (e: Exception) {
            throw writerFailure ?: uploadFailure(path, e, sent)
        }
    }

    override fun replaceContents(path: String, write: (OutputStream) -> Unit): Boolean {
        put(path, createOnly = false, write)
        return false
    }

    override fun openOutput(path: String, append: Boolean): OutputStream {
        if (append) throw FsException(FsError.UNSUPPORTED, "WebDAV uploads cannot be resumed; the file is sent again from the start")
        val pipe = Pipe(256 * 1024)
        pipe.sink.timeout().timeout(90, TimeUnit.SECONDS)
        pipes.add(pipe)
        if (closed) {
            pipes.remove(pipe)
            throw FsException(FsError.DISCONNECTED, "The connection was closed")
        }
        val body = object : RequestBody() {
            override fun contentType() = OCTETS
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                sink.flush() // as in put
                sink.writeAll(pipe.source)
            }
        }
        val sent = Sent()
        val req = Request.Builder().url(url(path)).put(body).tag(Sent::class.java, sent).build()
        val result = CompletableFuture<Unit>()
        // A streamed PUT may be the first authenticated call. Keep the borrower's
        // cancellation fence around any resulting credential commit on this worker.
        val cancellation = RemoteCancellation.current
        val worker = Thread({
            try {
                val response = cancellation?.run { execute(req, path) } ?: execute(req, path)
                response.use {
                    checkMutation(it, path)
                    result.complete(Unit)
                }
            } catch (e: Throwable) {
                result.completeExceptionally(uploadFailure(path, e, sent))
            } finally {
                pipes.remove(pipe)
                pipe.cancel() // unblock a writer if the server stopped reading early
            }
        }, "webdav-put")
        worker.isDaemon = true
        worker.start()
        val sink = pipe.sink.buffer()
        return object : OutputStream() {
            var closed = false
            private fun failure(e: Throwable): Throwable {
                if (result.isDone) return runCatching { result.get(); e }.getOrElse { (it as? ExecutionException)?.cause ?: it }
                return uploadFailure(path, e, sent)
            }
            override fun write(b: Int) { write(byteArrayOf(b.toByte()), 0, 1) }
            override fun write(b: ByteArray, off: Int, len: Int) {
                try { sink.write(b, off, len) } catch (e: IOException) { throw failure(e) }
            }
            override fun flush() { try { sink.emit() } catch (e: IOException) { throw failure(e) } }
            override fun close() {
                if (closed) return
                closed = true
                try { sink.close() } catch (e: IOException) { if (!result.isDone) throw failure(e) }
                try {
                    result.get(90, TimeUnit.SECONDS)
                } catch (e: ExecutionException) {
                    throw e.cause ?: e
                } catch (e: TimeoutException) {
                    abort()
                    throw FsException(FsError.IO, "Upload timed out. Check the server before retrying.", e)
                }
            }
        }
    }

    private fun checkMutation(response: Response, path: String) {
        val request = response.request
        val op = request.method
        val createOnly = op == "PUT" && request.header("If-None-Match") == "*"
        val exclusive = request.header("Overwrite") == "F"
        val target = request.header("Destination")?.let { request.url.resolve(it) } ?: request.url
        if (response.code == 412) {
            // A source validator can fail even when the destination is still free.
            val collision = createOnly || (exclusive &&
                (request.header("If-Match") == null || runCatching { stat(path) }.isSuccess))
            if (collision) throw FsException(FsError.EXISTS, "Already exists: $path", HttpStatus(412))
            throw statusError(412, path, op)
        }
        fun ambiguous(): Nothing {
            val names = if (exclusive) "${request.url} and $target" else "$target"
            throw FsException(FsError.IO, "Unconfirmed WebDAV $op (HTTP ${response.code}). Check $names")
        }
        val requiresCreation = createOnly || (op == "MOVE" && exclusive)
        if (requiresCreation && (response.code == 200 || response.code == 204)) ambiguous()
        fun success(code: Int) = when (op) {
            "MKCOL" -> code == 201
            "PUT" -> code == 200 || code == 201 || code == 204
            "MOVE" -> code == 201 || code == 204
            "COPY" -> code == 201
            "DELETE" -> code == 200 || code == 204
            else -> false
        }
        if (response.code == 207) {
            val results = try {
                WebDavXml.parseMutationStatus(response.body.byteStream(), response.request.url.toString())
            } catch (e: Exception) {
                throw FsException(FsError.IO, "Unreadable WebDAV mutation results", e)
            }
            val failure = results.firstOrNull { !success(it.code) }
            if (failure != null) {
                // A missing member is not evidence that the requested root is gone.
                val member = request.url.newBuilder().encodedPath(failure.encodedPath).build()
                throw FsException(FsError.IO, "Partial WebDAV $op at $member (HTTP ${failure.code})", HttpStatus(failure.code))
            }
            if (requiresCreation) ambiguous()
            if (results.none { WebDavXml.samePath(it.encodedPath, target.encodedPath, target.encodedPath.endsWith('/')) }) {
                throw FsException(FsError.IO, "WebDAV did not confirm $op for $path")
            }
        } else if (!success(response.code)) throw statusError(response.code, path, op)
    }

    override fun mkdir(path: String) {
        val req = Request.Builder().url(url(path, collection = true)).method("MKCOL", null).build()
        call(req, path) { checkMutation(it, path) }
    }

    override fun createFile(path: String) {
        val req = Request.Builder().url(url(path)).header("If-None-Match", "*").put(ByteArray(0).toRequestBody(OCTETS)).build()
        call(req, path) { checkMutation(it, path) }
    }

    // Tag the source explicitly. An untagged DAV If list can also be evaluated
    // against the parent collection, whose ETag is necessarily different.
    private fun Request.Builder.condition(source: HttpUrl, etag: String) =
        header("If-Match", etag).header("If", "<$source> ([$etag])")

    override fun delete(path: String) = delete(path, null)

    override fun delete(path: String, isolationName: String?) {
        if (RemotePaths.normalize(path) == "/") throw FsException(FsError.INVALID, "The server folder itself cannot be deleted")
        val first = observe(path)
        val st = first.stat
        if (st.type == EntryType.DIRECTORY) deleteCollection(st, isolationName ?: webDavIsolationName(st.name))
        else deleteFile(first) { it === st }
    }

    internal fun deleteObserved(path: String, expected: Entry, isolationName: String? = null) {
        val type = expected.type
        if (type == EntryType.FILE) {
            // deleteBackup verifies the recorded observation and binds it to DELETE with If-Match.
            deleteBackup(path, expected)
            return
        }
        if (type != EntryType.DIRECTORY) throw FsException(FsError.UNSUPPORTED, "Expected a collection")
        // Explicit folder deletion relies on the two complete listings and exclusive MOVE.
        // Send the verified validator as an additional condition when it is strong.
        if (isolationName == null) throw FsException(FsError.INVALID, "Missing journalled isolation name")
        deleteCollection(RemoteStat(path, RemotePaths.name(path), type, etag = expected.etag, modified = expected.modified),
            isolationName)
    }

    /** An observation recorded as separate fields. */
    internal fun deleteObserved(
        path: String, type: EntryType, etag: String?, isolationName: String? = null, modified: Long? = null,
    ) = deleteObserved(path, Entry(Location.Remote(conn.id, path), RemotePaths.name(path), type,
        modified = modified, etag = etag), isolationName)

    override fun deleteBackup(path: String, etag: String?) {
        if (RemotePaths.normalize(path) == "/") throw FsException(FsError.INVALID, "The server folder itself cannot be deleted")
        deleteFile(observe(path)) { it.etag == etag }
    }

    override fun deleteBackup(path: String, expected: Entry) {
        if (RemotePaths.normalize(path) == "/") throw FsException(FsError.INVALID, "The server folder itself cannot be deleted")
        deleteFile(observe(path)) { matches(expected, it) }
    }

    private fun deleteFile(first: Observation, expected: (RemoteStat) -> Boolean) {
        val path = first.stat.path
        if (first.stat.type != EntryType.FILE) throw FsException(FsError.IO, "WebDAV file changed type")
        val st = bindStrong(path, first, expected, "WebDAV deletion requires a strong ETag", "File changed before deletion")
        val tag = strongEtag(st.etag)!!
        val req = Request.Builder().url(url(path)).header("Depth", "0").condition(url(path), tag).delete().build()
        call(req, path) { checkMutation(it, path) }
    }

    /** Preserve recovery instructions even when the caller has cancelled its job. */
    internal class RecoveryRequired(cause: Throwable) : IOException(cause)

    private fun restoreCollection(hidden: String, path: String) {
        // The original session may be aborting. Reuse only its fixed origin, TLS
        // policy and accepted authentication, never its calls or connection pool.
        val fresh = client.newBuilder().connectionPool(ConnectionPool()).dispatcher(Dispatcher())
            .callTimeout(20, TimeUnit.SECONDS).build()
        WebDavSession(conn, fresh, base, auth).use {
            it.restoreBackup(hidden, path, EntryType.DIRECTORY)
        }
    }

    private fun requireEmptyCollection(path: String, original: String): Observation {
        val props = propfind(path, 1)
        val contents = props.items
        val self = contents.singleOrNull { it.first == path }?.second
        if (self?.collection != true) throw FsException(FsError.IO, "Could not verify folder: $path")
        if (contents.size != 1) throw FsException(FsError.NOT_EMPTY, "Folder is not empty: $original")
        return Observation(toStat(path, self), props.date)
    }

    /**
     * Collection DELETE is recursive. Require complete server listings before and
     * after isolating the empty folder. Isolation ensures later arrivals at
     * its public path are never included. A writer already using the private name can
     * still race the final check if the server has no membership-sensitive ETag.
     * WebDAV offers no non-recursive collection DELETE, and a private name is not
     * an access control mechanism.
     */
    private fun deleteCollection(original: RemoteStat, isolationName: String) {
        val path = original.path
        val parent = RemotePaths.parent(path) ?: throw FsException(FsError.INVALID, "Cannot delete the server root")
        validateName(isolationName)
        val prefix = webDavDeletePrefix(original.name)
        val suffix = isolationName.removePrefix(prefix)
        if (!isolationName.startsWith(prefix) || runCatching { UUID.fromString(suffix).toString() }.getOrNull() != suffix) {
            throw FsException(FsError.INVALID, "Invalid isolation name for $path")
        }
        val current = requireEmptyCollection(path, path)
        // Apache's tag for a folder is weak for a second after its last child is deleted. Folders have no
        // size, so sameValidator would take the strong form after that for a change. The tag only confirms
        // the folder seen before. The listings before and after the MOVE decide whether it is empty.
        val sameTag = original.etag == current.stat.etag ||
            (original.modified != null && sameVersion(original, current.stat))
        if (original.modified != current.stat.modified || !sameTag)
            throw FsException(FsError.INVALID, "Folder changed before deletion: $path")
        val hidden = RemotePaths.join(parent, isolationName)
        try {
            transfer("MOVE", original, hidden)
        } catch (failure: FsException) {
            // Never claim a colliding destination or blindly undo an unconfirmed MOVE.
            val error = if (failure.error == FsError.NOT_FOUND) FsError.IO else failure.error
            throw FsException(error, "Folder move not confirmed. Check $path and $hidden", RecoveryRequired(failure))
        }
        try {
            val self = requireEmptyCollection(hidden, path)
            val req = Request.Builder().url(url(hidden, collection = true)).header("Depth", "infinity")
            // A weak validator cannot condition the recursive DELETE. After settling a fresh
            // one, refuse and restore rather than deleting unconditionally. A server with no
            // ETag takes the documented explicit path after both listings and the exclusive MOVE.
            if (self.stat.etag != null) {
                // Removing the last member just before can leave Apache's folder validator weak.
                val settled = bindStrong(hidden, self, { true }, "Can't confirm the folder. Try again.",
                    "Folder changed before deletion: $path") { requireEmptyCollection(hidden, path) }
                req.condition(url(hidden, collection = true), strongEtag(settled.etag)!!)
            }
            call(req.delete().build(), hidden) { checkMutation(it, hidden) }
        } catch (failure: Throwable) {
            try {
                restoreCollection(hidden, path)
            } catch (restore: Throwable) {
                failure.addSuppressed(restore)
                throw FsException(FsError.IO, "Could not restore $path. Check $hidden", RecoveryRequired(failure))
            }
            if (failure is FsException && failure.error == FsError.NOT_FOUND) {
                throw FsException(FsError.IO, "Could not verify the moved folder. Restored $path", failure)
            }
            throw failure
        }
    }

    override fun restoreBackup(from: String, to: String, type: EntryType) {
        // The preceding MOVE confirmed ownership. PROPFIND may be the operation that failed.
        transfer("MOVE", RemoteStat(from, RemotePaths.name(from), type), to)
    }

    private fun transfer(method: String, st: RemoteStat, to: String) {
        val dir = st.type == EntryType.DIRECTORY
        val req = Request.Builder().url(url(st.path, dir)).method(method, null)
            .header("Destination", url(to, dir).toString()).header("Overwrite", "F")
            .header("Depth", if (method == "COPY" && !dir) "0" else "infinity")
        strongEtag(st.etag)?.let { req.condition(url(st.path, dir), it) }
        call(req.build(), to) { checkMutation(it, to) }
    }

    override fun checkPublish(type: EntryType, etag: String?) {
        if (type != EntryType.FILE || strongEtag(etag) == null) throw FsException(FsError.UNSUPPORTED, PUBLISH_UNSUPPORTED)
    }

    override fun checkPublish(path: String, expected: Entry) {
        if (strongEtag(expected.etag) != null || expected.type != EntryType.FILE || weakEtag(expected.etag) == null) {
            return checkPublish(expected.type, expected.etag)
        }
        bindPublication(path) { matches(expected, it) }
    }

    override fun publishNoReplace(from: String, to: String, etag: String?) {
        transfer("MOVE", bindPublication(from) { it.etag == etag }, to)
    }

    override fun publishNoReplace(from: String, to: String, expected: Entry) {
        transfer("MOVE", bindPublication(from) { matches(expected, it) }, to)
    }

    private fun bindPublication(path: String, expected: (RemoteStat) -> Boolean): RemoteStat {
        val first = observe(path)
        if (first.stat.type != EntryType.FILE || opaque(first.stat.etag) == null) throw FsException(FsError.UNSUPPORTED, PUBLISH_UNSUPPORTED)
        return bindStrong(path, first, expected, PUBLISH_UNSUPPORTED, "File changed before publication")
    }

    override fun rename(from: String, to: String) {
        if (RemotePaths.normalize(from) == "/") throw FsException(FsError.INVALID, "The server folder itself cannot be renamed")
        transfer("MOVE", stat(from), to)
    }

    /** Server-side copy of a single file (never a folder tree). */
    override fun copy(from: String, to: String): Boolean {
        val source = stat(from)
        if (source.type == EntryType.DIRECTORY) return false
        transfer("COPY", source, to)
        return true
    }

    override fun capabilities() = webDavCapabilities()

    override fun abort() {
        closed = true
        waits.forEach { it.countDown() }
        pipes.forEach { it.cancel() }
        calls.forEach { it.cancel() }
    }

    override fun close() {
        abort()
        runCatching { http.connectionPool.evictAll() }
    }

    /** For tests: hrefs resolve against this. */
    internal fun baseUri(): URI = base.toUri()
}

private const val PUBLISH_UNSUPPORTED = "WebDAV publication requires an unchanged file with a strong ETag"

private fun String.isMutation() = this != "GET" && this != "PROPFIND" && this != "HEAD" && this != "OPTIONS"

/** Deterministic recovery prefix. Leave space for the UUID within 255 encoded ASCII bytes. */
internal fun webDavDeletePrefix(original: String): String {
    validateName(original)
    val hash = MessageDigest.getInstance("SHA-256").digest(original.toByteArray())
        .take(6).joinToString("") { "%02x".format(it) }
    val suffix = ".$hash.filexplorer-delete-"
    val prefix = StringBuilder(".")
    var remaining = 255 - 36 - suffix.length - 1
    var i = 0
    while (i < original.length) {
        val cp = original.codePointAt(i)
        val width = when {
            cp < 128 && (cp.toChar().isLetterOrDigit() || cp.toChar() in "-._~") -> 1
            cp < 128 -> 3
            cp < 2048 -> 6
            cp < 65536 -> 9
            else -> 12
        }
        if (width > remaining) break
        remaining -= width
        prefix.appendCodePoint(cp)
        i += Character.charCount(cp)
    }
    return prefix.toString() + suffix
}

internal fun webDavIsolationName(original: String) = webDavDeletePrefix(original) + UUID.randomUUID()

internal fun webDavCapabilities() = Capabilities(
    write = true, rename = true, chmod = false, chown = false, symlink = false, hardlink = false,
    setModified = false, atomicReplace = false, nativeMove = true, localShell = false,
    publishNoReplace = true, recoverableReplace = true, unflushedWrites = true,
    note = "WebDAV needs strong ETags for safe file publication and deletion. Empty folders are moved before deletion.",
)

/** Check chunked responses against Content-Range or the known size after skipping a prefix. */
private class ExactRange(
    private val response: Response,
    private val source: InputStream,
    private var remaining: Long,
) : InputStream() {
    private val one = ByteArray(1)
    override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        try {
            if (remaining == 0L) {
                if (source.read() != -1) throw FsException(FsError.IO, "Long WebDAV range response")
                return -1
            }
            val n = source.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n < 0) throw FsException(FsError.IO, "Short WebDAV range response")
            remaining -= n
            if (remaining == 0L && source.read() != -1) throw FsException(FsError.IO, "Long WebDAV range response")
            return n
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    override fun close() = response.close()
}
