// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import net.schmizz.keepalive.KeepAliveProvider
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.KeyType
import net.schmizz.sshj.common.Message
import net.schmizz.sshj.common.SSHPacket
import net.schmizz.sshj.common.SecurityUtils
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.UserAuthException
import net.schmizz.sshj.userauth.method.AuthKeyboardInteractive
import net.schmizz.sshj.userauth.method.AuthPassword
import net.schmizz.sshj.userauth.method.PasswordResponseProvider
import net.schmizz.sshj.userauth.password.PasswordFinder
import net.schmizz.sshj.userauth.password.Resource
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Security
import java.util.Base64
import javax.net.SocketFactory

/** SSH connection set-up shared by the SFTP backend and the SSH terminal. */
object Ssh {
    @Volatile private var cryptoReady = false

    /**
     * Android ships a stripped-down provider registered as "BC" that lacks algorithms sshj needs
     * (X25519, Ed25519, ...). Replace it with the full BouncyCastle provider and point sshj at it.
     */
    @Synchronized
    fun ensureCrypto() {
        if (cryptoReady) return
        val existing = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME)
        if (existing == null || existing.javaClass != BouncyCastleProvider::class.java) {
            Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
            Security.addProvider(BouncyCastleProvider())
        }
        SecurityUtils.setRegisterBouncyCastle(false)
        SecurityUtils.setSecurityProvider(BouncyCastleProvider.PROVIDER_NAME)
        cryptoReady = true
    }

    /** "SHA256:<base64 without padding>", identical to `ssh-keygen -l`. */
    fun fingerprint(key: PublicKey): String {
        val blob = Buffer.PlainBuffer().putPublicKey(key).compactData
        val digest = MessageDigest.getInstance("SHA-256").digest(blob)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    fun algorithm(key: PublicKey): String = KeyType.fromKey(key).toString()

    private class Verifier(val conn: Connection, val creds: RemoteCredentials) : HostKeyVerifier {
        var changed: TrustedHostKey? = null
        var declined = false

        override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
            val seen = TrustedHostKey(algorithm(key), fingerprint(key))
            val trusted = conn.hostKey
            if (trusted != null) {
                if (trusted == seen) return true
                changed = seen
                return false
            }
            if (creds.trustNewHostKey(conn, seen)) return true
            declined = true
            return false
        }

        override fun findExistingAlgorithms(hostname: String, port: Int): List<String> =
            conn.hostKey?.let { listOf(it.algorithm) } ?: emptyList()
    }

    private fun finder(secret: () -> String): PasswordFinder = object : PasswordFinder {
        override fun reqPassword(resource: Resource<*>?): CharArray = secret().toCharArray()
        override fun shouldRetry(resource: Resource<*>?) = false
    }

    private class PasswordChangeRequired : UserAuthException("Password change required")

    // SSHJ's default password update provider returns null, serialized as an empty new
    // password. FileXplorer has no password-change flow, so decline before any reply.
    internal fun passwordMethod(password: String): AuthPassword = object : AuthPassword(finder { password }) {
        override fun handle(message: Message, packet: SSHPacket) {
            if (message == Message.USERAUTH_60) throw PasswordChangeRequired()
            super.handle(message, packet)
        }
    }

    // SSHJ tries every method in one auth call even after a method throws. Only offer
    // keyboard-interactive after we have ruled out a password change or transport error.
    internal fun authenticatePassword(client: SSHClient, username: String, password: String) {
        try {
            client.auth(username, passwordMethod(password))
        } catch (e: UserAuthException) {
            checkPasswordRejection(e, client.isConnected && !client.socket.isClosed)
            client.auth(username, AuthKeyboardInteractive(PasswordResponseProvider(finder { password })))
        }
    }

    /** Only an ordinary server rejection (no nested method failure) may invalidate the password. */
    internal fun checkPasswordRejection(error: UserAuthException, connected: Boolean) {
        if (connected && !Thread.currentThread().isInterrupted) {
            if (error is PasswordChangeRequired || error.cause is PasswordChangeRequired) {
                throw FsException(FsError.AUTH, "Password change required. Change it on the server before signing in again.", error)
            }
            val method = error.cause ?: return
            if (method is UserAuthException && method.cause == null) {
                throw FsException(FsError.AUTH, "The server requested an unsupported password sign-in step.", error)
            }
        }
        throw FsException(FsError.DISCONNECTED, "The SSH connection was interrupted during sign-in.", error)
    }

    /** Opens, verifies and authenticates an SSH connection. Throws [FsException] with a plain-language reason. */
    fun connect(conn: Connection, creds: RemoteCredentials, socketFactory: SocketFactory? = null): SSHClient {
        ensureCrypto()
        val verifier = Verifier(conn, creds)
        fun open(): SSHClient {
            val config = DefaultConfig().apply { keepAliveProvider = KeepAliveProvider.KEEP_ALIVE }
            val client = SSHClient(config)
            if (socketFactory != null) client.socketFactory = socketFactory
            client.addHostKeyVerifier(verifier)
            client.connectTimeout = 15_000
            client.timeout = 0
            try {
                client.connect(conn.host, conn.port)
            } catch (e: Exception) {
                runCatching { client.disconnect() }
                if (verifier.changed != null) {
                    val c = verifier.changed!!
                    throw FsException(FsError.AUTH,
                        "The server's identity has changed. Expected ${conn.hostKey?.algorithm} ${conn.hostKey?.fingerprint}, " +
                            "but it presented ${c.algorithm} ${c.fingerprint}. This can mean someone is intercepting the connection. " +
                            "If you know the server was reinstalled, remove the saved server key in the connection settings and connect again.", e)
                }
                if (verifier.declined) throw FsException(FsError.AUTH, "You did not trust the server's identity, so the connection was not made.", e)
                throw networkError(conn, e)
            }
            client.connection.keepAlive.keepAliveInterval = 20
            return client
        }

        var client = open()
        try {
            when (conn.sftpAuth) {
                SftpAuth.PASSWORD -> {
                    var attempt = 0
                    while (true) {
                        val pw = creds.password(conn, retry = attempt > 0)
                        try {
                            authenticatePassword(client, conn.username, pw)
                            break
                        } catch (e: UserAuthException) {
                            checkPasswordRejection(e, client.isConnected && !client.socket.isClosed)
                            creds.rejected(conn, password = true)
                            if (++attempt >= 3) throw FsException(FsError.AUTH, "The server did not accept the user name or password.", e)
                            if (!client.isConnected) { runCatching { client.disconnect() }; client = open() }
                        }
                    }
                }
                SftpAuth.KEY -> {
                    var keyText = creds.privateKey(conn, retry = false)
                    var attempt = 0
                    while (true) {
                        var asked = false
                        val provider = try {
                            val kp = client.loadKeys(keyText, null as String?, finder { asked = true; creds.passphrase(conn, retry = attempt > 0) })
                            kp.private // decrypt now so a wrong passphrase is reported here
                            kp
                        } catch (e: FsException) {
                            throw e
                        } catch (e: Exception) {
                            if (asked) {
                                creds.rejected(conn, passphrase = true)
                                if (++attempt >= 3) throw FsException(FsError.AUTH, "The key passphrase was not correct.", e)
                                continue
                            }
                            creds.rejected(conn, privateKey = true)
                            if (++attempt >= 3) throw FsException(FsError.AUTH, "The private key could not be read. Use an OpenSSH or PEM private key.", e)
                            keyText = creds.privateKey(conn, retry = true)
                            continue
                        }
                        try {
                            client.authPublickey(conn.username, provider)
                            break
                        } catch (e: UserAuthException) {
                            throw FsException(FsError.AUTH, "The server did not accept this key for user ${conn.username}.", e)
                        }
                    }
                }
            }
            return client
        } catch (e: Throwable) {
            runCatching { client.disconnect() }
            if (e is FsException) throw e
            throw networkError(conn, e)
        }
    }

    fun networkError(conn: Connection, e: Throwable): FsException = when (e) {
        is FsException -> e
        is UnknownHostException -> FsException(FsError.DISCONNECTED, "Cannot find the server \"${conn.host}\". Check the address and your network.", e)
        is ConnectException, is NoRouteToHostException -> FsException(FsError.DISCONNECTED, "Cannot reach ${conn.host} on port ${conn.port}. The server may be off or blocked.", e)
        is SocketTimeoutException -> FsException(FsError.DISCONNECTED, "The server ${conn.host} did not respond in time.", e)
        is UserAuthException -> FsException(FsError.AUTH, "The server did not accept the sign-in.", e)
        is TransportException, is SocketException -> FsException(FsError.DISCONNECTED, "The connection to ${conn.host} was lost.", e)
        else -> FsException(FsError.DISCONNECTED, "Could not connect to ${conn.host}: ${e.message ?: e.javaClass.simpleName}", e)
    }

    /** Maps an SFTP status to the closest [FsError]. */
    fun sftpError(path: String, e: Throwable): FsException {
        if (e is FsException) return e
        if (e !is SFTPException) {
            return if (e is IOException) FsException(FsError.DISCONNECTED, "The connection was lost while working on $path.", e)
            else FsException(FsError.IO, e.message ?: e.javaClass.simpleName, e)
        }
        val (err, msg) = when (e.statusCode) {
            Response.StatusCode.NO_SUCH_FILE, Response.StatusCode.NO_SUCH_PATH -> FsError.NOT_FOUND to "Not found: $path"
            Response.StatusCode.PERMISSION_DENIED, Response.StatusCode.WRITE_PROTECT -> FsError.ACCESS_DENIED to "Permission denied: $path"
            Response.StatusCode.FILE_ALREADY_EXISTS -> FsError.EXISTS to "Already exists: $path"
            Response.StatusCode.DIR_NOT_EMPTY -> FsError.NOT_EMPTY to "Folder is not empty: $path"
            Response.StatusCode.NOT_A_DIRECTORY -> FsError.NOT_DIRECTORY to "Not a folder: $path"
            Response.StatusCode.FILE_IS_A_DIRECTORY -> FsError.IS_DIRECTORY to "Is a folder: $path"
            Response.StatusCode.OP_UNSUPPORTED -> FsError.UNSUPPORTED to "The server does not support this operation"
            Response.StatusCode.NO_CONNECTION, Response.StatusCode.CONNECITON_LOST -> FsError.DISCONNECTED to "The connection was lost"
            Response.StatusCode.NO_SPACE_ON_FILESYSTEM, Response.StatusCode.QUOTA_EXCEEDED -> FsError.IO to "The server is out of space"
            else -> FsError.IO to "The server refused the operation on $path${e.message?.let { ": $it" } ?: ""}"
        }
        return FsException(err, msg, e)
    }
}
