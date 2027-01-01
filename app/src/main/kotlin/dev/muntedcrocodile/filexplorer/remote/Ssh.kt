// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import android.util.Log
import dev.muntedcrocodile.filexplorer.fs.Failure
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.THE_SERVER
import dev.muntedcrocodile.filexplorer.fs.describe
import dev.muntedcrocodile.filexplorer.fs.errorText
import dev.muntedcrocodile.filexplorer.fs.failureOf
import net.schmizz.keepalive.KeepAliveProvider
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.SecurityProfile
import net.schmizz.sshj.connection.ConnectionException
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
import net.schmizz.sshj.userauth.method.AuthNone
import net.schmizz.sshj.userauth.method.AuthPassword
import net.schmizz.sshj.userauth.method.ChallengeResponseProvider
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
import java.util.concurrent.TimeoutException
import javax.net.SocketFactory

/** SSH connection set-up shared by the SFTP backend and the SSH terminal. */
object Ssh {
    /** The button in the connection settings. The changed-key message names it. */
    const val FORGET_SERVER_KEY = "Forget this server key"

    @Volatile private var cryptoReady = false

    /**
     * Android ships a stripped-down provider registered as "BC" that lacks algorithms sshj needs
     * (X25519, Ed25519, ...). Replace it with the full BouncyCastle provider and point sshj at it.
     * WebDAV relies on the lock too: until the swap is done, its trust setup finds no "BC".
     */
    @Synchronized
    fun ensureCrypto() {
        if (cryptoReady) return
        val existing = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME)
        if (existing == null || existing.javaClass != BouncyCastleProvider::class.java) {
            val full = BouncyCastleProvider() // If this throws, Android's own provider stays.
            Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
            Security.addProvider(full)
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

    /** Decides at once, on sshj's reader thread: the key exchange has 30 seconds in all. */
    private class Verifier(val conn: Connection) : HostKeyVerifier {
        /** The server's key when none is pinned. [connect] asks the user about it. */
        @Volatile var unknown: TrustedHostKey? = null
        @Volatile var changed: TrustedHostKey? = null

        override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
            val seen = TrustedHostKey(algorithm(key), fingerprint(key))
            when (conn.hostKey) {
                seen -> return true
                null -> unknown = seen
                else -> changed = seen
            }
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

    // SSHJ's default change-password provider can send an empty replacement.
    // Decline before it can build the update, even when a method runs on the reader thread.
    // passwordLogin stops at this before offering keyboard-interactive.
    internal fun passwordMethod(password: String): AuthPassword = passwordMethod { password }

    private fun passwordMethod(secret: () -> String): AuthPassword = object : AuthPassword(finder(secret)) {
        override fun handle(message: Message, packet: SSHPacket) {
            if (message == Message.USERAUTH_60) throw PasswordChangeRequired()
            super.handle(message, packet)
        }
    }

    /** A method error on a live connection is not a rejection of the password. */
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

    // No legacy fallback, including for previously saved profiles.
    internal fun config() = DefaultConfig(SecurityProfile.DEFAULT).apply {
        keepAliveProvider = KeepAliveProvider.KEEP_ALIVE
        setKeyExchangeFactories(keyExchangeFactories.filterNot { "sha1" in it.name || "group1-" in it.name })
        setKeyAlgorithms(keyAlgorithms.filterNot { it.name.startsWith("ssh-dss") || it.name.startsWith("ssh-rsa") })
        setCipherFactories(cipherFactories.filter { "-gcm" in it.name || "-ctr" in it.name || "poly1305" in it.name })
        setMACFactories(getMACFactories().filter { it.name.startsWith("hmac-sha2-") })
    }

    internal fun checkAuthTransport(error: Throwable, connected: Boolean) {
        RemoteCancellation.current?.check()
        if (!connected || generateSequence<Throwable>(error) { it.cause }.any {
                it is TransportException || it is ConnectionException || it is SocketException ||
                    it is SocketTimeoutException || it is TimeoutException
            }) {
            throw FsException(FsError.IO, "The connection failed during sign-in. Try again.", error)
        }
    }

    internal fun checkShellRefusal(error: ConnectionException, connected: Boolean) {
        // SSHJ 0.50 reports SSH_MSG_CHANNEL_FAILURE as a bare "Request failed".
        // Wrapped errors, timeouts and closed channels do not establish shell policy.
        if (!connected || error.cause != null || error.message != "Request failed") {
            throw FsException(FsError.DISCONNECTED, "The terminal connection was lost.", error)
        }
    }

    private fun anotherFactor(): Nothing = throw FsException(FsError.AUTH,
        "The server needs another sign-in factor that FileXplorer does not support")

    private val passwordPrompt = Regex(
        """(?:(?:\(([^()\s]+)\)|(\S+)'s)\s+)?password(?:\s+for\s+([^\s:]+))?\s*:?""", RegexOption.IGNORE_CASE)

    /** SSHJ calls the provider separately for each prompt. Inspect the entire challenge first. */
    internal class PasswordExchange(private val username: String, private val value: String? = null) : ChallengeResponseProvider {
        @Volatile var submitted = false
            private set
        @Volatile var unanswered = false
            private set
        private var approvedPrompt: String? = null

        fun password(): String = checkNotNull(value).also { submitted = true }

        private fun matchesPassword(text: String): Boolean {
            val match = passwordPrompt.matchEntire(text.trim()) ?: return false
            return match.groupValues.drop(1).all { it.isEmpty() || it == username }
        }

        private fun decline(): Nothing {
            unanswered = true
            throw UserAuthException("Unsupported keyboard-interactive challenge")
        }

        fun checkChallenge(packet: SSHPacket) {
            val start = packet.rpos()
            try {
                val name = packet.readString()
                val instruction = packet.readString()
                packet.readString() // language tag
                val count = packet.readUInt32()
                // PAM may send informational rounds with no prompts, before or after the
                // password. SSHJ answers them with zero responses; nothing is released.
                if (count == 0L) return
                if (count != 1L || submitted || unanswered || approvedPrompt != null ||
                    (name.isNotBlank() && !matchesPassword(name)) ||
                    (instruction.isNotBlank() && !matchesPassword(instruction))) decline()
                val prompt = packet.readString()
                if (packet.readBoolean() || packet.available() != 0 || !matchesPassword(prompt)) decline()
                approvedPrompt = prompt
            } catch (_: Buffer.BufferException) {
                decline()
            } finally {
                packet.rpos(start)
            }
        }

        fun keyboardMethod() = object : AuthKeyboardInteractive(this) {
            override fun handle(message: Message, packet: SSHPacket) {
                if (message == Message.USERAUTH_60) checkChallenge(packet)
                super.handle(message, packet)
            }
        }

        override fun getSubmethods() = emptyList<String>()
        override fun init(resource: Resource<*>?, name: String, instruction: String) = Unit
        override fun shouldRetry() = false

        override fun getResponse(prompt: String, echo: Boolean): CharArray {
            if (submitted || unanswered || echo || approvedPrompt != prompt) decline()
            approvedPrompt = null
            return password().toCharArray()
        }
    }

    internal interface PasswordAuth {
        val connected: Boolean
        val partial: Boolean
        val allowed: Collection<String>
        fun authenticate(method: String, exchange: PasswordExchange)
    }

    // SSHJ retains only the last exception in a multi-method auth call. Inspect the
    // reply to each method before trying the next, including the initial method list.
    internal fun passwordLogin(conn: Connection, login: RemoteCredentials, auth: PasswordAuth) {
        fun attempt(method: String, exchange: PasswordExchange): Boolean {
            RemoteCancellation.current?.check()
            try {
                auth.authenticate(method, exchange)
                return true
            } catch (e: IOException) {
                checkAuthTransport(e, auth.connected)
                if (auth.partial || exchange.unanswered) anotherFactor()
                // SSHJ wraps method errors as the cause. Only a plain failure reply
                // (authenticate returned false) is evidence of server rejection.
                if (e !is UserAuthException) {
                    throw FsException(FsError.IO, "The connection failed during sign-in. Try again.", e)
                }
                checkPasswordRejection(e, auth.connected)
                return false
            }
        }

        // Discover supported methods without sending a password. This distinguishes
        // keyboard-only servers from a change of methods after accepting a factor.
        if (attempt("none", PasswordExchange(conn.username))) {
            throw FsException(FsError.AUTH, "The server did not require a password for this account.")
        }
        val methods = listOf("password", "keyboard-interactive")
        repeat(3) { retry ->
            if (methods.none { it in auth.allowed }) anotherFactor()
            val pw = login.password(conn, retry > 0)
            var rejected = false
            for (method in methods) {
                if (method !in auth.allowed) continue
                val exchange = PasswordExchange(conn.username, pw)
                if (attempt(method, exchange)) return
                if (exchange.submitted) {
                    if (method !in auth.allowed) anotherFactor()
                    rejected = true
                }
            }
            if (!rejected) anotherFactor()
            login.rejected(conn, password = true)
        }
        throw FsException(FsError.AUTH, "The server did not accept the user name or password.")
    }

    /**
     * Opens, verifies and authenticates an SSH connection. Throws [FsException] with a plain-language reason.
     *
     * No connection is open while the user checks an unknown key. sshj would fail the key exchange
     * after 30 s, and a server drops a client that has not signed in (OpenSSH after 120 s). The first
     * connection only learns the key. After the answer a second one must present that same key.
     *
     * Each connection fails if the server stops answering: 15 s to connect, 90 s of silence before its
     * identification, 30 s for the key exchange and 30 s for each sign-in reply.
     */
    fun connect(conn: Connection, creds: RemoteCredentials, socketFactory: SocketFactory? = null): SSHClient =
        LocalNetwork.connecting(conn) { creds.signIn(conn) { signIn(conn, it, socketFactory) } }

    private fun signIn(conn: Connection, login: RemoteCredentials, socketFactory: SocketFactory?): SSHClient {
        ensureCrypto()
        @Suppress("NAME_SHADOWING") // The second connection pins the accepted key.
        fun open(conn: Connection, verifier: Verifier = Verifier(conn)): SSHClient {
            val client = SSHClient(config())
            if (socketFactory != null) client.socketFactory = socketFactory
            client.addHostKeyVerifier(verifier)
            client.connection.keepAlive.keepAliveInterval = 20
            client.connectTimeout = 15_000
            client.timeout = 90_000
            try {
                client.connect(conn.host, conn.port)
            } catch (e: Exception) {
                runCatching { client.disconnect() }
                if (verifier.changed != null) {
                    val c = verifier.changed!!
                    throw FsException(FsError.AUTH, changedKeyText(conn.hostKey, c), e)
                }
                throw networkError(conn, e)
            }
            return client
        }

        val first = Verifier(conn)
        val client = try { open(conn, first) } catch (e: FsException) {
            val seen = first.unknown ?: throw e
            val trusted = try {
                RemoteCancellation.current?.check()
                login.trustNewHostKey(conn, seen)
            } catch (failure: Exception) {
                throw networkError(conn, failure)
            }
            if (!trusted) throw FsException(FsError.AUTH, KEY_NOT_TRUSTED, e)
            open(conn.copy(hostKey = seen))
        }
        try {
            when (conn.sftpAuth) {
                SftpAuth.PASSWORD -> passwordLogin(conn, login, object : PasswordAuth {
                    override val connected get() = client.isConnected && client.socket?.isClosed == false && client.transport.isRunning
                    override val partial get() = client.userAuth.hadPartialSuccess()
                    override val allowed get() = client.userAuth.allowedMethods
                    override fun authenticate(method: String, exchange: PasswordExchange) {
                        val request = when (method) {
                            "none" -> AuthNone()
                            "password" -> passwordMethod(exchange::password)
                            "keyboard-interactive" -> exchange.keyboardMethod()
                            else -> error("Unknown SSH method")
                        }
                        client.auth(conn.username, request)
                    }
                })
                SftpAuth.KEY -> {
                    var keyText = login.privateKey(conn, retry = false)
                    var attempt = 0
                    while (true) {
                        var asked = false
                        val provider = try {
                            val kp = client.loadKeys(keyText, null as String?, finder { asked = true; login.passphrase(conn, retry = attempt > 0) })
                            kp.private // decrypt now so a wrong passphrase is reported here
                            kp
                        } catch (e: FsException) {
                            throw e
                        } catch (e: Exception) {
                            if (asked) {
                                RemoteCancellation.current?.check()
                                login.rejected(conn, passphrase = true)
                                if (++attempt >= 3) throw FsException(FsError.AUTH, "The key passphrase was not correct.", e)
                                continue
                            }
                            RemoteCancellation.current?.check()
                            login.rejected(conn, privateKey = true)
                            if (++attempt >= 3) throw FsException(FsError.AUTH, "The private key could not be read. Use an OpenSSH or PEM private key.", e)
                            keyText = login.privateKey(conn, retry = true)
                            continue
                        }
                        try {
                            client.authPublickey(conn.username, provider)
                            break
                        } catch (e: UserAuthException) {
                            checkAuthTransport(e, client.isConnected)
                            if (client.userAuth.hadPartialSuccess()) anotherFactor()
                            throw FsException(FsError.AUTH, "The server did not accept this key for user ${conn.username}.", e)
                        }
                    }
                }
            }
            login.authenticated(conn)
            return client
        } catch (e: Throwable) {
            runCatching { client.disconnect() }
            if (e is FsException) throw e
            throw networkError(conn, e)
        }
    }

    internal fun changedKeyText(expected: TrustedHostKey?, seen: TrustedHostKey): String =
        "The server's identity has changed. Expected ${expected?.algorithm} ${expected?.fingerprint}, " +
            "but it presented ${seen.algorithm} ${seen.fingerprint}. This can mean someone is intercepting the connection. " +
            "If you know the server was reinstalled, open this connection's settings, choose \"$FORGET_SERVER_KEY\" " +
            "and connect again. Otherwise do not connect."

    /** [errorText] that also knows SSHJ's own connection errors. */
    internal fun failureText(e: Throwable, name: String, host: String? = null): String =
        errorText(if ((e is TransportException || e is ConnectionException) && causes(e).none { it is FsException })
            FsException(Failure.LOST, name, e, host) else e, name, host)

    /**
     * What to say when [e] ended a job, or the opening of an archive, because the server could not be reached
     * any more. Null when it ended for another reason. A failed job has no Retry, so the text says to start again.
     */
    internal fun lostText(e: Throwable): String? {
        val known = causes(e).firstNotNullOfOrNull { it as? FsException }
        val failure = when {
            // A text for one particular situation stays.
            known != null -> known.failure?.takeIf { it == Failure.LOST || it == Failure.TIMEOUT } ?: return null
            timedOut(e) -> Failure.TIMEOUT
            causes(e).any { it is TransportException || it is ConnectionException } -> Failure.LOST
            else -> failureOf(e)?.takeIf { it.error == FsError.DISCONNECTED } ?: return null
        }
        return when (failure) {
            Failure.LOST -> "The connection to the server was lost. Check your network, then start again."
            Failure.TIMEOUT -> "The server did not answer in time. Check that it is running, then start again."
            else -> failure.text("", THE_SERVER)
        }
    }

    private fun causes(e: Throwable) = generateSequence(e) { it.cause }.take(16)

    /** SSHJ reports a failed algorithm negotiation as a plain TransportException. Only its text tells. */
    private fun noCommonAlgorithm(e: Throwable) =
        causes(e).any { it is TransportException && it.message?.startsWith("Unable to reach a settlement of") == true }

    internal fun timedOut(e: Throwable) = causes(e).any { it is TimeoutException || it is SocketTimeoutException }

    fun networkError(conn: Connection, e: Throwable): FsException = when (e) {
        is FsException -> e
        is UnknownHostException -> FsException(FsError.DISCONNECTED, "Cannot find the server \"${conn.host}\". Check the address and your network.", e)
        is ConnectException, is NoRouteToHostException -> FsException(FsError.DISCONNECTED, "Cannot reach ${conn.host} on port ${conn.port}. The server may be off or blocked.", e)
        is SocketTimeoutException -> FsException(Failure.TIMEOUT, conn.host, e, conn.host)
        is UserAuthException -> FsException(FsError.AUTH, "The server did not accept the sign-in.", e)
        is TransportException, is SocketException ->
            if (noCommonAlgorithm(e)) FsException(FsError.DISCONNECTED,
                "${conn.host} only offers outdated security settings that FileXplorer does not use. Update the server.", e)
            else FsException(if (timedOut(e)) Failure.TIMEOUT else Failure.LOST, conn.host, e, conn.host)
        else -> {
            val known = if (timedOut(e)) Failure.TIMEOUT else failureOf(e)?.takeIf { it.error == FsError.DISCONNECTED }
            if (known != null) FsException(known, conn.host, e, conn.host)
            else FsException(FsError.DISCONNECTED,
                "Could not connect to ${conn.host}. Check the address and that the server is running.", e)
        }
    }

    /** Maps an SFTP status to the closest [FsError]. */
    fun sftpError(path: String, e: Throwable): FsException {
        if (e is FsException) return e
        // SSHJ wraps its own time limit in an SFTPException without a real status.
        if (timedOut(e)) return FsException(Failure.TIMEOUT, path, e, THE_SERVER)
        if (e !is SFTPException) {
            return if (e is IOException) FsException(FsError.DISCONNECTED, "The connection was lost while working on $path.", e)
            else FsException(FsError.IO, describe(e, path, THE_SERVER), e)
        }
        val failure = when (e.statusCode) {
            Response.StatusCode.NO_SUCH_FILE, Response.StatusCode.NO_SUCH_PATH -> Failure.GONE
            Response.StatusCode.PERMISSION_DENIED -> Failure.DENIED
            Response.StatusCode.WRITE_PROTECT -> Failure.READ_ONLY
            Response.StatusCode.FILE_ALREADY_EXISTS -> Failure.EXISTS
            Response.StatusCode.DIR_NOT_EMPTY -> Failure.NOT_EMPTY
            Response.StatusCode.NOT_A_DIRECTORY -> Failure.NOT_DIRECTORY
            Response.StatusCode.FILE_IS_A_DIRECTORY -> Failure.IS_DIRECTORY
            Response.StatusCode.OP_UNSUPPORTED -> Failure.UNSUPPORTED
            Response.StatusCode.NO_CONNECTION, Response.StatusCode.CONNECITON_LOST -> Failure.LOST
            Response.StatusCode.NO_SPACE_ON_FILESYSTEM, Response.StatusCode.QUOTA_EXCEEDED -> Failure.FULL
            else -> {
                Log.w("FXError", "SFTP status ${e.statusCode}")
                Failure.REFUSED
            }
        }
        return FsException(failure, path, e, THE_SERVER)
    }
}
