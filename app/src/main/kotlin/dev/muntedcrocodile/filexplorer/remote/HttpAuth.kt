// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import okhttp3.Authenticator
import okhttp3.Challenge
import okhttp3.Credentials
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * HTTP Basic and Digest (RFC 7616, qop=auth) for one WebDAV session. The scheme is learned from the
 * server's first 401 challenge; afterwards every request is authorized up front, so streamed uploads
 * (which cannot be resent) are not rejected for lack of credentials.
 */
class HttpAuth(
    private val username: String,
    private val password: String,
    /** Credentials are only ever sent to this HTTPS origin (never to a redirect target elsewhere). */
    private val host: String,
    private val port: Int,
    onAuthenticated: (() -> Unit)? = null,
    /** Called just before the password goes out, for as long as no request that carried it has succeeded. */
    private val onSending: (() -> Unit)? = null,
) : Authenticator, Interceptor {
    private class DigestState(val realm: String, val nonce: String, val opaque: String?, val algorithm: String, val qop: String?, val userhash: Boolean) {
        val nc = AtomicInteger()
    }

    @Volatile private var basic = false
    @Volatile private var digest: DigestState? = null
    private val random = SecureRandom()
    @Volatile internal var rejectedPassword = false
        private set
    // The root may be anonymous. A later authenticated request can be the first success.
    private val firstSuccess = AtomicReference(onAuthenticated)

    val scheme: String? get() = when { digest != null -> "Digest"; basic -> "Basic"; else -> null }

    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        if (req.header("Authorization") != null || !sameOrigin(req)) return chain.proceed(req)
        val header = authorization(req) ?: return chain.proceed(req)
        val sent = req.newBuilder().header("Authorization", header).build()
        if (firstSuccess.get() != null) onSending?.invoke()
        return chain.proceed(sent).also { response ->
            rejectedPassword = passwordRejected(sent, response)
            if (response.isSuccessful) {
                try {
                    firstSuccess.getAndSet(null)?.invoke()
                } catch (failure: Throwable) {
                    response.close()
                    throw failure
                }
            }
        }
    }

    // Inspect the actual network request. OkHttp's application-level response may
    // carry the pre-interceptor request, which does not include Authorization.
    internal fun passwordRejected(sent: Request, response: Response): Boolean {
        if (!sameOrigin(sent) || response.code != 401) return false
        val used = sent.header("Authorization")?.substringBefore(' ') ?: return false
        return response.challenges().any { challenge ->
            val params = challenge.authParams
            challenge.scheme.equals(used, true) && (used.equals("Basic", true) ||
                (used.equals("Digest", true) && !params["nonce"].isNullOrBlank() &&
                    supportedAlgorithm(params["algorithm"]) && !params["stale"].equals("true", true) &&
                    params["qop"]?.split(',')?.any { it.trim().equals("auth", true) } != false))
        }
    }

    private fun sameOrigin(req: Request) = req.url.isHttps && req.url.host.equals(host, ignoreCase = true) && req.url.port == port

    private fun authorization(req: Request): String? {
        digest?.let { return digestHeader(it, req.method, uriOf(req)) }
        if (basic) return Credentials.basic(username, password, Charsets.UTF_8)
        return null
    }

    private fun uriOf(req: Request): String {
        val u = req.url
        return u.encodedPath + (u.encodedQuery?.let { "?$it" } ?: "")
    }

    override fun authenticate(route: Route?, response: Response): Request? {
        if (response.code != 401 || !sameOrigin(response.request)) return null
        val challenges = response.challenges()
        val stale = challenges.any { it.scheme.equals("Digest", true) && it.authParams["stale"].equals("true", true) }
        // Give up after one retry unless the server only said the nonce went stale.
        var prior = response.priorResponse
        var attempts = 1
        while (prior != null) { if (prior.code == 401) attempts++; prior = prior.priorResponse }
        if (attempts > (if (stale) 2 else 1)) return null
        if (!learn(challenges)) return null
        return response.request.newBuilder().removeHeader("Authorization").build()
    }

    /** Updates the scheme from a 401 challenge list. False when no supported scheme was offered. */
    fun learn(challenges: List<Challenge>): Boolean {
        val d = challenges.firstOrNull { it.scheme.equals("Digest", true) && supportedAlgorithm(it.authParams["algorithm"]) }
        if (d != null) {
            val p = d.authParams
            val qops = p["qop"]?.split(',')?.map { it.trim().lowercase() }
            digest = DigestState(
                realm = p["realm"] ?: "", nonce = p["nonce"] ?: return false, opaque = p["opaque"],
                algorithm = p["algorithm"] ?: "MD5",
                qop = if (qops == null) null else if ("auth" in qops) "auth" else return false,
                userhash = p["userhash"].equals("true", true),
            )
            return true
        }
        if (challenges.any { it.scheme.equals("Basic", true) }) { basic = true; digest = null; return true }
        return false
    }

    private fun supportedAlgorithm(a: String?) = a == null || a.uppercase() in setOf("MD5", "MD5-SESS", "SHA-256", "SHA-256-SESS")

    private fun digestHeader(d: DigestState, method: String, uri: String): String {
        val cnonce = ByteArray(12).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val nc = "%08x".format(d.nc.incrementAndGet())
        val response = digestResponse(username, password, d.realm, d.nonce, method, uri, d.algorithm, d.qop, nc, cnonce)
        val user = if (d.userhash) hash(d.algorithm, "$username:${d.realm}") else username
        return buildString {
            append("Digest username=\"").append(quote(user)).append("\", realm=\"").append(quote(d.realm))
            append("\", nonce=\"").append(quote(d.nonce)).append("\", uri=\"").append(quote(uri))
            append("\", algorithm=").append(d.algorithm)
            append(", response=\"").append(response).append('"')
            if (d.opaque != null) append(", opaque=\"").append(quote(d.opaque)).append('"')
            if (d.qop != null) append(", qop=").append(d.qop).append(", nc=").append(nc).append(", cnonce=\"").append(cnonce).append('"')
            if (d.userhash) append(", userhash=true")
        }
    }

    private fun quote(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")

    companion object {
        fun hash(algorithm: String, s: String): String {
            val md = MessageDigest.getInstance(if (algorithm.uppercase().startsWith("SHA-256")) "SHA-256" else "MD5")
            return md.digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        }

        fun digestResponse(
            user: String, password: String, realm: String, nonce: String, method: String, uri: String,
            algorithm: String, qop: String?, nc: String, cnonce: String,
        ): String {
            var ha1 = hash(algorithm, "$user:$realm:$password")
            if (algorithm.uppercase().endsWith("-SESS")) ha1 = hash(algorithm, "$ha1:$nonce:$cnonce")
            val ha2 = hash(algorithm, "$method:$uri")
            return if (qop == null) hash(algorithm, "$ha1:$nonce:$ha2") else hash(algorithm, "$ha1:$nonce:$nc:$cnonce:$qop:$ha2")
        }
    }
}
