// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.ops.TransferJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Runs against the real servers in test-fixtures/protocols (./fixture.sh init && ./fixture.sh up).
 * Opt-in: set FILEXPLORER_REMOTE_FIXTURES=1 (or to the fixture's .state directory).
 */
class RemoteFixtureTest {
    private class FixedCredentials(
        private val password: String?,
        private val key: String? = null,
        private val passphrase: String? = null,
        private val expectedFingerprint: String? = null,
    ) : RemoteCredentials {
        val rejectedPasswords = mutableListOf<Boolean>()
        var trusted: TrustedHostKey? = null
        override fun password(c: Connection, retry: Boolean): String {
            if (retry) throw FsException(FsError.AUTH, "test: no retry")
            return password ?: throw FsException(FsError.AUTH, "test: no password")
        }
        override fun privateKey(c: Connection, retry: Boolean) = key ?: throw FsException(FsError.AUTH, "test: no key")
        override fun passphrase(c: Connection, retry: Boolean): String {
            if (retry) throw FsException(FsError.AUTH, "test: passphrase rejected")
            return passphrase ?: throw FsException(FsError.AUTH, "test: no passphrase")
        }
        override fun rejected(c: Connection, password: Boolean, privateKey: Boolean, passphrase: Boolean) { rejectedPasswords += password }
        override fun trustNewHostKey(c: Connection, key: TrustedHostKey): Boolean {
            trusted = key
            return key.fingerprint == expectedFingerprint
        }
    }

    companion object {
        private lateinit var state: File

        @BeforeClass @JvmStatic fun locate() {
            val env = System.getenv("FILEXPLORER_REMOTE_FIXTURES")
            assumeTrue("Set FILEXPLORER_REMOTE_FIXTURES=1 to run fixture tests", !env.isNullOrBlank())
            state = if (env == "1") File("../test-fixtures/protocols/.state").absoluteFile else File(env!!)
            assumeTrue("Fixture state missing at $state", File(state, "initialized").isFile)
        }

        fun secret(name: String) = File(state, "secrets/$name").readText().trim()

        fun fingerprintOf(pubFile: String): String {
            val blob = Base64.getDecoder().decode(File(state, "trust/$pubFile").readText().trim().split(" ")[1])
            return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(blob))
        }
    }

    private val sshHost get() = TrustedHostKey("ssh-ed25519", fingerprintOf("ssh-host.pub"))

    private fun sftpConn(port: Int = 22222, user: String = "fixture", key: TrustedHostKey? = sshHost, auth: SftpAuth = SftpAuth.PASSWORD) =
        Connection(id = "sftp-$port-$user", protocol = Protocol.SFTP, label = "Fixture", host = "127.0.0.1", port = port,
            username = user, sftpAuth = auth, hostKey = key)

    private fun smbConn(encrypt: Boolean = true) = Connection(id = "smb", protocol = Protocol.SMB, label = "SMB", host = "127.0.0.1", port = 24445,
        username = "fixture", share = "files", domain = "FIXTURE", smbRequireSigning = true, smbRequireEncryption = encrypt)

    private fun davConn(ca: Boolean = true) = Connection(id = "dav", protocol = Protocol.WEBDAV, label = "DAV", host = "localhost", port = 24443,
        username = "fixture", basePath = "/", caCertificatePem = if (ca) File(state, "trust/ca.crt").readText() else "")

    private fun pool(conn: Connection, creds: RemoteCredentials) = SessionPool({ if (it == conn.id) conn else null }, creds)

    private fun read(s: java.io.InputStream) = s.use { it.readBytes() }

    /** Exercises list/read/write/rename/delete through the session for any protocol. */
    private fun exercise(s: ProtocolSession, root: String, unixy: Boolean) {
        val listing = s.list(root)
        val hello = listing.firstOrNull { it.name == "hello.txt" }
        assertNotNull("hello.txt listed in $root: ${listing.map { it.name }}", hello)
        assertEquals(EntryType.FILE, hello!!.type)
        assertEquals("FileXplorer protocol fixture v1\n".length.toLong(), hello.size)
        assertNotNull(hello.modified)
        assertTrue(listing.any { it.name == "space dir" && it.type == EntryType.DIRECTORY })
        val uni = s.list(RemotePaths.join(root, "space dir")).single()
        assertEquals("café 雪 🦎.txt", uni.name)
        assertEquals("Unicode: café 雪 🦎\n", String(read(s.openInput(uni.path, 0))))

        val base = RemotePaths.join(root, "fx-test-${System.nanoTime()}")
        s.mkdir(base)
        try {
            assertEquals(EntryType.DIRECTORY, s.stat(base).type)
            val f = RemotePaths.join(base, "data.bin")
            val bytes = ByteArray(3 * 1024 * 1024 + 17) { (it * 31 + 7).toByte() }
            s.openOutput(f, append = false).use { it.write(bytes, 0, 1000); it.write(bytes, 1000, bytes.size - 1000) }
            assertEquals(bytes.size.toLong(), s.stat(f).size)
            assertArrayEquals(bytes, read(s.openInput(f, 0)))
            val off = 2_500_001L
            assertArrayEquals(bytes.copyOfRange(off.toInt(), bytes.size), read(s.openInput(f, off)))

            // Create-new refuses to replace.
            val empty = RemotePaths.join(base, "empty.txt")
            s.createFile(empty)
            assertEquals(0L, s.stat(empty).size)
            expect(FsError.EXISTS) { s.createFile(empty) }

            // Rename refuses to replace; then succeeds to a free name.
            expect(FsError.EXISTS) { s.rename(f, empty) }
            val moved = RemotePaths.join(base, "renamed.bin")
            s.rename(f, moved)
            expect(FsError.NOT_FOUND) { s.stat(f) }
            assertEquals(bytes.size.toLong(), s.stat(moved).size)

            // Move into a subfolder.
            val sub = RemotePaths.join(base, "sub")
            s.mkdir(sub)
            expect(FsError.EXISTS) { s.mkdir(sub) }
            s.rename(moved, RemotePaths.join(sub, "moved.bin"))
            assertEquals(listOf("moved.bin"), s.list(sub).map { it.name })

            // Replace contents.
            s.replaceContents(empty) { it.write("replaced\n".toByteArray()) }
            assertEquals("replaced\n", String(read(s.openInput(empty, 0))))

            // Non-recursive delete.
            expect(FsError.NOT_EMPTY) { s.delete(sub) }
            s.delete(RemotePaths.join(sub, "moved.bin"))
            s.delete(sub)
            expect(FsError.NOT_FOUND) { s.stat(sub) }
            expect(FsError.NOT_FOUND) { s.list(RemotePaths.join(base, "nope")) }

            if (unixy) Unit
        } finally {
            runCatching { s.list(base).forEach { e -> runCatching { s.delete(e.path) } } }
            runCatching { s.delete(base) }
        }
    }

    private fun expect(err: FsError, block: () -> Unit) {
        try {
            block()
            fail("Expected $err")
        } catch (e: FsException) {
            assertEquals("${e.message}", err, e.error)
        }
    }

    // ---------------- SFTP ----------------

    @Test fun sftpPasswordFullOperations() {
        val creds = FixedCredentials(secret("password"))
        val s = SftpSession(sftpConn(), Ssh.connect(sftpConn(), creds))
        s.use {
            assertEquals("/data", s.home())
            exercise(s, "/data", unixy = true)
            val link = s.list("/data").single { it.name == "link-file" }
            assertEquals(EntryType.SYMLINK, link.type)
            assertEquals("link-target.txt", link.linkTarget)
            assertEquals(EntryType.FILE, link.targetType)
            val broken = s.stat("/data/broken-link")
            assertEquals(EntryType.SYMLINK, broken.type)
            assertNull(broken.targetType)
            assertEquals(0b110_100_100, s.stat("/data/hello.txt").mode)
            assertNotNull(s.stat("/data/hello.txt").uid)

            val base = "/data/fx-unix-${System.nanoTime()}"
            s.mkdir(base)
            try {
                val f = "$base/f.txt"
                s.openOutput(f, false).use { it.write("abc".toByteArray()) }
                s.openOutput(f, append = true).use { it.write("def".toByteArray()) }
                assertEquals("abcdef", String(read(s.openInput(f, 0))))
                s.setMode(f, "640".toInt(8))
                assertEquals("640".toInt(8), s.stat(f).mode)
                assertTrue(s.setModified(f, 1_600_000_000_000L))
                assertEquals(1_600_000_000_000L, s.stat(f).modified)
                val st = s.stat(f)
                s.setOwner(f, st.uid, st.gid) // numeric chown to self succeeds
                s.symlink("$base/l", "f.txt")
                val l = s.stat("$base/l")
                assertEquals(EntryType.SYMLINK, l.type)
                assertEquals("f.txt", l.linkTarget)
                assertEquals(EntryType.FILE, l.targetType)
                assertTrue("OpenSSH offers hardlink@openssh.com", s.hardlinkSupported)
                s.hardlink(f, "$base/h")
                assertEquals(2L, s.list(base).count { it.name == "f.txt" || it.name == "h" }.toLong())
                assertEquals("abcdef", String(read(s.openInput("$base/h", 0))))
                assertTrue(s.posixRenameSupported)
                assertTrue("atomic replace", s.replaceContents(f) { it.write("new".toByteArray()) })
                assertEquals("640".toInt(8), s.stat(f).mode) // mode preserved across replacement
                assertEquals("new", String(read(s.openInput(f, 0))))
                assertTrue(s.list(base).none { it.name.endsWith(".tmp") })
                expect(FsError.IS_DIRECTORY) { s.openInput(base, 0) }
                s.capabilities().let { assertTrue(it.chmod && it.symlink && it.hardlink && it.atomicReplace) }
            } finally {
                listOf("$base/l", "$base/h", "$base/f.txt").forEach { runCatching { s.delete(it) } }
                runCatching { s.delete(base) }
            }
        }
    }

    /** Closing throws unless the real server accepts fsync@openssh.com on the handle sent by the session. */
    @Test fun sftpFlushIsAcceptedOnEveryWritePath() {
        val s = SftpSession(sftpConn(), Ssh.connect(sftpConn(), FixedCredentials(secret("password"))))
        s.use {
            assertTrue("OpenSSH offers fsync@openssh.com", s.fsyncSupported)
            assertFalse(s.capabilities().unflushedWrites)
            val base = "/data/fx-flush-${System.nanoTime()}"
            s.mkdir(base)
            try {
                val bytes = ByteArray(1024 * 1024 + 5) { (it * 13).toByte() }
                s.openOutput("$base/new", append = false).use { it.write(bytes) }
                assertArrayEquals(bytes, read(s.openInput("$base/new", 0)))
                s.openOutput("$base/new", append = true).use { it.write(1) }
                assertEquals(bytes.size + 1L, s.stat("$base/new").size)
                s.createFile("$base/stage")
                s.openStage(s.stat("$base/stage")).use { it.write(bytes) }
                assertArrayEquals(bytes, read(s.openInput("$base/stage", 0)))
                s.replaceContents("$base/stage") { }
                assertEquals(0L, s.stat("$base/stage").size)
            } finally {
                listOf("$base/new", "$base/stage").forEach { runCatching { s.delete(it) } }
                runCatching { s.delete(base) }
            }
        }
    }

    @Test fun sftpEncryptedKeyAndWrongPassphrase() {
        val key = File(state, "secrets/client_key_encrypted").readText()
        val conn = sftpConn(auth = SftpAuth.KEY)
        Ssh.connect(conn, FixedCredentials(null, key, secret("key-passphrase"))).use { c ->
            assertTrue(c.isAuthenticated)
            SftpSession(conn, c).use { assertTrue(it.list("/data").isNotEmpty()) }
        }
        try {
            Ssh.connect(conn, FixedCredentials(null, key, "wrong-passphrase")); fail()
        } catch (e: FsException) { assertEquals(FsError.AUTH, e.error) }
        // Unencrypted key: no passphrase is requested.
        Ssh.connect(conn, FixedCredentials(null, File(state, "secrets/client_key").readText(), null)).use { assertTrue(it.isAuthenticated) }
    }

    @Test fun sftpWrongPasswordIsAuthError() {
        val creds = FixedCredentials("deliberately-wrong")
        try { Ssh.connect(sftpConn(), creds); fail() } catch (e: FsException) { assertEquals(FsError.AUTH, e.error) }
        assertEquals(listOf(true), creds.rejectedPasswords)
    }

    @Test fun hostKeyUnknownChangedAndDeclined() {
        // Unknown key: the user is asked and shown the real algorithm + fingerprint.
        val creds = FixedCredentials(secret("password"), expectedFingerprint = sshHost.fingerprint)
        Ssh.connect(sftpConn(key = null), creds).use { assertTrue(it.isAuthenticated) }
        assertEquals(sshHost, creds.trusted)
        // Declined: no connection.
        val decline = FixedCredentials(secret("password"), expectedFingerprint = "nope")
        try { Ssh.connect(sftpConn(key = null), decline); fail() } catch (e: FsException) {
            assertEquals(FsError.AUTH, e.error); assertTrue(e.message!!.contains("did not trust"))
        }
        // Changed key: hard refusal, never asks.
        val changed = FixedCredentials(secret("password"), expectedFingerprint = sshHost.fingerprint)
        try { Ssh.connect(sftpConn(key = TrustedHostKey("ssh-ed25519", "SHA256:AAAA")), changed); fail() } catch (e: FsException) {
            assertEquals(FsError.AUTH, e.error); assertTrue(e.message!!.contains("identity has changed"))
        }
        assertNull(changed.trusted)
        // The SFTP-only server has a different key: the ssh server's trusted key must not match it.
        try { Ssh.connect(sftpConn(port = 22223), FixedCredentials(secret("password"))); fail() } catch (e: FsException) {
            assertTrue(e.message!!.contains("identity has changed"))
        }
    }

    @Test fun unreachableServerIsDisconnected() {
        try { Ssh.connect(sftpConn(port = 1), FixedCredentials("x")); fail() } catch (e: FsException) { assertEquals(FsError.DISCONNECTED, e.error) }
    }

    @Test fun sftpOnlyServerFilesWorkButTerminalRefused() {
        val conn = sftpConn(port = 22223, key = TrustedHostKey("ssh-ed25519", fingerprintOf("sftp-only-host.pub")))
        val creds = FixedCredentials(secret("password"))
        SftpSession(conn, Ssh.connect(conn, creds)).use { s ->
            assertEquals("/data", s.home())
            exercise(s, "/data", unixy = true)
            assertFalse(Remote.probeShell(s.client).first)
        }
        val t = SshShellTransport(conn.id, null, conn.fingerprint, { conn }, { creds })
        try { t.start(80, 24, { _, _ -> }, {}); fail() } catch (e: FsException) { assertEquals(FsError.UNSUPPORTED, e.error) }
    }

    @Test fun ptyDeniedAccountRefusesTerminal() {
        val conn = sftpConn(user = "nopty")
        val t = SshShellTransport(conn.id, null, conn.fingerprint, { conn }, { FixedCredentials(secret("password")) })
        try { t.start(80, 24, { _, _ -> }, {}); fail() } catch (e: FsException) {
            assertEquals(FsError.UNSUPPORTED, e.error); assertTrue(e.message!!.contains("terminal"))
        }
    }

    private class Term {
        val out = ByteArrayOutputStream()
        val exit = CountDownLatch(1)
        @Volatile var code: Int? = null
        fun onOutput(b: ByteArray, n: Int) = synchronized(out) { out.write(b, 0, n) }
        fun onExit(c: Int) { code = c; exit.countDown() }
        fun text() = synchronized(out) { out.toString(Charsets.UTF_8) }
        fun await(marker: String, ms: Long = 15_000): String {
            val end = System.currentTimeMillis() + ms
            while (System.currentTimeMillis() < end) { if (text().contains(marker)) return text(); Thread.sleep(50) }
            fail("Timed out waiting for '$marker'. Output so far:\n${text()}")
            error("unreachable")
        }
    }

    @Test fun sshShellRealPtyResizeAndExit() {
        val conn = sftpConn()
        val creds = FixedCredentials(secret("password"))
        SftpSession(conn, Ssh.connect(conn, creds)).use { assertTrue(Remote.probeShell(it.client).first) }
        val term = Term()
        val t = SshShellTransport(conn.id, null, conn.fingerprint, { conn }, { creds })
        t.start(80, 24, term::onOutput, term::onExit)
        try {
            t.write("tty; echo TERM=\$TERM; stty size; echo M\$((40+2))K\n".toByteArray())
            val text = term.await("M42K")
            assertTrue(text, text.contains("/dev/pts/"))
            assertTrue(text, text.contains("TERM=xterm-256color"))
            assertTrue(text, text.contains("24 80"))
            t.resize(132, 40)
            Thread.sleep(300)
            t.write("stty size; echo R\$((1+1))R\n".toByteArray())
            assertTrue(term.await("R2R").contains("40 132"))
            // Interactive state persists across writes (one shell, not one command per request).
            t.write("FXVAR=persisted\n".toByteArray())
            t.write("echo V=\$FXVAR\n".toByteArray())
            term.await("V=persisted")
            t.write("exit 7\n".toByteArray())
            assertTrue(term.exit.await(10, TimeUnit.SECONDS))
            assertEquals(7, term.code)
        } finally { t.close() }
    }

    @Test fun sshShellStartFolderAndTmuxCommand() {
        val conn = sftpConn()
        val creds = FixedCredentials(secret("password"))
        val term = Term()
        val t = SshShellTransport(conn.id, "/data/space dir", conn.fingerprint, { conn }, { creds })
        t.start(80, 24, term::onOutput, term::onExit)
        try {
            t.write("pwd; echo D\$((2+3))D\n".toByteArray())
            assertTrue(term.await("D5D").contains("/data/space dir"))
            t.write("exit\n".toByteArray())
            assertTrue(term.exit.await(10, TimeUnit.SECONDS))
        } finally { t.close() }
        // tmux is not installed in the fixture: the PTY command runs and reports that honestly.
        val tm = Term()
        val t2 = SshShellTransport(conn.id, null, conn.fingerprint, { conn.copy(tmuxSession = "fx") }, { creds })
        t2.start(80, 24, tm::onOutput, tm::onExit)
        try {
            assertTrue(tm.exit.await(10, TimeUnit.SECONDS))
            assertEquals(127, tm.code)
            assertTrue(tm.text(), tm.text().contains("tmux"))
        } finally { t2.close() }
    }

    @Test fun terminalCloseDismissesSetupPromptsAndRejectsLateAnswers() = runBlocking {
        for (trust in listOf(true, false)) {
            val dir = java.nio.file.Files.createTempDirectory("fx-term-close").toFile()
            val s = ConnectionStore(dir, dir, null)
            val c = sftpConn(key = if (trust) null else sshHost)
            s.save(c)
            val closing = CountDownLatch(1)
            val answered = CountDownLatch(1)
            val t = SshShellTransport(c.id, null, c.fingerprint, s::get, credentials = {
                // Pause close before the prompt's own cancellation callback. The real
                // answer can win the future while the terminal is being torn down.
                checkNotNull(RemoteCancellation.current).onCancel {
                    closing.countDown()
                    answered.await(5, TimeUnit.SECONDS)
                }
                InteractiveCredentials(s)
            })
            try {
                val exits = java.util.concurrent.CopyOnWriteArrayList<Int>()
                val worker = async(Dispatchers.IO) { runCatching { t.start(80, 24, { _, _ -> }, { exits += it }) } }
                val prompt = withTimeout(15000) { RemotePrompts.pending.first { it.isNotEmpty() }.single() }
                assertEquals(trust, prompt is RemotePrompt.TrustHostKey)
                val closer = async(Dispatchers.IO) { t.close() }
                try {
                    assertTrue(closing.await(5, TimeUnit.SECONDS))
                    RemotePrompts.answer(prompt.id, if (trust) PromptAnswer.Accept else PromptAnswer.Text("late", true))
                } finally {
                    answered.countDown()
                }
                withTimeout(5000) {
                    closer.await()
                    // A closed terminal reports one exit and never completes setup.
                    assertTrue(worker.await().isSuccess)
                    assertEquals(listOf(-1), exits.toList())
                    RemotePrompts.pending.first { it.isEmpty() }
                }
                assertEquals(c.hostKey, s.get(c.id)?.hostKey)
                assertTrue(s.secrets(c.id).isEmpty)
            } finally {
                t.close()
                dir.deleteRecursively()
            }
        }
    }

    @Test fun cancellingUnknownHostDuringRealHandshakeDismissesVerifierPrompt() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("fx-fixture-trust").toFile()
        val store = ConnectionStore(dir, dir, null)
        val conn = sftpConn(key = null)
        store.save(conn)
        val p = SessionPool(store::get, InteractiveCredentials(store))
        try {
            val worker = launch(Dispatchers.IO) {
                withRemoteCancellation {
                    runCatching { p.use(Location.Remote(conn.id, "/", conn.address, conn.fingerprint)) { fail() } }
                }
            }
            val prompt = withTimeout(15_000) {
                RemotePrompts.pending.first { it.isNotEmpty() }.single() as RemotePrompt.TrustHostKey
            }
            assertEquals(sshHost.fingerprint, prompt.fingerprint)
            withTimeout(5000) {
                worker.cancelAndJoin()
                RemotePrompts.pending.first { it.isEmpty() }
            }
            RemotePrompts.answer(prompt.id, PromptAnswer.Accept)
            assertNull(store.get(conn.id)?.hostKey)
            assertNull(p.current(conn.id))
        } finally {
            p.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test fun remoteFileSystemThroughPool() {
        val conn = sftpConn()
        val p = pool(conn, FixedCredentials(secret("password")))
        val fs = RemoteFileSystem(p)
        val root = Location.Remote(conn.id, "/data", conn.address, conn.fingerprint)
        val entries = fs.list(root).entries
        val hello = entries.single { it.name == "hello.txt" }
        assertEquals(root.copy(path = "/data/hello.txt"), hello.location)
        assertEquals("sftp://fixture@127.0.0.1:22222/data/hello.txt", hello.location.display)
        assertEquals("BEGIN fixture v1\n", fs.openInput(fs.child(root, "transfers").let { fs.child(it, "payload.bin") }).use { String(it.readNBytes(17)) })
        assertEquals("END fixture v1\n", fs.openInput(root.copy(path = "/data/transfers/payload.bin"), 16777201).use { String(it.readBytes()) })
        assertNull(fs.parent(Location.Remote(conn.id, "/")))
        // A dropped connection is reopened transparently for reads.
        p.current(conn.id)!!.close()
        assertTrue(fs.list(root).entries.isNotEmpty())
        val dir = fs.createDirectory(root, "fx-pool-${System.nanoTime()}")
        val f = fs.createFile(dir, "a.txt")
        fs.openOutput(f).use { it.write("x".toByteArray()) }
        val moved = fs.move(f, root, "fx-moved-${System.nanoTime()}.txt")!!
        fs.delete(moved)
        fs.delete(dir)
        p.shutdown()
    }

    /** One folder under two names: the server resolves a symlinked parent, and SFTP reports no inode. */
    @Test fun sftpMoveOntoItselfThroughALinkedParentKeepsTheOnlyCopy() {
        val conn = sftpConn().copy(id = "sftp-alias-${System.nanoTime()}")
        val p = pool(conn, FixedCredentials(secret("password")))
        val remote = RemoteFileSystem(p)
        FileSystems.register(object : FileSystem by remote {
            override fun handles(location: Location) = location is Location.Remote && location.connectionId == conn.id
        })
        fun at(path: String) = Location.Remote(conn.id, path, conn.address, conn.fingerprint)
        fun transfer(source: String, dest: String, move: Boolean) = FakeJobContext().also { job ->
            val spec = JSONObject().put("sources", JSONArray().put(at(source).toJson())).put("dest", at(dest).toJson())
                .put("move", move)
            runBlocking { TransferJob.run(spec, job) }
        }
        val files = mapOf("a.jpg" to "the only copy", "b.jpg" to "second", "c.jpg" to "third ".repeat(20_000))
        val base = "/data/fx-alias-${System.nanoTime()}"
        val photos = "$base/real/home/photos"
        val session = SftpSession(conn, Ssh.connect(conn, FixedCredentials(secret("password"))))
        session.use { s ->
            listOf(base, "$base/real", "$base/real/home", photos, "$photos/empty", "$base/other", "$base/other/photos").forEach(s::mkdir)
            s.symlink("$base/link", "real")
            try {
                for ((name, text) in files) {
                    s.openOutput("$photos/$name", append = false).use { it.write(text.toByteArray()) }
                    s.setModified("$photos/$name", 1_600_000_000_000L)
                }
                fun contents(dir: String) = files.keys.associateWith { String(read(s.openInput("$dir/$it", 0))) }

                for (move in listOf(true, false)) {
                    val one = transfer("$photos/a.jpg", "$base/link/home/photos", move).results.single()
                    assertEquals(ItemOutcome.FAILED, one.outcome)
                    assertTrue(one.message, one.message!!.contains("same item"))
                    assertEquals(files, contents(photos))
                    assertEquals(files.keys + "empty", s.list(photos).map { it.name }.toSet())

                    val merged = transfer(photos, "$base/link/home", move).results
                    for (name in files.keys) {
                        val result = merged.single { it.name == "photos/$name" }
                        assertEquals(ItemOutcome.FAILED, result.outcome)
                        assertTrue(result.message, result.message!!.contains("same item"))
                    }
                    if (move) assertTrue(merged.last { it.name == "photos/empty" }.message!!.startsWith("Source folder kept"))
                    assertEquals(files, contents(photos))
                    assertEquals(files.keys + "empty", s.list(photos).map { it.name }.toSet())
                }

                // A different folder still merges and replaces. Only the replaced file keeps its source.
                s.openOutput("$base/other/photos/a.jpg", append = false).use { it.write("older".toByteArray()) }
                val ordinary = transfer(photos, "$base/other", move = true).results
                assertTrue("$ordinary", ordinary.none { it.outcome == ItemOutcome.FAILED })
                assertEquals(files, contents("$base/other/photos"))
                assertTrue(ordinary.single { it.name == "photos/a.jpg" }.message!!.contains("Source kept"))
                assertEquals(listOf("a.jpg"), s.list(photos).map { it.name })
            } finally {
                fun remove(path: String) {
                    if (s.stat(path).type == EntryType.DIRECTORY) s.list(path).forEach { remove(it.path) }
                    s.delete(path)
                }
                runCatching { remove(base) }
                p.shutdown()
            }
        }
    }

    // ---------------- SMB ----------------

    @Test fun smbFullOperations() {
        SmbSession.open(smbConn(), FixedCredentials(secret("password"))).use { s ->
            exercise(s, "/", unixy = false)
            val hello = s.stat("/hello.txt")
            assertNull(hello.mode)
            assertEquals(EntryType.DIRECTORY, s.stat("/").type)
            val f = "/fx-smb-${System.nanoTime()}.txt"
            s.openOutput(f, false).use { it.write("abc".toByteArray()) }
            try {
                s.openOutput(f, append = true).use { it.write("def".toByteArray()) }
                assertEquals("abcdef", String(read(s.openInput(f, 0))))
                assertEquals("def", String(read(s.openInput(f, 3))))
                assertTrue(s.setModified(f, 1_600_000_000_000L))
                assertEquals(1_600_000_000_000L, s.stat(f).modified)
                expect(FsError.UNSUPPORTED) { s.setMode(f, 0x1a4) }
                assertFalse(s.capabilities().chmod)
            } finally { s.delete(f) }
        }
    }

    @Test fun smbServerRequiredEncryptionWithoutClientFlag() {
        // The fixture requires encryption; the client must comply even when the option is off.
        SmbSession.open(smbConn(encrypt = false), FixedCredentials(secret("password"))).use { assertTrue(it.list("/").isNotEmpty()) }
    }

    @Test fun smbWrongPasswordAndMissingShare() {
        try { SmbSession.open(smbConn(), FixedCredentials("deliberately-wrong")); fail() } catch (e: FsException) { assertEquals(FsError.AUTH, e.error) }
        try { SmbSession.open(smbConn().copy(share = "nope"), FixedCredentials(secret("password"))); fail() } catch (e: FsException) {
            assertEquals(FsError.DISCONNECTED, e.error)
        }
    }

    // ---------------- WebDAV ----------------

    @Test fun webdavFullOperations() {
        WebDavSession.open(davConn(), FixedCredentials(secret("password"))).use { s ->
            assertEquals("Basic", s.auth.scheme)
            exercise(s, "/", unixy = false)
            assertNotNull(s.stat("/hello.txt").etag)
            val f = "/fx-dav-${System.nanoTime()}.txt"
            s.openOutput(f, false).use { it.write("hello dav".toByteArray()) }
            // Cleanup needs its own current validator and must not hide a test failure.
            AutoCloseable {
                s.delete(f)
            }.use {
                assertEquals("dav", String(read(s.openInput(f, 6))))
                val copy = "$f.copy"
                assertTrue(s.copy(f, copy))
                expect(FsError.EXISTS) { s.copy(f, copy) }
                s.delete(copy)
                expect(FsError.UNSUPPORTED) { s.openOutput(f, append = true) }

                // Apache serves W/ validators for a second after a write. Publication and
                // deletion straight after writing must wait for the strong form, not fail.
                val stage = "$f.stage"
                val published = "$f.published"
                s.writeWithReceipt(stage) { it.write("fresh".toByteArray()) }
                // Bind the full version, as the publisher does. A bare validator observed weak
                // must not be compared exactly once the window closes before the MOVE.
                val staged = s.stat(stage)
                s.publishNoReplace(stage, published, dev.muntedcrocodile.filexplorer.fs.Entry(
                    Location.Remote(davConn().id, stage), staged.name, staged.type,
                    size = staged.size, modified = staged.modified, etag = staged.etag))
                expect(FsError.NOT_FOUND) { s.stat(stage) }
                s.delete(published)
                expect(FsError.NOT_FOUND) { s.stat(published) }
            }
        }
    }

    @Test fun webdavRequiresTrustedCertificateAndPassword() {
        try { WebDavSession.open(davConn(ca = false), FixedCredentials(secret("password"))); fail() } catch (e: FsException) {
            assertEquals("${e.message} <- ${e.cause}", FsError.AUTH, e.error); assertTrue(e.message!!.contains("not trusted"))
        }
        try { WebDavSession.open(davConn(), FixedCredentials("deliberately-wrong")); fail() } catch (e: FsException) {
            assertEquals(FsError.AUTH, e.error)
        }
    }
}
