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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Same opt-in fixture, pinned host and generated credentials as RemoteFixtureTest. */
class SshShellTransportFixtureTest {
    companion object {
        @BeforeClass @JvmStatic fun locate() = RemoteFixtureTest.locate()
    }

    private val conn = Connection("terminal-test", Protocol.SFTP, "fixture", "127.0.0.1", 22222,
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
        val tab = SshTransport(SshShellTransport(conn.id, path, { conn }, { source }), error)
        tab.start(80, 24, { bytes, n ->
            output.write(bytes, 0, n)
            if ("ready42" in output.toString(Charsets.UTF_8)) ready.countDown()
        }, { code = it; exited.countDown() })
        return tab
    }

    @Test fun tabStartsInQuotedDirectoryAndResizesExecPty() {
        val path = "/data/td8-${System.nanoTime()} it's \$(false)"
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
        val tab = start("/data/td8-missing-${System.nanoTime()}")
        try {
            assertTrue(exited.await(20, TimeUnit.SECONDS))
            assertNull(error.value)
            assertTrue(code!! > 0)
            assertTrue(output.toString(Charsets.UTF_8).contains("td8-missing-"))
        } finally { tab.close() }
    }

    @Test fun closeInterruptsAuthenticationOnRealConnection() {
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val tab = start("/data", object : RemoteCredentials by credentials {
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
