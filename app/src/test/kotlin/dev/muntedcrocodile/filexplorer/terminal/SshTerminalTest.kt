// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.RemoteCredentials
import dev.muntedcrocodile.filexplorer.remote.Ssh
import dev.muntedcrocodile.filexplorer.remote.SshShellTransport
import dev.muntedcrocodile.filexplorer.remote.TerminalChannel
import dev.muntedcrocodile.filexplorer.remote.TerminalSocket
import dev.muntedcrocodile.filexplorer.remote.TrustedHostKey
import kotlinx.coroutines.flow.MutableStateFlow
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Message
import net.schmizz.sshj.common.SSHPacket
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.transport.Transport
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.userauth.UserAuthException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory

class SshTerminalTest {
    @get:Rule val temp = TemporaryFolder()
    private val conn = Connection("test", Protocol.SFTP, "test", "127.0.0.1")
    private val error = MutableStateFlow<String?>(null)
    private val connected = MutableStateFlow(false)
    private val exits = mutableListOf<Int>()
    private val exited = CountDownLatch(1)
    private val entered = CountDownLatch(1)
    private val resume = CountDownLatch(1)

    private fun CountDownLatch.expect() = assertTrue(await(10, TimeUnit.SECONDS))
    private fun exit(code: Int) { exits.add(code); exited.countDown() }

    private val credentials = object : RemoteCredentials {
        override fun password(c: Connection, retry: Boolean): String {
            entered.countDown()
            resume.expect()
            return ""
        }
        override fun privateKey(c: Connection, retry: Boolean) = error("Unexpected key")
        override fun passphrase(c: Connection, retry: Boolean) = error("Unexpected passphrase")
        override fun rejected(c: Connection, password: Boolean, privateKey: Boolean, passphrase: Boolean) = Unit
        override fun trustNewHostKey(c: Connection, key: TrustedHostKey) = false
    }

    private fun transport(connect: (Connection, RemoteCredentials, SocketFactory) -> SSHClient) =
        SshTransport(SshShellTransport(conn.id, "/data", conn.fingerprint, { conn }, { credentials }, openSession = { it.startSession() }, connect = connect), error, connected)

    private class FakeClient : SSHClient() {
        var disconnected = false
        var opened = false
        var executed = false
        var released = false
        var onOpen: () -> Unit = {}
        var onExec: () -> Unit = {}
        var onResize: (Int, Int) -> Unit = { _, _ -> }
        var command: String? = null
        var stdout: InputStream = byteArrayOf().inputStream()
        val input = ByteArrayOutputStream()
        var sink: OutputStream = input
        override fun disconnect() { disconnected = true }
        override fun startSession(): Session {
            opened = true
            onOpen()
            return Proxy.newProxyInstance(javaClass.classLoader,
                arrayOf(Session::class.java, Session.Command::class.java, Session.Shell::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "allocatePTY" -> null
                    "exec", "startShell" -> {
                        executed = true
                        command = args?.firstOrNull() as? String
                        onExec()
                        proxy
                    }
                    "changeWindowDimensions" -> { onResize(args[0] as Int, args[1] as Int); null }
                    "getOutputStream" -> sink
                    "getInputStream" -> stdout
                    "getExitStatus" -> 7
                    "close" -> { released = true; null }
                    "join" -> null
                    else -> error("Unexpected ${method.name}")
                }
            } as Session
        }
    }

    /** Replies like SSHJ: a method error arrives as the cause of the auth call's exception. */
    private class SignIn(private val changeRequired: Boolean) : Ssh.PasswordAuth {
        val attempts = mutableListOf<String>()
        override val connected = true
        override val partial = false
        override val allowed = listOf("password", "keyboard-interactive")
        override fun authenticate(method: String, exchange: Ssh.PasswordExchange) {
            attempts.add(method)
            when (method) {
                "none" -> throw UserAuthException("Exhausted available authentication methods")
                "keyboard-interactive" -> return
                "password" -> {
                    val request = Ssh.passwordMethod(exchange.password())
                    val failure = if (!changeRequired) null else assertThrows(UserAuthException::class.java) {
                        request.handle(Message.USERAUTH_60, SSHPacket().putString("Password expired").putString("en"))
                    }
                    throw UserAuthException("Exhausted available authentication methods", failure)
                }
                else -> error("Unexpected method")
            }
        }
    }

    private val rejections = mutableListOf<Boolean>()
    private val saved = object : RemoteCredentials {
        override fun password(c: Connection, retry: Boolean) = "saved"
        override fun privateKey(c: Connection, retry: Boolean) = error("Unexpected key")
        override fun passphrase(c: Connection, retry: Boolean) = error("Unexpected passphrase")
        override fun rejected(c: Connection, password: Boolean, privateKey: Boolean, passphrase: Boolean) { rejections.add(password) }
        override fun trustNewHostKey(c: Connection, key: TrustedHostKey) = false
    }

    @Test fun passwordChangeStopsSignInBeforeKeyboardInteractive() {
        val auth = SignIn(changeRequired = true)
        val failure = assertThrows(FsException::class.java) { Ssh.passwordLogin(conn, saved, auth) }
        assertEquals(FsError.AUTH, failure.error)
        assertTrue(failure.message.orEmpty().contains("Password change required"))
        assertEquals(listOf("none", "password"), auth.attempts)
        assertTrue(rejections.isEmpty())
    }

    @Test fun ordinaryPasswordRejectionStillTriesKeyboardInteractive() {
        val auth = SignIn(changeRequired = false)
        Ssh.passwordLogin(conn, saved, auth)
        assertEquals(listOf("none", "password", "keyboard-interactive"), auth.attempts)
    }

    @Test fun passwordChangeRequestIsAnAuthErrorAndNeverARejectedPassword() {
        val method = Ssh.passwordMethod("")
        val changeRequest = assertThrows(UserAuthException::class.java) {
            method.handle(Message.USERAUTH_60, SSHPacket().putString("Password expired").putString("en"))
        }
        fun classify(cause: Throwable, connected: Boolean) = assertThrows(FsException::class.java) {
            Ssh.checkPasswordRejection(UserAuthException("Exhausted available authentication methods", cause), connected)
        }.error
        assertEquals(FsError.AUTH, classify(changeRequest, connected = true))
        assertEquals(FsError.DISCONNECTED, classify(changeRequest, connected = false))
        assertEquals(FsError.DISCONNECTED, classify(UserAuthException(TransportException("Lost connection")), connected = true))
        Ssh.checkPasswordRejection(UserAuthException("Exhausted available authentication methods"), connected = true)
    }

    @Test fun closeDuringConnectDisposesLateClientAndDropsPendingInput() {
        val client = FakeClient()
        val t = transport { _, _, _ -> entered.countDown(); resume.expect(); client }
        t.start(80, 24, { _, _ -> }, ::exit)
        entered.expect()
        t.write(byteArrayOf(1))
        t.close()
        t.write(byteArrayOf(2))
        t.resize(100, 33)
        t.close()
        resume.countDown()
        exited.expect()
        assertEquals(listOf(-1), exits)
        assertTrue(client.disconnected)
        assertFalse(client.opened)
        assertNull(error.value)
        // The start thread reports the exit before it could set this.
        Thread.getAllStackTraces().keys.filter { it.name == "fx-ssh-start" }.forEach { it.join(10000) }
        assertFalse(connected.value)
    }

    @Test fun closeAbortsStalledServerBanner() {
        ServerSocket(0, 1, InetAddress.getByName(conn.host)).use { server ->
            server.soTimeout = 15000
            val t = transport { c, source, sockets -> Ssh.connect(c.copy(port = server.localPort), source, sockets) }
            t.start(80, 24, { _, _ -> }, ::exit)
            server.accept().use { peer ->
                peer.soTimeout = 5000
                t.close()
                exited.expect()
                assertEquals(listOf(-1), exits)
                assertTrue(peer.getInputStream().readBytes().size < 1024)
            }
        }
    }

    @Test fun closeInterruptsCredentialWait() {
        val t = transport { c, source, _ -> source.password(c, false); error("Authentication continued") }
        t.start(80, 24, { _, _ -> }, ::exit)
        entered.expect()
        t.close()
        exited.expect()
        assertEquals(listOf(-1), exits)
        assertNull(error.value)
    }

    @Test fun closeDuringSessionOpenNeverExecutes() {
        val client = FakeClient()
        client.onOpen = { entered.countDown(); resume.expect() }
        val t = transport { _, _, _ -> client }
        t.start(80, 24, { _, _ -> }, ::exit)
        entered.expect()
        t.close()
        resume.countDown()
        exited.expect()
        assertTrue(client.disconnected && client.released)
        assertFalse(client.executed)
        assertEquals(listOf(-1), exits)
    }

    @Test fun closeDuringExecDisposesLateChannel() {
        val client = FakeClient()
        client.onExec = { entered.countDown(); resume.expect() }
        val t = transport { _, _, _ -> client }
        t.start(80, 24, { _, _ -> }, ::exit)
        entered.expect()
        t.close()
        resume.countDown()
        exited.expect()
        assertTrue(client.disconnected && client.released)
        assertEquals(listOf(-1), exits)
    }

    @Test fun startupFailureAndLateSubmissions() {
        val t = transport { _, _, _ -> error("offline") }
        t.start(80, 24, { _, _ -> }, ::exit)
        exited.expect()
        t.write(ByteArray(300000))
        t.resize(90, 40)
        t.close()
        assertEquals(listOf(-1), exits)
        assertEquals("Could not finish this with \"SSH terminal\". Try again.", error.value)
        assertFalse(connected.value)
    }

    @Test fun invalidSavedSettingsKeepTheirAdvice() {
        val old = conn.copy(username = "fixture", tmuxSession = "a:b")
        val ssh = SshShellTransport(old.id, "/data", old.fingerprint, { old }, { credentials },
            connect = { _, _, _ -> error("Unexpected connection") })
        SshTransport(ssh, error, connected).start(80, 24, { _, _ -> }, ::exit)
        exited.expect()
        assertTrue(error.value!!.contains("tmux session name"))
    }

    @Test fun connectedOnlyOnceTheServerStartedTheShell() {
        val client = FakeClient()
        val opening = CountDownLatch(1)
        client.onExec = { opening.countDown(); resume.expect() }
        client.stdout = object : InputStream() {
            var sent = false
            override fun read(): Int = if (sent) -1 else 'Z'.code.also { sent = true }
        }
        var atOutput = false
        val t = transport { _, _, _ -> client }
        t.start(80, 24, { _, _ -> atOutput = connected.value }, ::exit)
        opening.expect()
        assertFalse(connected.value)
        resume.countDown()
        exited.expect()
        assertTrue(atOutput)
        assertTrue(connected.value)
    }

    @Test fun statusSeparatesConnectingFailingAndDisconnecting() {
        assertEquals("Connecting to me@host…", sshStatus("me@host", connected = false, exit = null))
        assertNull(sshStatus("me@host", connected = true, exit = null))
        assertEquals("Could not connect", sshStatus("me@host", connected = false, exit = -1))
        assertEquals("Disconnected", sshStatus("me@host", connected = true, exit = -1))
        assertEquals("Remote shell exited with status 7", sshStatus("me@host", connected = true, exit = 7))
    }

    @Test fun boundedInputRejectsWholeSubmissionBeforeLoginAndIgnoresLateWrites() {
        val t = transport { _, _, _ -> entered.countDown(); resume.expect(); FakeClient() }
        t.start(80, 24, { _, _ -> }, ::exit)
        entered.expect()
        t.write(ByteArray(256 * 1024))
        assertNull(error.value)
        t.write(byteArrayOf(1))
        assertTrue(error.value!!.contains("discarded"))
        t.close()
        error.value = null
        t.write(ByteArray(300000))
        assertNull(error.value)
        resume.countDown()
        exited.expect()
    }

    @Test fun tmuxExecResizesTheAllocatedPtyAndCoalescesPendingSizes() {
        val client = FakeClient()
        val windows = mutableListOf<Pair<Int, Int>>()
        client.onResize = { cols, rows -> windows.add(cols to rows); entered.countDown() }
        client.stdout = object : InputStream() {
            override fun read(): Int { entered.expect(); return -1 }
        }
        val shell = SshShellTransport(conn.id, "/data", conn.fingerprint, { conn.copy(tmuxSession = "work") }, { credentials }, openSession = { it.startSession() }) { _, _, _ -> client }
        val t = SshTransport(shell, error, connected)
        t.resize(90, 25)
        t.resize(100, 30)
        t.start(80, 24, { _, _ -> }, ::exit)
        exited.expect()
        assertEquals(SshShellTransport.command(conn.copy(tmuxSession = "work"), "/data"), client.command)
        assertEquals(listOf(100 to 30), windows)
        assertEquals(listOf(7), exits)
    }

    @Test fun blockedWriterIsInterruptedAndJoinedBeforeExit() {
        val client = FakeClient()
        val stopped = CountDownLatch(1)
        client.sink = object : OutputStream() {
            override fun write(b: Int) {
                entered.countDown()
                try {
                    CountDownLatch(1).expect()
                } finally {
                    stopped.countDown()
                }
            }
        }
        client.stdout = object : InputStream() {
            override fun read(): Int { resume.expect(); return -1 }
        }
        val t = transport { _, _, _ -> client }
        t.start(80, 24, { _, _ -> }, ::exit)
        t.write(byteArrayOf(1))
        entered.expect()
        t.write(ByteArray(256 * 1024))
        t.write(byteArrayOf(2))
        assertTrue(error.value!!.contains("discarded"))
        resume.countDown()
        exited.expect()
        assertEquals(0L, stopped.count)
        assertEquals(listOf(7), exits)
    }

    @Test fun sshPacketsKeepExactOrderUntilNaturalExit() {
        val client = FakeClient()
        val channel = TerminalChannel(client)
        channel.handle(Message.CHANNEL_DATA, SSHPacket().putString("A\u001b["))
        channel.handle(Message.CHANNEL_EXTENDED_DATA, SSHPacket().putUInt32(1).putString("31mB"))
        channel.handle(Message.CHANNEL_DATA, SSHPacket().putString("C"))
        channel.handle(Message.CHANNEL_EXTENDED_DATA, SSHPacket().putUInt32(1).putString("D"))
        channel.handle(Message.CHANNEL_EOF, SSHPacket())
        client.stdout = channel.inputStream
        val events = StringBuilder()
        val t = transport { _, _, _ -> client }
        t.start(80, 24, { data, n -> events.append(String(data, 0, n)) }, { events.append("exit"); exit(it) })
        exited.expect()
        assertEquals("A\u001b[31mBCDexit", events.toString())
        assertEquals(listOf(7), exits)
        assertTrue(client.released && client.disconnected)
        t.write(ByteArray(300000))
        t.resize(50, 30)
        assertNull(error.value)
        assertEquals(0, client.input.size())
    }

    @Test fun failedInputStillDeliversBufferedOutputAndOverridesSuccessfulStatus() {
        val client = FakeClient()
        client.sink = object : OutputStream() {
            override fun write(b: Int) { entered.countDown(); throw IOException("write failed") }
        }
        val disposed = CountDownLatch(1)
        val ssh = SshShellTransport(conn.id, "/data", conn.fingerprint, { conn }, { credentials }, newSocket = { check ->
            object : TerminalSocket(check) {
                override fun dispose() { super.dispose(); disposed.countDown() }
            }
        }, openSession = { it.startSession() }) { _, _, sockets -> sockets.createSocket(); client }
        client.stdout = object : InputStream() {
            var sent = false
            override fun read(): Int {
                entered.expect()
                disposed.expect()
                if (sent) return -1
                sent = true
                return 'Z'.code
            }
        }
        val data = ByteArrayOutputStream()
        val t = SshTransport(ssh, error, connected)
        t.start(80, 24, { bytes, n -> data.write(bytes, 0, n) }, ::exit)
        t.write(byteArrayOf(1))
        exited.expect()
        assertEquals("Z", data.toString())
        assertEquals(listOf(-1), exits)
        assertTrue(error.value!!.contains("send"))
    }

    @Test fun failedWindowAdjustmentDrainsTheCurrentReadAndRemainingSshjPacketsBeforeExit() {
        val client = FakeClient()
        val disposed = CountDownLatch(1)
        val adjustments = AtomicInteger()
        val expected = ByteArray(64 * 1024) { (it xor (it shr 14)).toByte() }
        client.connection.windowSize = expected.size.toLong()
        val channel = TerminalChannel(client, object : Transport by client.transport {
            override fun write(packet: SSHPacket): Long {
                assertEquals(Message.CHANNEL_WINDOW_ADJUST, packet.readMessageID())
                adjustments.incrementAndGet()
                entered.countDown()
                disposed.expect()
                throw TransportException("Socket closed during window adjustment")
            }
        })
        // Exhaust the real receive window. The first 16 KiB read must send an adjustment.
        val chunk = 16 * 1024
        for (offset in expected.indices step chunk) {
            channel.handle(Message.CHANNEL_DATA, SSHPacket().putString(expected, offset, chunk))
        }
        assertEquals(0L, channel.localWinSize)
        client.stdout = channel.inputStream
        client.sink = object : OutputStream() {
            override fun write(b: Int) { throw IOException("write failed") }
        }
        val ssh = SshShellTransport(conn.id, "/data", conn.fingerprint, { conn }, { credentials }, newSocket = { check ->
            object : TerminalSocket(check) {
                override fun dispose() { super.dispose(); disposed.countDown() }
            }
        }, openSession = { it.startSession() }) { _, _, sockets -> sockets.createSocket(); client }
        val data = ByteArrayOutputStream()
        var sizeAtExit = -1
        val tab = SshTransport(ssh, error, connected)
        tab.start(80, 24, { bytes, n -> data.write(bytes, 0, n) }, {
            sizeAtExit = data.size()
            exit(it)
        })
        try {
            entered.expect()
            tab.write(byteArrayOf(1))
            exited.expect()
            assertEquals(1, adjustments.get())
            assertEquals(expected.size, sizeAtExit)
            assertArrayEquals(expected, data.toByteArray())
            assertEquals(listOf(-1), exits)
            assertTrue(error.value!!.contains("send"))
        } finally { tab.close() }
    }

    @Test fun closeBeforeExecPacketBlocksSendAndWaitsForSingleDisposalAcrossRetry() {
        val count = AtomicInteger()
        val client = FakeClient()
        val disposing = CountDownLatch(1)
        val finishClose = CountDownLatch(1)
        val attempted = CountDownLatch(1)
        ServerSocket(0, 1, InetAddress.getByName(conn.host)).use { server ->
            server.soTimeout = 5000
            val ssh = SshShellTransport(conn.id, "/data", conn.fingerprint, { conn.copy(tmuxSession = "work") }, { credentials },
                newSocket = { check ->
                    object : TerminalSocket(check) {
                        override fun dispose() {
                            if (count.incrementAndGet() == 2) {
                                disposing.countDown()
                                finishClose.expect()
                            }
                            super.dispose()
                        }
                    }
                }, openSession = { it.startSession() },
            ) { _, _, sockets ->
                sockets.createSocket().apply { close(); close() }
                val active = sockets.createSocket()
                active.connect(InetSocketAddress(conn.host, server.localPort))
                val wire = active.getOutputStream()
                client.onExec = {
                    entered.countDown()
                    resume.expect()
                    try { wire.write(1) } finally { attempted.countDown() }
                }
                client
            }
            val t = SshTransport(ssh, error, connected)
            t.start(80, 24, { _, _ -> }, ::exit)
            server.accept().use { peer ->
                peer.soTimeout = 5000
                entered.expect()
                t.close()
                t.close()
                disposing.expect()
                resume.countDown()
                attempted.expect()
                assertFalse(exited.await(100, TimeUnit.MILLISECONDS))
                finishClose.countDown()
                exited.expect()
                assertEquals(-1, peer.getInputStream().read())
                assertEquals(2, count.get())
                assertEquals(listOf(-1), exits)
            }
        }
    }

    @Test fun bracketedPasteUsesOneQueueAdmission() {
        val client = FakeClient()
        val paste = "\u001b[200~text\u001b[201~".toByteArray()
        val prefix = ByteArray(256 * 1024 - paste.size - 6)
        val t = transport { _, _, _ -> entered.countDown(); resume.expect(); client }
        val complete = CountDownLatch(1)
        client.sink = object : OutputStream() {
            override fun write(b: Int) = client.input.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) {
                client.input.write(b, off, len)
                if (b.contentEquals(paste)) complete.countDown()
            }
        }
        client.stdout = object : InputStream() {
            override fun read(): Int { complete.expect(); return -1 }
        }
        t.start(80, 24, { _, _ -> }, ::exit)
        entered.expect()
        t.write(prefix)
        t.write(paste)
        assertNull(error.value)
        t.write(paste)
        assertTrue(error.value!!.contains("discarded"))
        resume.countDown()
        exited.expect()
        assertTrue((prefix + paste).contentEquals(client.input.toByteArray()))
    }

    @Test fun launchPreservesDottedTmuxNamesAcceptedByTheEditor() {
        val profile = conn.copy(username = "fixture")
        for (name in listOf("work.prod", "a..b", ".-a_1.", "雪.prod")) {
            val dotted = profile.copy(tmuxSession = name)
            assertTrue(dotted.validate().isEmpty())
            val mapped = name.replace('.', '_')
            for (dir in listOf(null, "/data")) {
                val command = SshShellTransport.command(dotted, dir)!!
                assertEquals(SshShellTransport.command(profile.copy(tmuxSession = mapped), dir), command)
                assertTrue(command.endsWith(" '$mapped'"))
            }
        }
    }

    @Test fun invalidStoredTmuxNamesFailBeforeConnection() {
        for (name in listOf("a:b", "#{user}", "#(false)", " ", "a\nb", "a'b", "a/b", "x\u0000")) {
            val profile = conn.copy(username = "fixture", tmuxSession = name)
            assertTrue(profile.validate().isNotEmpty())
            assertThrows(IllegalArgumentException::class.java) {
                SshShellTransport.command(profile, "/data")
            }
        }
    }

    @Test fun loginShellRoundTripsHostileDirectoriesAndFailsClosed() {
        val root = temp.root
        val probe = File(root, "probe").apply {
            writeText("#!/bin/sh\npwd -P\n")
            check(setExecutable(true))
        }
        File(root, "tmux").apply {
            writeText("#!/bin/sh\n[ \"\$#\" = 4 ] && [ \"\$*\" = 'new-session -A -s work' ] && pwd -P\n")
            check(setExecutable(true))
        }
        fun execute(args: List<String>, input: ByteArray = byteArrayOf()): Pair<Int, ByteArray> {
            val process = ProcessBuilder(args).directory(root).redirectErrorStream(true).apply {
                environment()["SHELL"] = probe.absolutePath
                environment()["PATH"] = "${root.absolutePath}:/bin:/usr/bin"
                environment()["CDPATH"] = "/"
            }.start()
            try {
                process.outputStream.use { it.write(input) }
                assertTrue(process.waitFor(5, TimeUnit.SECONDS))
                return process.exitValue() to process.inputStream.use { it.readBytes() }
            } finally {
                if (process.isAlive) process.destroyForcibly()
                process.waitFor()
            }
        }
        fun run(path: String, tmux: String, login: String = "/bin/sh"): Pair<Int, ByteArray> {
            val cmd = SshShellTransport.command(conn.copy(tmuxSession = tmux), path)!!
            return execute(when (login) {
                "/usr/bin/fish" -> listOf(login, "--no-config", "-c", cmd)
                "/bin/sh" -> listOf(login, "-c", cmd)
                else -> listOf(login, "-f", "-c", cmd)
            })
        }
        val tricky = "x\\' \" \$(false) !雪\n"
        val names = listOf("-", "-P", "--", " ", "quote' and \"", "a\nb\n", "雪", "a; false", "\$(false)", "`false`", "*?[]", "\\", "#{foo}", tricky)
        // File and ProcessBuilder arguments use the JVM's native filename encoding, which
        // can be ASCII under LC_ALL=C. Send the actual UTF-8 names over stdin both ways.
        val paths = names.joinToString("") { "./$it\u0000" }.toByteArray(Charsets.UTF_8)
        fun directories(action: String) {
            val (status, output) = execute(listOf("xargs", "-0", action), paths)
            assertEquals(output.decodeToString(), 0, status)
        }
        fun checkFolder(name: String, path: String, tmux: String, login: String = "/bin/sh") {
            val (status, output) = run(path, tmux, login)
            assertEquals(output.decodeToString(), 0, status)
            val expected = "${root.canonicalPath}/$name\n".toByteArray(Charsets.UTF_8)
            assertArrayEquals("$login $path", expected, output)
        }
        directories("mkdir")
        try {
            for (name in names) {
                for (tmux in listOf("", "work")) {
                    checkFolder(name, name, tmux)
                    checkFolder(name, "${root.absolutePath}/$name", tmux)
                }
            }
            val shells = listOfNotNull("/usr/bin/fish", "/bin/csh", "/usr/bin/tcsh", System.getenv("FILEXPLORER_TEST_TCSH"))
            for (login in shells.filter { File(it).canExecute() }) {
                checkFolder(tricky, tricky, "work", login)
            }
        } finally {
            directories("rmdir")
        }
        for (tmux in listOf("", "work")) {
            val (status, output) = run("missing", tmux)
            assertTrue(status != 0 && output.decodeToString().isNotBlank())
        }
        assertThrows(IllegalArgumentException::class.java) { SshShellTransport.command(conn, "/bad\u0000") }
    }
}
