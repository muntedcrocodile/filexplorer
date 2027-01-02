// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import net.schmizz.sshj.common.Message
import net.schmizz.sshj.common.SSHPacket
import net.schmizz.sshj.connection.ConnectionException
import net.schmizz.sshj.transport.Transport
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.userauth.AuthParams
import net.schmizz.sshj.userauth.UserAuthException
import okhttp3.Protocol as HttpProtocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.lang.reflect.Proxy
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
            override fun secret(c: Connection, kind: SecretKind, retry: Boolean): String {
                if (retry) throw FsException(FsError.AUTH, "retry")
                return attempt.secret(c, kind, false)
            }
        }
        try { Ssh.passwordLogin(conn, login, auth) } finally { attempt.ended(conn, null) }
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

    private fun challenge(vararg questions: String, name: String = "", instruction: String = "", echo: Boolean = false) =
        SSHPacket().apply {
            putString(name)
            putString(instruction)
            putString("")
            putUInt32(questions.size.toLong())
            for (question in questions) {
                putString(question)
                putBoolean(echo)
            }
        }

    /** Let SSHJ encode the replies so the test checks what actually goes out on the wire. */
    private fun pamReplies(vararg rounds: SSHPacket): List<List<String>> {
        val replies = mutableListOf<List<String>>()
        val wire = Proxy.newProxyInstance(Transport::class.java.classLoader, arrayOf(Transport::class.java)) { _, method, args ->
            when (method.name) {
                "getRemoteHost" -> conn.host
                "write" -> {
                    val packet = args!![0] as SSHPacket
                    assertEquals(Message.USERAUTH_INFO_RESPONSE, packet.readMessageID())
                    replies.add(List(packet.readUInt32AsInt()) { packet.readString() })
                    assertEquals(0, packet.available())
                    0L
                }
                else -> error("Unexpected transport call $method")
            }
        } as Transport
        signIn(Methods(listOf("keyboard-interactive")) { _, exchange ->
            val method = exchange.keyboardMethod()
            method.init(object : AuthParams {
                override fun getUsername() = conn.username
                override fun getTransport() = wire
                override fun getNextServiceName() = "ssh-connection"
            })
            for (round in rounds) method.handle(Message.USERAUTH_60, round)
            assertTrue(exchange.submitted)
            assertFalse(exchange.unanswered)
        })
        assertEquals("saved", store.secrets(conn.id).password)
        return replies
    }

    @Test fun pamMayFinishWithAnInformationalRoundAfterThePassword() {
        val replies = pamReplies(
            challenge("Password:"),
            challenge(name = "PAM", instruction = "Password for another: no action required"),
        )
        assertEquals(listOf(listOf("saved"), emptyList()), replies)
    }

    @Test fun pamMayStartWithAnInformationalRoundBeforeThePassword() {
        val replies = pamReplies(
            challenge(name = "Second factor", instruction = "No OTP required"),
            challenge("Password:", name = "Password for user"),
        )
        assertEquals(listOf(emptyList(), listOf("saved")), replies)
    }

    @Test fun ambiguousKeyboardChallengeNeverReleasesOrInvalidatesThePassword() {
        for (packet in listOf(
            challenge("Password:", "Verification code:"), challenge("OTP:", "Password:"),
            challenge("Password:", "Password:"), challenge("One-time password:"), challenge("New password:"),
            challenge("Password:", echo = true), challenge("Password for another:"),
            challenge("User's password:"), challenge("(another) Password:"),
            challenge("Password:", name = "Authentication for another"),
            challenge("Password:", instruction = "Please enter another's password:"),
            challenge("Password:", instruction = "User: another"),
            challenge("Password:", name = "Second factor"), challenge("Password:", instruction = "Enter OTP"),
        )) {
            val auth = Methods { method, exchange ->
                if (method == "password") {
                    exchange.password()
                    throw UserAuthException("try keyboard-interactive")
                }
                try {
                    exchange.keyboardMethod().handle(Message.USERAUTH_60, packet)
                    fail("Ambiguous challenge accepted")
                } finally {
                    assertFalse(exchange.submitted)
                    assertTrue(exchange.unanswered)
                }
            }
            val failure = assertThrows(FsException::class.java) { signIn(auth) }
            assertEquals(FsError.AUTH, failure.error)
            assertEquals("The server needs another sign-in factor that FileXplorer does not support", failure.message)
            assertEquals("saved", store.secrets(conn.id).password)
        }
    }

    @Test fun repeatedPasswordChallengeDoesNotReceiveAnotherAnswerOrInvalidateTheFirst() {
        val auth = Methods(listOf("keyboard-interactive")) { _, exchange ->
            exchange.checkChallenge(challenge("Password:"))
            assertArrayEquals("saved".toCharArray(), exchange.getResponse("Password:", false))
            exchange.keyboardMethod().handle(Message.USERAUTH_60, challenge("Password:"))
            fail("Repeated challenge accepted")
        }
        val failure = assertThrows(FsException::class.java) { signIn(auth) }
        assertEquals("The server needs another sign-in factor that FileXplorer does not support", failure.message)
        assertEquals("saved", store.secrets(conn.id).password)
    }

    @Test fun keyboardOnlyRejectionRequiresAnActualPasswordChallenge() {
        for (prompt in listOf(null, "Password for user: ", "user's password:", "(user) Password:")) {
            val auth = Methods(listOf("keyboard-interactive")) { _, exchange ->
                if (prompt != null) {
                    val packet = challenge(prompt)
                    exchange.checkChallenge(packet)
                    assertEquals(0, packet.rpos())
                    assertArrayEquals("saved".toCharArray(), exchange.getResponse(prompt, false))
                }
                throw UserAuthException("rejected")
            }
            assertEquals(FsError.AUTH, assertThrows(FsException::class.java) { signIn(auth) }.error)
            assertEquals(listOf("keyboard-interactive"), auth.tried)
            assertEquals(if (prompt != null) null else "saved", store.secrets(conn.id).password)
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
        val terminal = SshShellTransport(conn.id, null, conn.fingerprint)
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
        SshShellTransport(conn.id, null, conn.fingerprint).recordRefusal(refusal, true)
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
