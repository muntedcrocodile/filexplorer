package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import okhttp3.HttpUrl
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** Each profile uses normal platform trust OR only the explicitly supplied private CA set. */
sealed interface WebDavTrust {
    data object Platform : WebDavTrust
    class PrivateCa(pem: ByteArray) : WebDavTrust {
        internal val pem = pem.copyOf()
        override fun toString() = "PrivateCa(public certificate)"
    }
}
fun interface WebDavCredentials { fun acquire(): WebDavPassword }
class WebDavPassword(username: String, password: CharArray) : AutoCloseable {
    internal val username = username
    internal val password = password.copyOf()
    init { require(username.isNotEmpty() && username.none { it == ':' || it.isISOControl() }) { "Invalid DAV account" } }
    override fun close() { password.fill('\u0000') }
    override fun toString() = "WebDavPassword([redacted])"
}
class WebDavProfile(
    val endpoint: RemoteEndpoint,
    internal val credentials: WebDavCredentials,
    internal val trust: WebDavTrust = WebDavTrust.Platform,
    val rootPath: AbsolutePath = AbsolutePath("/"),
    val timeoutMillis: Int = 10000,
    val maxXmlBytes: Long = 16L * 1024 * 1024,
    val maxResponses: Int = 20000,
) {
    init {
        require(endpoint.protocol == RemoteProtocol.HTTPS_WEBDAV) { "HTTPS DAV endpoint required" }
        require(rootPath.value.endsWith('/')) { "DAV collection root must end with slash" }
        require(timeoutMillis in 100..60000 && maxXmlBytes in 1024..67108864 && maxResponses in 1..100000) { "DAV bounds required" }
        DavPaths.validatePath(rootPath.value)
    }
    override fun toString() = "WebDavProfile(endpointId=${endpoint.id.value})"
}
internal object DavPaths {
    // Compare raw names decoded ONCE, without form decoding ('+' remains '+') or Unicode
    // normalization. Retain both request and response operation spellings, never display text.
    fun components(path: String): List<String> = path.trimEnd('/').split('/').drop(1).map { decode(it) }
    fun samePath(a: String, b: String) = components(a) == components(b) && a.endsWith('/') == b.endsWith('/')
    fun decode(segment: String): String {
        val bytes = ByteArrayOutputStream()
        var i = 0
        while (i < segment.length) {
            val c = segment[i++]
            if (c == '%') {
                if (i + 1 >= segment.length) davReject(FailureCode.INVALID_INPUT, "Malformed DAV escape")
                val a = segment[i++].digitToIntOrNull(16); val b = segment[i++].digitToIntOrNull(16)
                if (a == null || b == null) davReject(FailureCode.INVALID_INPUT, "Malformed DAV escape")
                bytes.write(a * 16 + b)
            } else {
                if (c.code !in 33..126) davReject(FailureCode.INVALID_INPUT, "DAV paths must retain URI escaping")
                bytes.write(c.code)
            }
        }
        return try { Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString() }
        catch (_: Exception) { davReject(FailureCode.INVALID_INPUT, "DAV path is not reversible UTF-8") }
    }
    fun encode(name: String): String {
        if (name.isEmpty() || name in setOf(".", "..") || '/' in name || '\u0000' in name)
            davReject(FailureCode.INVALID_INPUT, "Raw DAV name must be one component")
        val encoded = try { Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(name)) }
        catch (_: Exception) { davReject(FailureCode.INVALID_INPUT, "Unencodable DAV name") }
        val result = StringBuilder()
        while (encoded.hasRemaining()) {
            val value = encoded.get().toInt() and 255
            if (value in 65..90 || value in 97..122 || value in 48..57 || value in setOf(45, 46, 95, 126)) result.append(value.toChar())
            else result.append('%').append("0123456789ABCDEF"[value / 16]).append("0123456789ABCDEF"[value % 16])
        }
        return result.toString()
    }
    fun validatePath(path: String) {
        if (path.length > 16384 || !path.startsWith('/') || "//" in path || path.any { it.code !in 33..126 || it in "?#\\" })
            davReject(FailureCode.INVALID_INPUT, "Invalid escaped DAV path")
        val uri = try { URI(path) } catch (_: Exception) { davReject(FailureCode.INVALID_INPUT, "Invalid escaped DAV path") }
        if (uri.rawPath != path) davReject(FailureCode.INVALID_INPUT, "DAV path must not contain URI authority or query")
        path.split('/').filter { it.isNotEmpty() }.forEach {
            val decoded = decode(it)
            if (decoded in setOf(".", "..") || '/' in decoded || '\u0000' in decoded || '\\' in decoded)
                davReject(FailureCode.INVALID_INPUT, "Ambiguous DAV path component")
        }
    }
    fun url(profile: WebDavProfile, raw: String): HttpUrl {
        validatePath(raw)
        val root = components(profile.rootPath.value)
        if (components(raw).take(root.size) != root || components(raw).size < root.size)
            davReject(FailureCode.DENIED, "DAV path outside profile root")
        val url = HttpUrl.Builder().scheme("https").host(profile.endpoint.host).port(profile.endpoint.port).encodedPath(raw).build()
        if (url.encodedPath != raw) davReject(FailureCode.INVALID_INPUT, "DAV URI would be normalized by transport")
        return url
    }
    fun href(profile: WebDavProfile, requested: Location.Remote, value: String): Location.Remote {
        if (value.isEmpty() || value.length > 32768) davReject(FailureCode.IO, "DAV omitted or oversized response href")
        val raw = try { URI(value) } catch (_: Exception) { davReject(FailureCode.IO, "DAV returned invalid href") }
        if (raw.rawUserInfo != null || raw.rawQuery != null || raw.rawFragment != null || raw.isOpaque)
            davReject(FailureCode.DENIED, "DAV href contains unapproved URI components")
        // Never allow URI.resolve to normalize dot segments before we have validated spelling.
        val path = raw.rawPath ?: davReject(FailureCode.IO, "DAV href omitted path")
        if ("//" in path) davReject(FailureCode.DENIED, "DAV href has ambiguous empty components")
        if (path.split('/').filter { it.isNotEmpty() }.any { decode(it) in setOf(".", "..") })
            davReject(FailureCode.DENIED, "DAV href has dot components")
        val base = URI(url(profile, requested.path.value).toString())
        val resolved = base.resolve(raw)
        if (resolved.scheme != "https" || resolved.host?.lowercase() != base.host.lowercase() ||
            (if (resolved.port == -1) 443 else resolved.port) != profile.endpoint.port)
            davReject(FailureCode.DENIED, "DAV href outside approved endpoint")
        url(profile, resolved.rawPath)
        return Location.Remote(profile.endpoint, AbsolutePath(resolved.rawPath))
    }
    fun rawName(path: String): String = path.trimEnd('/').substringAfterLast('/').let { if (it.isEmpty()) "/" else decode(it) }
}
