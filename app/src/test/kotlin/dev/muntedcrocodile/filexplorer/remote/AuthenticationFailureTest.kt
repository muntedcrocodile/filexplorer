// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import net.schmizz.sshj.common.Message
import net.schmizz.sshj.common.SSHPacket
import net.schmizz.sshj.connection.ConnectionException
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.userauth.UserAuthException
import okhttp3.Protocol as HttpProtocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeoutException

class AuthenticationFailureTest {
    @get:Rule val folder = TemporaryFolder()
    private val conn = Connection("auth", Protocol.SFTP, "server", "example.org", username = "user")
    private val store by lazy { ConnectionStore(folder.root, folder.root, null) }

    private class Methods(
        override var allowed: List<String> = listOf("password", "keyboard-interactive"),
        val reply: Methods.(String, Ssh.PasswordExchange) -> Unit,
    ) : Ssh.PasswordAuth {
        override var connected = true
        override var partial = false
        val tried = mutableListOf<String>()
        override fun authenticate(method: String, exchange: Ssh.PasswordExchange) {
            if (method == "none") throw UserAuthException("methods")
            tried += method
            reply(method, exchange)
        }
    }

    private fun signIn(auth: Methods) {
        store.save(conn, Secrets("saved"))
        val attempt = InteractiveCredentials(store).forAttempt()
        val login = object : RemoteCredentials by attempt {
            override fun password(c: Connection, retry: Boolean): String {
                if (retry) throw FsException(FsError.AUTH, "retry")
                return attempt.password(c, false)
            }
        }
        Ssh.passwordLogin(conn, login, auth)
    }

    @Test fun changeRequestStopsSignInWithoutSendingAnUpdateOrForgettingThePassword() {
        val auth = Methods { _, exchange ->
            val method = Ssh.passwordMethod(exchange.password())
            val change = assertThrows(UserAuthException::class.java) {
                method.handle(Message.USERAUTH_60, SSHPacket().putString("Password expired").putString("en"))
            }
            throw UserAuthException("Exhausted available authentication methods", change)
        }
        val failure = assertThrows(FsException::class.java) { signIn(auth) }
        assertEquals(FsError.AUTH, failure.error)
        assertEquals(listOf("password"), auth.tried)
        assertEquals("saved", store.secrets(conn.id).password)
    }

    @Test fun troubleOnEitherMethodPreservesThePasswordAndStopsFallback() {
        for (broken in listOf("password", "keyboard-interactive")) {
            val auth = Methods { method, exchange ->
                assertEquals("saved", exchange.password())
                if (method != broken) throw UserAuthException("rejected")
                throw UserAuthException("failure", SocketTimeoutException())
            }
            val error = assertThrows(FsException::class.java) { signIn(auth) }
            assertEquals(FsError.IO, error.error)
            assertEquals(broken, auth.tried.last())
            assertEquals("saved", store.secrets(conn.id).password)
        }
    }

    @Test fun cancellationWhileWaitingForFallbackKeepsThePassword() {
        val scope = RemoteCancellation()
        val auth = Methods { method, exchange ->
            exchange.password()
            if (method == "keyboard-interactive") scope.cancel()
            throw UserAuthException("interrupted")
        }
        assertThrows(java.util.concurrent.CancellationException::class.java) { scope.run { signIn(auth) } }
        assertEquals(listOf("password", "keyboard-interactive"), auth.tried)
        assertEquals("saved", store.secrets(conn.id).password)
    }

    @Test fun partialSuccessOrNewlyRequiredFactorStopsBeforeReusingOrForgettingPassword() {
        for (explicit in listOf(true, false)) {
            val auth = Methods { _, exchange ->
                exchange.password()
                if (explicit) partial = true else allowed = listOf("keyboard-interactive")
                throw UserAuthException("additional factor")
            }
            val error = assertThrows(FsException::class.java) { signIn(auth) }
            assertEquals(FsError.AUTH, error.error)
            assertEquals("The server needs another sign-in factor that FileXplorer does not support", error.message)
            assertEquals(listOf("password"), auth.tried)
            assertEquals("saved", store.secrets(conn.id).password)
        }
    }

    @Test fun mixedKeyboardPromptsNeverInvalidateThePasswordEvenAfterAnEarlierRejection() {
        for (extra in listOf("Verification code:", "One-time password:", "New password:", "Password:")) {
            val auth = Methods { method, exchange ->
                if (method == "password") {
                    exchange.password()
                    throw UserAuthException("try keyboard-interactive")
                }
                assertArrayEquals("saved".toCharArray(), exchange.getResponse("Password: ", false))
                assertTrue(exchange.getResponse(extra, extra == "Password:").isEmpty())
                // The next challenge must not erase the unanswered prompt from the previous round.
                exchange.init(null, "", "")
                assertTrue(exchange.unanswered)
                throw UserAuthException("rejected")
            }
            val failure = assertThrows(FsException::class.java) { signIn(auth) }
            assertEquals(FsError.AUTH, failure.error)
            assertEquals("The server needs another sign-in factor that FileXplorer does not support", failure.message)
            assertEquals(listOf("password", "keyboard-interactive"), auth.tried)
            assertEquals("saved", store.secrets(conn.id).password)
        }
    }

    @Test fun keyboardOnlyRejectionRequiresAnActualPasswordChallenge() {
        for (challenge in listOf(false, true)) {
            val auth = Methods(listOf("keyboard-interactive")) { _, exchange ->
                if (challenge) assertArrayEquals("saved".toCharArray(), exchange.getResponse("Password for user: ", false))
                throw UserAuthException("rejected")
            }
            assertEquals(FsError.AUTH, assertThrows(FsException::class.java) { signIn(auth) }.error)
            assertEquals(listOf("keyboard-interactive"), auth.tried)
            assertEquals(if (challenge) null else "saved", store.secrets(conn.id).password)
        }
    }

    @Test fun successfulFallbackKeepsThePassword() {
        val auth = Methods { method, exchange ->
            assertEquals("saved", exchange.password())
            if (method == "password") throw UserAuthException("rejected")
        }
        signIn(auth)
        assertEquals(listOf("password", "keyboard-interactive"), auth.tried)
        assertEquals("saved", store.secrets(conn.id).password)
    }

    @Test fun onlyLiveShellRequestRefusalsChangeAvailability() {
        Remote.init(store)
        store.save(conn)
        Remote.recordShell(conn.id, true)
        val terminal = SshShellTransport(conn.id, null)
        fun lost(error: ConnectionException, connected: Boolean) {
            val result = assertThrows(FsException::class.java) { terminal.recordRefusal(error, connected) }
            assertEquals(FsError.DISCONNECTED, result.error)
            assertEquals(true, Remote.shellAvailability(conn.id))
        }
        val refusal = ConnectionException("Request failed")
        lost(refusal, false)
        lost(ConnectionException(TransportException("closed")), true)
        lost(ConnectionException(SocketTimeoutException()), true)
        terminal.close()
        lost(refusal, true)
        SshShellTransport(conn.id, null).recordRefusal(refusal, true)
        assertEquals(false, Remote.shellAvailability(conn.id))
    }

    @Test fun disconnectedOrWrappedTransportErrorsAreNotAuthenticationRejections() {
        for (cause in listOf(TransportException("closed"), ConnectionException("closed"),
            SocketException(), SocketTimeoutException(), TimeoutException())) {
            val error = UserAuthException("sign-in", Exception(cause))
            assertEquals(FsError.IO, assertThrows(FsException::class.java) { Ssh.checkAuthTransport(error, true) }.error)
        }
        val rejection = UserAuthException("rejected")
        assertEquals(FsError.IO, assertThrows(FsException::class.java) { Ssh.checkAuthTransport(rejection, false) }.error)
        Ssh.checkAuthTransport(rejection, true)
    }

    @Test fun onlyAnOfferedAndUsedPasswordSchemeCanTriggerForget() {
        val auth = HttpAuth("user", "pass", "example.org", 443)
        fun rejected(sent: String?, challenge: String): Boolean {
            val req = Request.Builder().url("https://example.org/")
                .apply { if (sent != null) header("Authorization", "$sent example") }.build()
            val response = Response.Builder().request(req).code(401).protocol(HttpProtocol.HTTP_1_1).message("Unauthorized")
                .header("WWW-Authenticate", challenge).build()
            return auth.passwordRejected(req, response)
        }
        val basic = "Basic realm=\"dav\""
        val digest = "Digest realm=\"dav\", nonce=\"x\", qop=\"auth\""
        assertFalse(rejected(null, basic))
        assertFalse(rejected("Basic", "Bearer realm=\"dav\""))
        assertFalse(rejected("Basic", "Custom realm=\"dav\""))
        assertFalse(rejected("Basic", digest))
        assertFalse(rejected("Digest", "$digest, stale=true"))
        assertFalse(rejected("Digest", "$digest, algorithm=other"))
        assertTrue(rejected("Basic", basic))
        assertTrue(rejected("Digest", digest))
    }
}
