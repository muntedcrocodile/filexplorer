package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/** Fresh disposable account credentials; never part of an address or a diagnostic. */
fun interface SmbCredentials { fun acquire(): SmbPassword }
class SmbPassword(username: String, password: CharArray, domain: String = "") : AutoCloseable {
    internal val username = username
    internal val domain = domain
    internal val password = password.copyOf()
    init {
        require(username.isNotEmpty() && username.none { it.isISOControl() || it in "\\/@" }) { "Invalid SMB account" }
        require(domain.none { it.isISOControl() || it in "\\/@" }) { "Invalid SMB domain" }
    }
    override fun close() { password.fill('\u0000') }
    override fun toString() = "SmbPassword([redacted])"
}

/** This bounded adapter requires both authenticated integrity and SMB3 encryption.
 * NTLMv2 authenticates the account, not a TLS/SSH-style independently pinned server.
 * Only the explicitly approved host, TCP port and share can be contacted. */
class SmbProfile(val endpoint: RemoteEndpoint, internal val credentials: SmbCredentials,
    val timeoutMillis: Int = 10000) {
    init {
        require(endpoint.protocol == RemoteProtocol.SMB3) { "SMB3 endpoint required" }
        require(endpoint.host.none { it == '\\' || it.isISOControl() }) { "Invalid SMB host" }
        SmbNames.component(endpoint.share!!)
        require(timeoutMillis in 100..60000) { "Invalid SMB timeout" }
    }
    override fun toString() = "SmbProfile([approved endpoint])"
}

internal object SmbNames {
    fun component(name: String) {
        // Reject aliases/streams/wildcards instead of changing the operation identity. Literal
        // percent and plus are ordinary SMB characters and are never URI-decoded.
        if (name.isEmpty() || name in setOf(".", "..") || name.length > 255 ||
            name.last() in setOf(' ', '.') || name.any { it.isISOControl() || it in "/\\:*?\"<>|" } ||
            !runCatching { Charsets.UTF_16LE.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(name)) }.isSuccess)
            smbReject(FailureCode.INVALID_INPUT, "Unsupported or ambiguous SMB name component")
    }
    fun parts(location: Location.Remote): List<String> {
        val path = location.path.value
        if (path == "/") return emptyList()
        val parts = path.removePrefix("/").split('/')
        if (path.length > 16384 || parts.size > 128) smbReject(FailureCode.INVALID_INPUT, "SMB path exceeds bounded limits")
        parts.forEach(::component)
        return parts
    }
    fun child(parent: Location.Remote, name: String): Location.Remote {
        component(name)
        return parent.copy(path = AbsolutePath(if (parent.path.value == "/") "/$name" else "${parent.path.value}/$name"))
    }
}
