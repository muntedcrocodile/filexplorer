package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import net.schmizz.sshj.common.Buffer
import java.util.Base64

/** Explicitly approved SSH wire-format host key. Never populated from the network. */
class SftpHostKey private constructor(val algorithm: String, internal val wire: ByteArray) {
    companion object {
        fun fromOpenSshPublicKey(line: String): SftpHostKey {
            val fields = line.trim().split(Regex("\\s+"))
            require(fields.size >= 2) { "Host public key required" }
            val wire = try { Base64.getDecoder().decode(fields[1]) }
                catch (_: IllegalArgumentException) { throw IllegalArgumentException("Invalid host public key") }
            require(wire.size in 16..16384) { "Invalid host public key" }
            val algorithm = try { Buffer.PlainBuffer(wire).readString() }
                catch (_: Exception) { throw IllegalArgumentException("Invalid host public key") }
            require(algorithm == fields[0]) { "Host key algorithm mismatch" }
            require(algorithm in setOf("ssh-ed25519", "ecdsa-sha2-nistp256", "ecdsa-sha2-nistp384", "ecdsa-sha2-nistp521", "ssh-rsa")) {
                "Host key algorithm unsupported"
            }
            return SftpHostKey(algorithm, wire.copyOf())
        }
    }
}

/** Provider returns a fresh disposable credential per connection. No global agent/config. */
fun interface SftpCredentials { fun acquire(): SftpCredential }
sealed class SftpCredential : AutoCloseable {
    class Password(password: CharArray) : SftpCredential() {
        internal val chars = password.copyOf()
        override fun close() { chars.fill('\u0000') }
        override fun toString() = "Password([redacted])"
    }
    class PrivateKey(privateKeyPem: ByteArray, passphrase: CharArray? = null) : SftpCredential() {
        internal val pem = privateKeyPem.copyOf()
        internal val passphrase = passphrase?.copyOf()
        override fun close() { pem.fill(0); passphrase?.fill('\u0000') }
        override fun toString() = "PrivateKey([redacted])"
    }
}

class SftpProfile(
    val endpoint: RemoteEndpoint,
    internal val username: String,
    hostKeys: List<SftpHostKey>,
    internal val credentials: SftpCredentials,
    val timeoutMillis: Int = 10000,
) {
    internal val hostKeys = hostKeys.toList()
    init {
        require(endpoint.protocol == RemoteProtocol.SFTP) { "SFTP endpoint required" }
        require(username.isNotEmpty() && username.none { it.isISOControl() }) { "Invalid account name" }
        require(hostKeys.isNotEmpty()) { "Approved host keys required; implicit trust is forbidden" }
        require(timeoutMillis in 100..60000) { "Timeout must be bounded" }
    }
    override fun toString() = "SftpProfile(endpointId=${endpoint.id.value})"
}
