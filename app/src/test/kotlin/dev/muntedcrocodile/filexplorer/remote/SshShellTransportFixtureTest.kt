// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.terminal.SshTransport
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit

/** Same opt-in fixture, pinned host and generated credentials as RemoteFixtureTest. */
class SshShellTransportFixtureTest {
    companion object {
        @BeforeClass @JvmStatic fun locate() = RemoteFixtureTest.locate()
    }

    private val conn = Connection("terminal-test", Protocol.SFTP, "fixture", "127.0.0.1",
        System.getenv("FILEXPLORER_SSH_FIXTURE_PORT")?.toInt() ?: 22222,
        username = "fixture", hostKey = TrustedHostKey("ssh-ed25519", RemoteFixtureTest.fingerprintOf("ssh-host.pub")))
    private val credentials = object : RemoteCredentials {
        override fun password(c: Connection, retry: Boolean): String {
            check(!retry)
            return RemoteFixtureTest.secret("password")
        }
        override fun privateKey(c: Connection, retry: Boolean) = error("Unexpected key")
        override fun passphrase(c: Connection, retry: Boolean) = error("Unexpected passphrase")
        override fun rejected(c: Connection, password: Boolean, privateKey: Boolean, passphrase: Boolean) = Unit
        override fun trustNewHostKey(c: Connection, key: TrustedHostKey) = false
    }
    private val error = MutableStateFlow<String?>(null)
    private val output = ByteArrayOutputStream()
    private val exited = CountDownLatch(1)
    private val ready = CountDownLatch(1)
    private var code: Int? = null

    private fun start(path: String, source: RemoteCredentials = credentials): SshTransport {
        val tab = SshTransport(SshShellTransport(conn.id, path, conn.fingerprint, { conn }, { source }), error, MutableStateFlow(false))
        tab.start(80, 24, { bytes, n ->
            output.write(bytes, 0, n)
            if ("ready42" in output.toString(Charsets.UTF_8)) ready.countDown()
        }, { code = it; exited.countDown() })
        return tab
    }

    @Test fun tabStartsInQuotedDirectoryAndResizesExecPty() {
        val path = "/data/shell-${System.nanoTime()} it's \$(false)"
        SftpSession(conn, Ssh.connect(conn, credentials)).use { files ->
            files.mkdir(path)
            try {
                val tab = start(path)
                try {
                    tab.write("stty size; echo ready\$((40+2))\n".toByteArray())
                    assertTrue(ready.await(15, TimeUnit.SECONDS))
                    tab.resize(132, 40)
                    tab.write("pwd -P; stty size; exit 7\n".toByteArray())
                    assertTrue(exited.await(20, TimeUnit.SECONDS))
                    assertNull(error.value)
                    val lines = output.toString(Charsets.UTF_8).lines()
                    assertTrue(lines.toString(), path in lines)
                    assertTrue(lines.toString(), "24 80" in lines)
                    assertTrue(lines.toString(), "40 132" in lines)
                    assertEquals(7, code)
                } finally { tab.close() }
            } finally { files.delete(path) }
        }
    }

    @Test fun closeLiveCommandChannelAndIgnoreLateInput() {
        val tab = start("/data")
        try {
            tab.write("echo ready\$((40+2))\n".toByteArray())
            assertTrue(ready.await(15, TimeUnit.SECONDS))
            tab.close()
            tab.write("ignored".toByteArray())
            tab.resize(60, 12)
            assertTrue(exited.await(5, TimeUnit.SECONDS))
            assertNull(error.value)
        } finally { tab.close() }
    }

    @Test fun missingDirectoryReportsFailureWithoutStartingElsewhere() {
        val tab = start("/data/shell-missing-${System.nanoTime()}")
        try {
            assertTrue(exited.await(20, TimeUnit.SECONDS))
            assertNull(error.value)
            assertTrue(code!! > 0)
            assertTrue(output.toString(Charsets.UTF_8).contains("shell-missing-"))
        } finally { tab.close() }
    }

    @Test fun closeWhileWaitingForServerAuthReplyKeepsCredentials() {
        val provided = AtomicBoolean()
        val rejected = AtomicInteger()
        val requests = AtomicInteger()
        val released = AtomicBoolean()
        val reply = CountDownLatch(1)
        val disposed = CountDownLatch(1)
        val source = object : RemoteCredentials by credentials {
            // One attempt only. Delegating forAttempt would return the base and drop these overrides.
            override fun forAttempt() = this
            override fun password(c: Connection, retry: Boolean) =
                credentials.password(c, retry).also { provided.set(true) }
            override fun rejected(c: Connection, password: Boolean, privateKey: Boolean, passphrase: Boolean) {
                rejected.incrementAndGet()
            }
        }
        val ssh = SshShellTransport(conn.id, "/data", conn.fingerprint, { conn }, { source }, newSocket = { check ->
            object : TerminalSocket(check) {
                override fun getOutputStream() = object : FilterOutputStream(super.getOutputStream()) {
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        out.write(b, off, len)
                        // Count only packets that reached the wire after the password was supplied.
                        if (provided.get()) requests.incrementAndGet()
                    }
                }
                override fun getInputStream() = object : FilterInputStream(super.getInputStream()) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val n = super.read(b, off, len)
                        // The userauth service was accepted during the "none" probe, before the
                        // password. Hold the server's reply to the password request itself.
                        if (n > 0 && requests.get() >= 1 && released.compareAndSet(false, true)) {
                            reply.countDown()
                            // Only close may end the wait. Otherwise deliver the reply late, so a
                            // close that does not interrupt lets authentication complete and fails.
                            if (disposed.await(30, TimeUnit.SECONDS)) {
                                throw SocketException("Cancelled while waiting for authentication")
                            }
                        }
                        return n
                    }
                }
                override fun dispose() { super.dispose(); disposed.countDown() }
            }
        })
        val tab = SshTransport(ssh, error, MutableStateFlow(false))
        tab.start(80, 24, { _, _ -> }, { code = it; exited.countDown() })
        try {
            assertTrue(reply.await(15, TimeUnit.SECONDS))
            tab.close()
            assertTrue(exited.await(10, TimeUnit.SECONDS))
            // Authentication never completed: nothing followed the password request.
            assertEquals(1, requests.get())
            assertEquals(0, rejected.get())
            assertEquals(-1, code)
            assertNull(error.value)
        } finally { tab.close() }
    }

    @Test fun actualPasswordRejectionStillAllowsRetry() {
        val rejected = AtomicInteger()
        val source = object : RemoteCredentials by credentials {
            // One attempt only. Delegating forAttempt would return the base and drop these overrides.
            override fun forAttempt() = this
            override fun password(c: Connection, retry: Boolean) =
                if (retry) credentials.password(c, false) else "invalid-fixture-password"
            override fun rejected(c: Connection, password: Boolean, privateKey: Boolean, passphrase: Boolean) {
                if (password) rejected.incrementAndGet()
            }
        }
        Ssh.connect(conn, source).use { assertTrue(it.isAuthenticated) }
        assertEquals(1, rejected.get())
    }

    @Test fun closeInterruptsAuthenticationOnRealConnection() {
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val tab = start("/data", object : RemoteCredentials by credentials {
            // One attempt only. Delegating forAttempt would return the base and drop these overrides.
            override fun forAttempt() = this
            override fun password(c: Connection, retry: Boolean): String {
                waiting.countDown()
                release.await(30, TimeUnit.SECONDS)
                return credentials.password(c, retry)
            }
        })
        try {
            assertTrue(waiting.await(15, TimeUnit.SECONDS))
            tab.close()
            assertTrue(exited.await(5, TimeUnit.SECONDS))
            assertNull(error.value)
            assertEquals(-1, code)
            assertEquals(0, output.size())
        } finally {
            release.countDown()
            tab.close()
        }
    }
}
