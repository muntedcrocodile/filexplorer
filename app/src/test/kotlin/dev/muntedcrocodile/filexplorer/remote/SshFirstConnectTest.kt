// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The first connection to an SSH server asks the user to check its key, for as long as that takes. */
class SshFirstConnectTest {
    private val key = FakeSshServer.newHostKey()

    /** The fake server cannot sign anyone in, so reaching the private key is success. */
    private class Credentials(
        private val server: FakeSshServer,
        private val answer: (TrustedHostKey) -> Boolean,
    ) : RemoteCredentials {
        val asked = mutableListOf<TrustedHostKey>()
        /** Connections open on the server when sign-in started. Null = never got that far. */
        var openAtSignIn: Int? = null

        override fun password(c: Connection, retry: Boolean): String = error("Unexpected password request")
        override fun passphrase(c: Connection, retry: Boolean): String = error("Unexpected passphrase request")
        override fun rejected(c: Connection, password: Boolean, privateKey: Boolean, passphrase: Boolean) = Unit
        override fun privateKey(c: Connection, retry: Boolean): String {
            openAtSignIn = server.open
            throw FsException(FsError.AUTH, SIGN_IN)
        }
        override fun trustNewHostKey(c: Connection, key: TrustedHostKey): Boolean {
            asked += key
            return answer(key)
        }
    }

    private companion object { const val SIGN_IN = "test: sign-in started" }

    private fun connect(server: FakeSshServer, credentials: Credentials, pinned: TrustedHostKey? = null): FsException {
        val conn = Connection("first", Protocol.SFTP, "label", "127.0.0.1", server.port, username = "me",
            sftpAuth = SftpAuth.KEY, hostKey = pinned)
        val failure = try {
            Ssh.connect(conn, credentials).close()
            null
        } catch (e: FsException) { e }
        assertEquals(emptyList<Throwable>(), server.failures)
        return failure ?: throw AssertionError("The fake server cannot sign anyone in")
    }

    /** sshj gives a whole key exchange 30 seconds. Nothing may be running while the user reads. */
    @Test fun noConnectionWaitsForTheAnswer() {
        FakeSshServer { key }.use { server ->
            var idle = false
            val credentials = Credentials(server) { idle = server.awaitNoneOpen(); true }
            assertEquals(SIGN_IN, connect(server, credentials).message)
            assertTrue("A connection stayed open during the question", idle)
            assertEquals(listOf(FakeSshServer.trusted(key)), credentials.asked)
        }
    }

    /** sshd drops a client that has not signed in after LoginGraceTime. */
    @Test fun serverHangingUpDuringTheQuestionDoesNotLoseTheConnection() {
        FakeSshServer(firstGraceMillis = 500) { key }.use { server ->
            val credentials = Credentials(server) { server.awaitNoneOpen() }
            assertEquals(SIGN_IN, connect(server, credentials).message)
            assertEquals("Sign-in needs a live connection", 1, credentials.openAtSignIn)
        }
    }

    @Test fun onlyTheAcceptedKeyIsUsedAfterTheQuestion() {
        val other = FakeSshServer.newHostKey()
        FakeSshServer { number -> if (number == 1) key else other }.use { server ->
            val credentials = Credentials(server) { true }
            val failure = connect(server, credentials)
            assertEquals(FsError.AUTH, failure.error)
            val text = failure.userMessage
            assertTrue(text, "identity has changed" in text)
            assertTrue(text, FakeSshServer.trusted(key).fingerprint in text)
            assertTrue(text, FakeSshServer.trusted(other).fingerprint in text)
            assertEquals(1, credentials.asked.size)
            assertNull(credentials.openAtSignIn)
        }
    }

    @Test fun decliningTheKeyConnectsNoFurther() {
        FakeSshServer { key }.use { server ->
            val credentials = Credentials(server) { false }
            val failure = connect(server, credentials)
            assertEquals(FsError.AUTH, failure.error)
            assertTrue(failure.userMessage, "did not trust" in failure.userMessage)
            assertEquals(1, server.connections)
            assertNull(credentials.openAtSignIn)
        }
    }

    /** Editing the profile cancels its connections, but not the tab or job that asked for one. */
    @Test fun cancellingTheConnectionDuringTheQuestionIsAConnectionError() {
        FakeSshServer { key }.use { server ->
            val scope = RemoteCancellation()
            val credentials = Credentials(server) { scope.cancel(); scope.check(); true }
            val failure = scope.run { connect(server, credentials) }
            assertEquals(FsError.DISCONNECTED, failure.error)
            assertEquals(1, server.connections)
            assertNull(credentials.openAtSignIn)
        }
    }

    @Test fun pinnedKeyNeedsNoQuestionAndOneConnection() {
        FakeSshServer { key }.use { server ->
            val credentials = Credentials(server) { fail("Asked about a pinned key"); false }
            assertEquals(SIGN_IN, connect(server, credentials, FakeSshServer.trusted(key)).message)
            assertEquals(1, server.connections)
        }
    }

    /** The bound for a server that stops answering. Never raise it to wait for the user. */
    @Test fun keyExchangeStaysBounded() {
        Ssh.ensureCrypto()
        assertEquals(30_000, Ssh.config().timeoutMs)
    }
}
