// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import net.schmizz.sshj.DefaultSecurityProviderConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.LoggerFactory
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import org.slf4j.helpers.NOPLogger
import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.PublicKey
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory

/** Exact existing SFTP security policy, independently scoped so SftpIo is unchanged.
 * No network in construction, global provider/config/agent/known_hosts registration. */
internal class SshPtySecurity(profile: SftpProfile, socket: Socket) {
    private val username=profile.username
    private var credentials: SftpCredentials?=profile.credentials
    val rejectedHost = AtomicBoolean()
    val client: SSHClient
    init {
        require(profile.hostKeys.size in 1..16 && profile.username.length in 1..1024)
        val config = DefaultSecurityProviderConfig()
        config.loggerFactory = object : LoggerFactory {
            override fun getLogger(name: String) = NOPLogger.NOP_LOGGER
            override fun getLogger(clazz: Class<*>) = NOPLogger.NOP_LOGGER
        }
        config.keyExchangeFactories = config.keyExchangeFactories.filter { it.name in KEX }
        config.cipherFactories = config.cipherFactories.filter { it.name in CIPHERS }
        config.macFactories = config.macFactories.filter { it.name in MACS }
        config.keyAlgorithms = config.keyAlgorithms.filter { it.name in KEYS }
        require(config.keyExchangeFactories.isNotEmpty() && config.cipherFactories.isNotEmpty() && config.macFactories.isNotEmpty() && config.keyAlgorithms.isNotEmpty())
        config.compressionFactories=config.compressionFactories.filter{it.name=="none"}
        require(config.compressionFactories.isNotEmpty()) // no compressed-input expansion in this bounded port
        config.timeoutMs=profile.timeoutMillis // request/KEX/auth deadlines, independently of idle TCP reads
        config.maxCircularBufferSize = 256 * 1024
        config.channelReadTimeoutMs = 0
        config.channelErrorReadTimeoutMs = 0 // idle is not death; owner controls resource lifetime
        val endpoint=profile.endpoint;val pins=profile.hostKeys
        client = SSHClient(config).also { ssh ->
            ssh.connectTimeout = profile.timeoutMillis; ssh.timeout = 0 // SocketClient maps this to SO_TIMEOUT: idle must stay live
            ssh.connection.windowSize = 128 * 1024L; ssh.connection.maxPacketSize = 16384
            ssh.socketFactory = object : SocketFactory() {
                override fun createSocket() = socket
                override fun createSocket(host: String, port: Int): Socket = throw UnsupportedOperationException()
                override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = throw UnsupportedOperationException()
                override fun createSocket(host: InetAddress, port: Int): Socket = throw UnsupportedOperationException()
                override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = throw UnsupportedOperationException()
            }
            ssh.addHostKeyVerifier(object : HostKeyVerifier {
                override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
                    val wire = Buffer.PlainBuffer().putPublicKey(key).compactData
                    val valid = hostname == endpoint.host && port == endpoint.port && pins.any { MessageDigest.isEqual(it.wire, wire) }
                    if (!valid) rejectedHost.set(true)
                    return valid
                }
                override fun findExistingAlgorithms(hostname: String, port: Int) = pins.map { it.algorithm }
            })
        }
    }
    fun authenticate() {
        val provider=credentials ?: error("Credential acquisition already retired")
        credentials=null
        provider.acquire().use { credential ->
            when (credential) {
            is SftpCredential.Password -> {
                require(credential.chars.size <= 16384)
                client.auth(username, net.schmizz.sshj.userauth.method.AuthPassword(object : net.schmizz.sshj.userauth.password.PasswordFinder {
                    override fun reqPassword(resource: net.schmizz.sshj.userauth.password.Resource<*>?) = credential.chars.copyOf()
                    override fun shouldRetry(resource: net.schmizz.sshj.userauth.password.Resource<*>?) = false
                }))
            }
            is SftpCredential.PrivateKey -> {
                require(credential.pem.size in 1..1048576 && (credential.passphrase?.size ?: 0) <= 16384)
                val pass = credential.passphrase
                val finder = if (pass == null) null else object : net.schmizz.sshj.userauth.password.PasswordFinder {
                    override fun reqPassword(resource: net.schmizz.sshj.userauth.password.Resource<*>?) = pass.copyOf()
                    override fun shouldRetry(resource: net.schmizz.sshj.userauth.password.Resource<*>?) = false
                }
                client.authPublickey(username, client.loadKeys(credential.pem.toString(Charsets.UTF_8), null, finder))
            }
            }
        }
    }
    fun forgetPendingCredentials() {credentials=null}
    companion object {
        val KEX = setOf("curve25519-sha256", "ecdh-sha2-nistp256", "kex-strict-c-v00@openssh.com", "ext-info-c")
        val CIPHERS = setOf("aes128-ctr", "aes256-ctr", "aes128-gcm@openssh.com", "aes256-gcm@openssh.com")
        val MACS = setOf("hmac-sha2-256-etm@openssh.com", "hmac-sha2-512-etm@openssh.com", "hmac-sha2-256", "hmac-sha2-512")
        val KEYS = setOf("ssh-ed25519", "ecdsa-sha2-nistp256", "ecdsa-sha2-nistp384", "ecdsa-sha2-nistp521", "rsa-sha2-256", "rsa-sha2-512")
    }
}
