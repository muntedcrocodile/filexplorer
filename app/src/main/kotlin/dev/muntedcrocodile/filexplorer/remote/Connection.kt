// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64

enum class Protocol(val title: String, val defaultPort: Int, val scheme: String) {
    SFTP("SFTP (SSH)", 22, "sftp"),
    SMB("SMB (Windows file share)", 445, "smb"),
    WEBDAV("WebDAV (HTTPS)", 443, "https"),
}

enum class SftpAuth { PASSWORD, KEY }

/** A server host key the user has chosen to trust. [fingerprint] is "SHA256:<base64 without padding>". */
data class TrustedHostKey(val algorithm: String, val fingerprint: String)

/**
 * A saved remote connection. Holds no secrets: passwords, private keys and passphrases live in
 * [ConnectionStore] (in memory, or encrypted on the device when [saveSecrets] is on).
 */
data class Connection(
    val id: String,
    val protocol: Protocol,
    val label: String,
    val host: String,
    val port: Int = protocol.defaultPort,
    val username: String = "",
    /** SFTP: password or private key. */
    val sftpAuth: SftpAuth = SftpAuth.PASSWORD,
    val hostKey: TrustedHostKey? = null,
    /** SSH terminal: attach to (or create) this tmux session. Blank = plain login shell. */
    val tmuxSession: String = "",
    /** Folder to open first; blank = server default (SFTP home) or the root. */
    val startPath: String = "",
    /** SMB share name. */
    val share: String = "",
    /** SMB domain or workgroup (may be blank). */
    val domain: String = "",
    val smbRequireSigning: Boolean = true,
    val smbRequireEncryption: Boolean = false,
    /** WebDAV collection path on the server, e.g. "/remote.php/dav/files/me". */
    val basePath: String = "/",
    /** WebDAV: PEM certificate of a private certificate authority trusted for this connection only. */
    val caCertificatePem: String = "",
    /** Save passwords/keys encrypted on this device instead of asking once per app session. */
    val saveSecrets: Boolean = false,
) {
    /** Process-local identity of sessions admitted by this profile. Excluded from JSON and equality. */
    internal var sessionGeneration: Any = Any()
        private set

    internal fun inheritSessions(from: Connection) = apply { sessionGeneration = from.sessionGeneration }

    /** Length-prefixed fields keep boundaries unambiguous, including for IPv6 and SMB accounts. */
    val fingerprint: String by lazy {
        val fields = buildList {
            add("remote-v1")
            add(protocol.name)
            add(host)
            add(port.toString())
            add(username)
            when (protocol) {
                Protocol.SMB -> { add(domain); add(share) }
                Protocol.WEBDAV -> add(RemotePaths.normalize(basePath))
                Protocol.SFTP -> Unit
            }
        }
        val bytes = fields.joinToString("") { "${it.length}:$it" }.toByteArray()
        Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))
    }

    internal val normalizedCa by lazy { if (caCertificatePem.isEmpty()) "" else normalizeCa(caCertificatePem) }

    /** An unreadable CA matches only itself, so replacing it is a trust change and not an error. */
    private val trustRoots by lazy { runCatching { normalizedCa }.getOrDefault(caCertificatePem) }

    /** Locations identify a remote path. Password reuse also requires the same TLS trust roots. */
    internal fun sharesCredentialsWith(other: Connection): Boolean =
        id == other.id && fingerprint == other.fingerprint &&
            (protocol != Protocol.WEBDAV || trustRoots == other.trustRoots)

    /** Exact, secret-free address, e.g. "sftp://me@host:2222", "smb://host/share", "https://host/dav". */
    val address: String get() {
        val user = if (username.isNotBlank() && protocol != Protocol.WEBDAV) "${username}@" else ""
        val hostPart = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        val portPart = if (port != protocol.defaultPort) ":$port" else ""
        return when (protocol) {
            Protocol.SFTP -> "sftp://$user$hostPart$portPart"
            Protocol.SMB -> "smb://$user$hostPart$portPart/$share"
            Protocol.WEBDAV -> "https://$hostPart$portPart" + RemotePaths.normalize(basePath).trimEnd('/')
        }
    }

    val terminalCapable: Boolean get() = protocol == Protocol.SFTP

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("protocol", protocol.name).put("label", label)
        .put("host", host).put("port", port).put("username", username)
        .put("sftpAuth", sftpAuth.name)
        .apply { hostKey?.let { put("hostKeyAlgorithm", it.algorithm).put("hostKeyFingerprint", it.fingerprint) } }
        .put("tmuxSession", tmuxSession).put("startPath", startPath)
        .put("share", share).put("domain", domain)
        .put("smbRequireSigning", smbRequireSigning).put("smbRequireEncryption", smbRequireEncryption)
        .put("basePath", basePath).put("caCertificatePem", caCertificatePem)
        .put("saveSecrets", saveSecrets)

    /** Problems that prevent saving, in plain language; empty when valid. */
    fun validate(): List<String> = buildList {
        if (label.isBlank()) add("Enter a name")
        if (host.isBlank()) add("Enter the server address")
        if (host.any { it.isWhitespace() || it == '/' || it == '@' }) add("The server address should be just a host name or IP address")
        if (port !in 1..65535) add("Port must be between 1 and 65535")
        if (protocol != Protocol.WEBDAV && username.isBlank()) add("Enter a user name")
        if (protocol == Protocol.SMB && share.isBlank()) add("Enter the share name")
        if (protocol == Protocol.SMB && share.any { it == '/' || it == '\\' }) add("The share name cannot contain slashes")
        if (protocol == Protocol.SMB && runCatching { validateSmbName(share); SmbSession.smbPath(startPath) }.isFailure) {
            add("Invalid Windows share or start folder")
        }
        if (tmuxSession.isNotEmpty() && !tmuxSession.all { it.isLetterOrDigit() || it in "-_." }) add("The tmux session name may only use letters, digits, '-', '_' and '.'")
        if (startPath.isNotBlank() && !startPath.startsWith("/")) add("The start folder must begin with /")
        if (caCertificatePem.isNotEmpty() && runCatching { normalizedCa }.isFailure) {
            add("Use only PEM certificates up to 256 KiB. Do not include private keys.")
        }
        if (protocol == Protocol.WEBDAV && !basePath.startsWith("/")) add("The server folder must begin with /")
    }

    companion object {
        fun fromJson(o: JSONObject): Connection {
            val protocol = Protocol.valueOf(o.getString("protocol"))
            val alg = o.optString("hostKeyAlgorithm", "")
            val fp = o.optString("hostKeyFingerprint", "")
            return Connection(
                id = o.getString("id"), protocol = protocol, label = o.optString("label", ""),
                host = o.optString("host", ""), port = o.optInt("port", protocol.defaultPort),
                username = o.optString("username", ""),
                sftpAuth = runCatching { SftpAuth.valueOf(o.optString("sftpAuth", "PASSWORD")) }.getOrDefault(SftpAuth.PASSWORD),
                hostKey = if (alg.isNotEmpty() && fp.isNotEmpty()) TrustedHostKey(alg, fp) else null,
                tmuxSession = o.optString("tmuxSession", ""), startPath = o.optString("startPath", ""),
                share = o.optString("share", ""), domain = o.optString("domain", ""),
                smbRequireSigning = o.optBoolean("smbRequireSigning", true),
                smbRequireEncryption = o.optBoolean("smbRequireEncryption", false),
                basePath = o.optString("basePath", "/"), caCertificatePem = o.optString("caCertificatePem", ""),
                saveSecrets = o.optBoolean("saveSecrets", false),
            )
        }
    }
}

/** Credentials for one connection. Never logged, never part of a Location or job record. */
data class Secrets(
    val password: String? = null,
    val privateKey: String? = null,
    val passphrase: String? = null,
) {
    val isEmpty get() = password == null && privateKey == null && passphrase == null

    internal fun without(mask: Secrets) = Secrets(
        password.takeIf { mask.password == null },
        privateKey.takeIf { mask.privateKey == null },
        passphrase.takeIf { mask.passphrase == null },
    )

    fun merge(other: Secrets) = Secrets(
        password = other.password ?: password,
        privateKey = other.privateKey ?: privateKey,
        passphrase = other.passphrase ?: passphrase,
    )

    fun toJson(): JSONObject = JSONObject().apply {
        password?.let { put("password", it) }
        privateKey?.let { put("privateKey", it) }
        passphrase?.let { put("passphrase", it) }
    }

    override fun toString() = "Secrets(redacted)"

    companion object {
        fun fromJson(o: JSONObject) = Secrets(
            password = o.optString("password").takeIf { o.has("password") },
            privateKey = o.optString("privateKey").takeIf { o.has("privateKey") },
            passphrase = o.optString("passphrase").takeIf { o.has("passphrase") },
        )
    }
}

/** Remote path helpers. Paths are absolute, "/"-separated, without a trailing slash except "/". */
object RemotePaths {
    fun normalize(path: String): String {
        val parts = ArrayList<String>()
        for (p in path.split('/')) {
            when (p) {
                "", "." -> {}
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                else -> parts.add(p)
            }
        }
        return "/" + parts.joinToString("/")
    }

    fun join(parent: String, name: String): String = if (parent == "/") "/$name" else "$parent/$name"

    fun parent(path: String): String? {
        if (path == "/") return null
        val i = path.trimEnd('/').lastIndexOf('/')
        return if (i <= 0) "/" else path.substring(0, i)
    }

    fun name(path: String): String = path.trimEnd('/').substringAfterLast('/')

    /** Single-quotes [s] for a POSIX shell. */
    fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}
