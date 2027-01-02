// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.archive.ArchiveFormat
import dev.muntedcrocodile.filexplorer.archive.CreateJob
import dev.muntedcrocodile.filexplorer.archive.ExtractJob
import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.FakeProviderFileSystem
import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.archive.TarFixtures
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.editor.Documents
import dev.muntedcrocodile.filexplorer.editor.NewlineStyle
import dev.muntedcrocodile.filexplorer.editor.SaveJournal
import dev.muntedcrocodile.filexplorer.editor.TextEncoding
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.InvalidCheckpoint
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.Leftovers
import dev.muntedcrocodile.filexplorer.ops.DeleteJob
import dev.muntedcrocodile.filexplorer.ops.Operations
import dev.muntedcrocodile.filexplorer.ops.TransferJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.Response.StatusCode
import net.schmizz.sshj.sftp.SFTPException
import okhttp3.ConnectionPool
import okhttp3.Interceptor
import okhttp3.OkHttpClient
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
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.Base64
import java.util.EnumSet
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream
import javax.net.ssl.SSLContext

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
        val rejected = mutableListOf<SecretKind>()
        /** Each question, and whether it came again after a wrong answer. */
        val asked = mutableListOf<Pair<SecretKind, Boolean>>()
        var trusted: TrustedHostKey? = null
        private val secrets = Secrets(password, key, passphrase)
        override fun secret(c: Connection, kind: SecretKind, retry: Boolean): String {
            asked += kind to retry
            if (retry && kind != SecretKind.PRIVATE_KEY) throw FsException(FsError.AUTH, "test: $kind rejected")
            return secrets[kind] ?: throw FsException(FsError.AUTH, "test: no $kind")
        }
        override fun rejected(c: Connection, kind: SecretKind) { rejected += kind }
        override fun trustNewHostKey(c: Connection, key: TrustedHostKey): Boolean {
            trusted = key
            return key.fingerprint == expectedFingerprint
        }
    }

    companion object {
        /** Part of the name that a folder gets just before it is deleted. */
        private const val PRIVATE = ".filexplorer-delete-"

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
            s.writeWithReceipt(f) { it.write(bytes, 0, 1000); it.write(bytes, 1000, bytes.size - 1000) }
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
                s.openOutput(f).use { it.write("abcdef".toByteArray()) }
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
                expect(FsError.IS_DIRECTORY) { s.openInput(base, 0) }
                s.capabilities().let { assertTrue(it.chmod && it.symlink && it.hardlink) }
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
                s.openOutput("$base/new").use { it.write(bytes) }
                assertArrayEquals(bytes, read(s.openInput("$base/new", 0)))
                s.createFile("$base/stage")
                s.openStage(s.stat("$base/stage")).use { it.write(bytes) }
                assertArrayEquals(bytes, read(s.openInput("$base/stage", 0)))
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
        val wrong = FixedCredentials(null, key, "wrong-passphrase")
        try { Ssh.connect(conn, wrong); fail() } catch (e: FsException) { assertEquals(FsError.AUTH, e.error) }
        assertEquals("only the passphrase is wrong", listOf(SecretKind.PASSPHRASE), wrong.rejected)
        assertEquals("the key is kept", listOf(SecretKind.PRIVATE_KEY to false, SecretKind.PASSPHRASE to false, SecretKind.PASSPHRASE to true), wrong.asked)
        // Unencrypted key: no passphrase is requested.
        Ssh.connect(conn, FixedCredentials(null, File(state, "secrets/client_key").readText(), null)).use { assertTrue(it.isAuthenticated) }
    }

    @Test fun sftpWrongPasswordIsAuthError() {
        val creds = FixedCredentials("deliberately-wrong")
        try { Ssh.connect(sftpConn(), creds); fail() } catch (e: FsException) { assertEquals(FsError.AUTH, e.error) }
        assertEquals(listOf(SecretKind.PASSWORD), creds.rejected)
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
        val bytes = ByteArray(300_000) { (it * 17).toByte() }
        fs.openStage(fs.stat(f)) { _, _ -> }.use { out ->
            for (at in bytes.indices step 70_001) out.write(bytes, at, minOf(70_001, bytes.size - at))
        }
        assertArrayEquals(bytes, fs.openInput(f).use { it.readBytes() })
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
                    s.openOutput("$photos/$name").use { it.write(text.toByteArray()) }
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
                s.openOutput("$base/other/photos/a.jpg").use { it.write("older".toByteArray()) }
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

    private fun goConn(service: String) = sftpConn(port = if (service == "sftpgo") 22224 else 22225,
        key = TrustedHostKey("ssh-ed25519", fingerprintOf("$service-host.pub")), auth = SftpAuth.KEY)
        .copy(id = "$service-${System.nanoTime()}")

    private fun goCredentials() = FixedCredentials(null, File(state, "secrets/client_key").readText())

    private fun session(conn: Connection) = SftpSession(conn, Ssh.connect(conn, goCredentials()))

    private fun entry(path: String) = Entry(Location.Remote("server", path), RemotePaths.name(path), EntryType.FILE)

    private fun ProtocolSession.write(path: String, text: String) =
        openOutput(path).use { it.write(text.toByteArray()) }

    private fun ProtocolSession.text(path: String) = String(read(openInput(path, 0)))

    private fun ProtocolSession.removeAll(path: String) {
        if (stat(path).type == EntryType.DIRECTORY) list(path).forEach { removeAll(it.path) }
        delete(path)
    }

    /** What the servers themselves do, sent without any of the app's checks. */
    @Test fun goServersReplaceAnOccupiedNameWhereOpenSshRefuses() {
        val servers = listOf(sftpConn(auth = SftpAuth.KEY) to "/data", goConn("sftpgo") to "", goConn("rclone") to "")
        for ((conn, root) in servers) session(conn).use { s ->
            val openSsh = conn.port == 22222
            val base = "$root/fx-raw-${System.nanoTime()}"
            s.mkdir(base)
            try {
                s.client.newSFTPClient().use { raw ->
                    fun refused(block: () -> Unit) = try { block(); null } catch (e: SFTPException) { e.statusCode }
                    s.write("$base/from", "new")
                    s.write("$base/to", "old")
                    val rename = refused { raw.rename("$base/from", "$base/to") }
                    assertEquals(conn.id, if (openSsh) StatusCode.FAILURE else null, rename)
                    assertEquals(conn.id, if (openSsh) "old" else "new", s.text("$base/to"))

                    s.write("$base/claimed", "old")
                    val create = refused {
                        raw.open("$base/claimed", EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL)).close()
                    }
                    // rclone ignores EXCL, so it has no request that claims a name.
                    assertEquals(conn.id, if (conn.port == 22225) null else StatusCode.FAILURE, create)

                    // rclone advertises links that it cannot make. SFTPGo does not offer them.
                    assertEquals(conn.id, conn.port != 22224, s.hardlinkSupported)
                    if (s.hardlinkSupported) {
                        s.write("$base/one", "one")
                        val link = runCatching { s.hardlink("$base/one", "$base/two") }.exceptionOrNull() as FsException?
                        assertEquals(conn.id, if (openSsh) null else FsError.UNSUPPORTED, link?.error)
                    }
                }
            } finally {
                runCatching { s.removeAll(base) }
            }
        }
    }

    @Test fun sftpPublicationNeverReplacesAnOccupiedName() {
        val servers = listOf(sftpConn(auth = SftpAuth.KEY) to "ssh", goConn("sftpgo") to "sftpgo")
        for ((conn, service) in servers) session(conn).use { s ->
            val folder = "fx-publish-${System.nanoTime()}"
            val base = if (service == "ssh") "/data/$folder" else "/$folder"
            s.mkdir(base)
            try {
                s.write("$base/stage", "new")
                s.write("$base/taken", "theirs")
                expect(FsError.EXISTS) { s.publishNoReplace("$base/stage", "$base/taken", entry("$base/stage")) }
                expect(FsError.EXISTS) { s.rename("$base/stage", "$base/taken") }
                Files.createSymbolicLink(File(state, "data/$service/$folder/dangling").toPath(), Path.of("nowhere"))
                expect(FsError.EXISTS) { s.publishNoReplace("$base/stage", "$base/dangling", entry("$base/stage")) }
                assertEquals("theirs", s.text("$base/taken"))
                assertEquals("new", s.text("$base/stage"))
                s.publishNoReplace("$base/stage", "$base/free", entry("$base/stage"))
                assertEquals("Only a working link guarantees the name", conn.port == 22222, s.nameGuaranteed)
                assertEquals("new", s.text("$base/free"))
                s.rename("$base/free", "$base/renamed")
                assertEquals(setOf("dangling", "renamed", "taken"), s.list(base).map { it.name }.toSet())
            } finally {
                runCatching { s.removeAll(base) }
            }
        }
    }

    /** rclone answers from a directory cache, so it hides a file made on the server itself. */
    @Test fun aServerThatCannotClaimANameIsNeverWrittenTo() = session(goConn("rclone")).use { s ->
        val base = "/fx-hidden-${System.nanoTime()}"
        val folder = File(state, "data/rclone$base")
        s.mkdir(base)
        try {
            s.write("$base/mine", "mine")
            s.list(base)
            File(folder, "late").writeText("theirs")
            expect(FsError.NOT_FOUND) { s.stat("$base/late") }
            expect(FsError.UNSUPPORTED) { s.createFile("$base/late") }
            val late = entry("$base/late")
            expect(FsError.UNSUPPORTED) { s.checkPublish("$base/late", late, "$base/mine") }
            expect(FsError.UNSUPPORTED) { s.rename("$base/mine", "$base/late") }
            expect(FsError.UNSUPPORTED) { s.publishNoReplace("$base/mine", "$base/late", entry("$base/mine")) }
            assertEquals("theirs", File(folder, "late").readText())
            assertEquals("mine", s.text("$base/mine"))
            assertTrue(s.list(base).none { it.name.startsWith(".fx-") })
            s.mkdir("$base/folder")
            s.rename("$base/folder", "$base/renamed")
        } finally {
            folder.deleteRecursively()
        }
    }

    /** OpenSSH gives a file its name with a hard link, which fails if the name is taken. */
    @Test fun jobsPublishThroughHardLinksOnOpenSsh() {
        val conn = sftpConn(auth = SftpAuth.KEY).copy(id = "sftp-links-${System.nanoTime()}")
        val local = TestEnv.init()
        val p = pool(conn, goCredentials())
        val fs = RemoteFileSystem(p).also(FileSystems::register)
        fun at(path: String) = Location.Remote(conn.id, path, conn.address, conn.fingerprint)
        val base = "/data/fx-links-${System.nanoTime()}"
        session(conn).use { s ->
            listOf(base, "$base/from", "$base/to").forEach(s::mkdir)
            try {
                fun job(source: Location, move: Boolean, asked: Int, message: String?) {
                    val job = FakeJobContext()
                    val spec = JSONObject().put("sources", JSONArray().put(source.toJson())).put("dest", at("$base/to").toJson()).put("move", move)
                    runBlocking { TransferJob.run(spec, job) }
                    assertEquals("${job.results}", ItemOutcome.DONE, job.results.last().outcome)
                    assertEquals("${job.results}", message != null, job.results.last().message.orEmpty().contains(message ?: "Source kept"))
                    assertEquals(asked, job.conflicts.size)
                    assertFalse("The name came from a hard link", fs.capabilities(at("$base/to/a.txt")).mayOverwrite)
                    assertEquals(listOf("a.txt"), s.list("$base/to").map { it.name })
                }
                val phone = local.resolve("a.txt")
                Files.writeString(phone, "first")
                job(phone.loc(), move = false, asked = 0, message = null)
                assertEquals("first", s.text("$base/to/a.txt"))
                assertEquals("first", Files.readString(phone))

                Files.writeString(phone, "second")
                job(phone.loc(), move = false, asked = 1, message = null)
                assertEquals("second", s.text("$base/to/a.txt"))
                assertEquals("second", Files.readString(phone))

                Files.writeString(phone, "third")
                job(phone.loc(), move = true, asked = 1, message = null)
                assertEquals("third", s.text("$base/to/a.txt"))
                assertFalse(Files.exists(phone))

                // Two names on one server can lead to one file, so the source of a replacement stays.
                s.write("$base/from/a.txt", "fourth")
                job(at("$base/from/a.txt"), move = true, asked = 1, message = "Source kept")
                assertEquals("fourth", s.text("$base/to/a.txt"))
                assertEquals("fourth", s.text("$base/from/a.txt"))

                s.delete("$base/to/a.txt")
                job(at("$base/from/a.txt"), move = true, asked = 0, message = null)
                assertEquals("fourth", s.text("$base/to/a.txt"))
                assertEquals(emptyList<String>(), s.list("$base/from").map { it.name })
            } finally {
                runCatching { s.removeAll(base) }
                p.shutdown()
                FileSystems.register(FakeProviderFileSystem)
                FileSystems.register(JavaIoFileSystem)
                local.toFile().deleteRecursively()
            }
        }
    }

    @Test fun aMoveOnAServerWithoutLinksCopiesAndKeepsItsSource() {
        val conn = goConn("sftpgo")
        val p = pool(conn, goCredentials())
        val remote = RemoteFileSystem(p)
        FileSystems.register(object : FileSystem by remote {
            override fun handles(location: Location) = location is Location.Remote && location.connectionId == conn.id
        })
        fun at(path: String) = Location.Remote(conn.id, path, conn.address, conn.fingerprint)
        val base = "/fx-move-${System.nanoTime()}"
        session(conn).use { s ->
            listOf(base, "$base/from", "$base/to").forEach(s::mkdir)
            try {
                s.write("$base/from/a.txt", "contents")
                val job = FakeJobContext()
                val spec = JSONObject().put("sources", JSONArray().put(at("$base/from/a.txt").toJson()))
                    .put("dest", at("$base/to").toJson()).put("move", true)
                runBlocking { TransferJob.run(spec, job) }
                val result = job.results.last()
                assertEquals("${job.results}", ItemOutcome.DONE, result.outcome)
                assertTrue("${job.results}", result.message.orEmpty().contains("Source kept"))
                assertEquals("contents", s.text("$base/from/a.txt"))
                assertEquals("contents", s.text("$base/to/a.txt"))
                assertEquals(listOf("a.txt"), s.list("$base/to").map { it.name })
            } finally {
                runCatching { s.removeAll(base) }
                p.shutdown()
            }
        }
    }

    /** Loses its connection just before or just after the server carries out the change with this number. */
    private class LostAt(val at: Int, val after: Boolean) {
        var changes = 0
        var down = false
        fun wrap(real: ProtocolSession): ProtocolSession = object : ProtocolSession by real {
            private fun change(act: () -> Unit) {
                val now = changes++ == at
                if (!now || after) act()
                if (!now) return
                down = true
                real.abort()
                throw FsException(FsError.DISCONNECTED, "Connection lost")
            }
            override fun setAside(from: String, to: String, expected: Entry) = change { real.setAside(from, to, expected) }
            override fun publishNoReplace(from: String, to: String, expected: Entry) = change { real.publishNoReplace(from, to, expected) }
            override fun restoreBackup(from: String, to: String, type: EntryType) = change { real.restoreBackup(from, to, type) }
            override fun deleteBackup(path: String, expected: Entry) = change { real.deleteBackup(path, expected) }
        }
    }

    /** Both files are compared as the server has them, after a Replace lost its connection at each step. */
    private fun cutOffReplace(conn: Connection, creds: RemoteCredentials, root: String, putsBack: Boolean) {
        fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val old = ByteArray(70_000) { (it * 7).toByte() }
        val new = ByteArray(90_000) { (it * 13).toByte() }
        // The second cut comes while the original is put back.
        for (at in 0..2) for (after in listOf(false, true)) for (second in listOf(false, true)) {
            val what = "${conn.id}, cut at $at ${if (after) "after" else "before"} the server did it, second loss: $second"
            val local = TestEnv.init()
            val plain = pool(conn, creds)
            var cut = LostAt(at, after)
            val pool = SessionPool({ conn }, creds, opener = {
                if (cut.down) throw FsException(FsError.DISCONNECTED, "Cannot reach the server")
                cut.wrap(plain.openSession(conn, creds))
            })
            val fs = RemoteFileSystem(pool).also(FileSystems::register)
            fun path(name: String) = "$root/fx-cut-${local.fileName}$name"
            val far = Location.Remote(conn.id, path(""), conn.address, conn.fingerprint)
            val s = plain.openSession(conn, creds)
            s.mkdir(path(""))
            try {
                s.writeWithReceipt(path("/a.bin")) { it.write(old) }
                val phone = Files.write(local.resolve("a.bin"), new)
                val fake = FakeJobContext()
                var losses = 0
                val job = object : dev.muntedcrocodile.filexplorer.jobs.JobContext by fake {
                    override suspend fun rest(millis: Long) {
                        if (!cut.down) return
                        cut = if (second && losses++ == 0) LostAt(0, after) else LostAt(99, after)
                    }
                }
                val spec = JSONObject().put("sources", JSONArray().put(phone.loc().toJson())).put("dest", far.toJson()).put("move", false)
                try { runBlocking { TransferJob.run(spec, job) } } catch (e: FsException) { throw AssertionError(what, e) }
                val there = s.list(path("")).associate { it.name to sha(read(s.openInput(it.path, 0))) }
                val message = fake.results.single().message.orEmpty()
                assertTrue("$what: $there", sha(new) in there.values)
                assertTrue("$what: $there", sha(old) in there.values || there["a.bin"] == sha(new))
                there.keys.filter { it.startsWith(".fx-") }.forEach { assertTrue("$what: $message", it in message) }
                if (putsBack) assertTrue("$what: $there, $message", there["a.bin"] in setOf(sha(old), sha(new)))
                else if ("a.bin" !in there) assertTrue("$what: $message", "The old file was not put back" in message && "rename one of them to a.bin" in message)
                assertArrayEquals(new, Files.readAllBytes(phone))
            } finally {
                runCatching { s.removeAll(path("")) }
                s.close()
                pool.shutdown()
                plain.shutdown()
                FileSystems.register(FakeProviderFileSystem)
                FileSystems.register(JavaIoFileSystem)
                local.toFile().deleteRecursively()
            }
        }
    }

    @Test fun cutOffReplaceOnOpenSsh() = cutOffReplace(sftpConn(auth = SftpAuth.KEY), goCredentials(), "/data", putsBack = true)
    @Test fun cutOffReplaceOnOpenSshWithoutLinks() =
        cutOffReplace(sftpConn(port = 22223, key = TrustedHostKey("ssh-ed25519", fingerprintOf("sftp-only-host.pub")), auth = SftpAuth.KEY), goCredentials(), "/data", putsBack = true)
    @Test fun cutOffReplaceOnSftpGo() = cutOffReplace(goConn("sftpgo"), goCredentials(), "", putsBack = false)
    @Test fun cutOffReplaceOnSmb() = cutOffReplace(smbConn(), FixedCredentials(secret("password")), "", putsBack = true)
    @Test fun cutOffReplaceOnWebDav() = cutOffReplace(davConn(), FixedCredentials(secret("password")), "", putsBack = true)

    // ---------------- editor ----------------

    @Test fun savingOverSftpKeepsThePermissionsOfTheFile() =
        archiveFolder(sftpConn(), "/data", FixedCredentials(secret("password"))) { s, dir, local ->
            val path = "${dir.path}/notes.txt"
            s.openOutput(path).use { it.write("old".toByteArray()) }
            // No new file gets this mode by itself.
            s.setMode(path, "615".toInt(8))
            val file = dir.copy(path = path)
            val seen = Documents.observe(Remote.fileSystem, file)!!
            val journal = SaveJournal(local.resolve("saves").toFile())
            val draft = journal.drafts.save(file, seen, TextEncoding.UTF8, NewlineStyle.LF, "new")
            Documents.save(Remote.fileSystem, file, "new".toByteArray(), seen, journal, draft)
            assertEquals("new", String(read(s.openInput(path, 0))))
            assertEquals("615".toInt(8), s.stat(path).mode)
            assertEquals(listOf("notes.txt"), s.list(dir.path).map { it.name })
        }

    // ---------------- archives ----------------

    /**
     * Runs [block] in an empty folder on the server, with the app's own [Remote] file system. The
     * wrappers in the other tests would hide the class for which archives are published differently.
     */
    private fun archiveFolder(wanted: Connection, root: String, creds: RemoteCredentials, block: (ProtocolSession, Location.Remote, Path) -> Unit) {
        val local = TestEnv.init()
        val store = ConnectionStore(local.resolve("profiles").toFile(), local.resolve("secrets").toFile(), null)
        Remote.init(store, creds)
        val id = "archives-${System.nanoTime()}"
        store.save(wanted.copy(id = id))
        val conn = store.get(id)!!
        fun at(path: String) = Location.Remote(id, path, conn.address, conn.fingerprint)
        FileSystems.register(Remote.fileSystem)
        try {
            Remote.fileSystem.list(at(root.ifEmpty { "/" }))
            val s = Remote.pool.current(id)!!
            val folder = "$root/fx-archives-${System.nanoTime()}"
            s.mkdir(folder)
            try {
                block(s, at(folder), local)
            } finally {
                runCatching { s.removeAll(folder) }
            }
        } finally {
            Remote.pool.shutdown()
            // The remote file system stays registered for the whole run. Put the usual fixtures back on top.
            FileSystems.register(FakeProviderFileSystem)
            FileSystems.register(JavaIoFileSystem)
            local.toFile().deleteRecursively()
        }
    }

    private fun contents(version: Int, file: Int) =
        ByteArray(300_000).also { java.util.Random(version * 100L + file).nextBytes(it) }

    private fun extractFiles(local: Path, dest: Location, version: Int, count: Int) = FakeJobContext().also { job ->
        val tar = local.resolve("version$version.tar")
        TarFixtures.write(tar) { t -> repeat(count) { t.file("one/file$it", contents(version, it)) } }
        runBlocking { ExtractJob.run(ExtractJob.spec(tar.loc(), null, dest, null, null), job) }
    }

    /** Extracts and creates an archive, each once to free names and once with Replace. Nothing else may stay behind. */
    private fun exerciseArchives(conn: Connection, root: String, creds: RemoteCredentials) = archiveFolder(conn, root, creds) { s, dest, local ->
        for (version in 1..2) {
            val job = extractFiles(local, dest, version, count = 3)
            assertTrue("${job.results}", job.results.isNotEmpty() && job.results.all { it.outcome == ItemOutcome.DONE })
            assertEquals(if (version == 1) 0 else 3, job.conflicts.size)
            assertEquals(listOf("one"), s.list(dest.path).map { it.name })
            assertEquals(setOf("file0", "file1", "file2"), s.list("${dest.path}/one").map { it.name }.toSet())
            repeat(3) { assertArrayEquals("file$it", contents(version, it), read(s.openInput("${dest.path}/one/file$it", 0))) }
        }
        val folder = dest.copy(path = "${dest.path}/created")
        s.mkdir(folder.path)
        for (version in 1..2) {
            val source = Files.write(local.resolve("source"), contents(version, 0))
            val job = FakeJobContext()
            runBlocking { CreateJob.run(CreateJob.spec(listOf(source.loc()), folder, "new.zip", ArchiveFormat.ZIP, null), job) }
            assertEquals("${job.results}", listOf(ItemOutcome.DONE), job.results.map { it.outcome })
            assertEquals(listOf("new.zip"), s.list(folder.path).map { it.name })
            ZipInputStream(s.openInput("${folder.path}/new.zip", 0)).use { zip ->
                assertEquals("source", zip.nextEntry!!.name)
                assertArrayEquals(contents(version, 0), zip.readBytes())
                assertNull(zip.nextEntry)
            }
        }
    }

    @Test fun archivesOnOpenSsh() = exerciseArchives(sftpConn(), "/data", FixedCredentials(secret("password")))

    @Test fun archivesOnSftpGo() = exerciseArchives(goConn("sftpgo"), "", goCredentials())

    @Test fun archivesOnSmb() = exerciseArchives(smbConn(), "", FixedCredentials(secret("password")))

    /** Apache sends no ETag after an upload, and lists a weak one for about a second. */
    @Test fun archivesOnWebDav() = exerciseArchives(davConn(), "", FixedCredentials(secret("password")))

    /** rclone cannot claim a name, so extraction must not write any file. */
    @Test fun extractionWritesNoFileWhereANameCannotBeClaimed() = archiveFolder(goConn("rclone"), "", goCredentials()) { s, dest, local ->
        val results = extractFiles(local, dest, version = 1, count = 1).results
        assertEquals("$results", ItemOutcome.FAILED, results.first().outcome)
        assertEquals(emptyList<String>(), s.list("${dest.path}/one").map { it.name })
    }

    // ---------------- WebDAV connections that end ----------------

    private val davClient by lazy {
        val trust = WebDavSession.trustManager(davConn().caCertificatePem)
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        OkHttpClient.Builder().sslSocketFactory(ssl.socketFactory, trust).build()
    }

    /** The connections that ended before the server answered a request on them, by name. */
    private val broken = ConcurrentHashMap.newKeySet<String>()

    /** Runs [block] with the app's own remote file system. Each name gets its own connection and folder. */
    private fun webDavFolders(cut: (String) -> Interceptor?, block: (folder: (String) -> Location.Remote, local: Path) -> Unit) {
        val local = TestEnv.init()
        val connections = ConcurrentHashMap<String, Connection>()
        val folders = ConcurrentHashMap.newKeySet<File>()
        val p = SessionPool(connections::get, FixedCredentials(secret("password")), opener = { conn ->
            val client = davClient.newBuilder().connectionPool(ConnectionPool()).addNetworkInterceptor { chain ->
                try { chain.proceed(chain.request()) } catch (e: IOException) { broken += conn.id; throw e }
            }.apply { cut(conn.id)?.let(::addNetworkInterceptor) }.build()
            WebDavSession(conn, client, WebDavSession.baseUrl(conn), HttpAuth(conn.username, secret("password"), conn.host, conn.port))
                .also { it.stat("/") } // signs in, as WebDavSession.open does
        })
        val run = System.nanoTime()
        FileSystems.register(RemoteFileSystem(p))
        try {
            block({ name ->
                val conn = davConn().copy(id = name).also { connections[name] = it }
                // Made on the server itself, so that only the app's own requests count.
                folders += File(state, "data/webdav/fx-$run-$name").also { check(it.mkdir()) }
                Location.Remote(name, "/fx-$run-$name", conn.address, conn.fingerprint)
            }, local)
        } finally {
            p.shutdown()
            FileSystems.register(FakeProviderFileSystem)
            FileSystems.register(JavaIoFileSystem)
            folders.forEach { it.deleteRecursively() }
            local.toFile().deleteRecursively()
        }
    }

    /** What went wrong, by case. */
    private fun <T> atOnce(cases: List<T>, threads: Int, block: (T) -> String?): List<String> {
        val workers = Executors.newFixedThreadPool(threads)
        try {
            return workers.invokeAll(cases.map { Callable { block(it) } }).mapNotNull { it.get() }
        } finally {
            workers.shutdownNow()
        }
    }

    private fun onServer(folder: Location.Remote) = File(state, "data/webdav${folder.path}")

    /** Apache gives a file changed within the last second only a weak ETag, so the time is an old one. */
    private fun File.old(text: String) = apply {
        parentFile!!.mkdirs()
        writeText(text)
        Files.setLastModifiedTime(toPath(), FileTime.fromMillis(1_600_000_000_000))
    }

    /** Apache closes a connection that was idle for five seconds. */
    @Test fun webdavChangesWorkAfterAnyPause() {
        val changes = listOf("create folder", "upload", "rename", "delete", "replace")
        val pauses = listOf(500L, 1_500L, 4_000L, 4_800L, 5_000L, 5_500L, 7_000L, 9_800L, 10_500L)
        val cases = changes.flatMap { change -> pauses.map { change to it } }
        // The first request opens the connection and signs in. When all its workers are busy, Apache may end
        // a connection in between, so only a few start at a time. The pauses still overlap.
        val starts = Semaphore(4)
        webDavFolders({ null }) { folder, _ ->
            val failures = atOnce(cases, cases.size) { (change, pause) ->
                val dir = folder("${change.replace(' ', '-')}-$pause")
                val files = onServer(dir)
                fun names() = files.list()!!.sorted()
                val old = File(files, "old.txt").old("old")
                val fs = FileSystems.of(dir)
                fun upload(name: String) = fs.child(dir, name).also { up -> fs.writeWithReceipt(up) { it.write("new contents".toByteArray()) } }
                runCatching {
                    starts.acquire()
                    val (stage, entry) = try {
                        val stage = if (change == "replace") upload(".fx-stage-test").let(fs::stat) else null
                        stage to fs.stat(fs.child(dir, "old.txt"))
                    } finally { starts.release() }
                    Thread.sleep(pause)
                    when (change) {
                        "create folder" -> {
                            fs.createDirectory(dir, "made")
                            assertTrue(File(files, "made").isDirectory)
                        }
                        "upload" -> {
                            upload("up.txt")
                            assertEquals("new contents", File(files, "up.txt").readText())
                        }
                        "rename" -> {
                            fs.rename(entry.location, "renamed.txt")
                            assertEquals(listOf("renamed.txt"), names())
                        }
                        "delete" -> {
                            fs.delete(entry.location)
                            assertEquals(emptyList<String>(), names())
                        }
                        else -> {
                            fs.replaceRecoverably(stage!!.location, entry, ".fx-backup-test")
                            assertEquals(listOf("old.txt"), names())
                            assertEquals("new contents", old.readText())
                        }
                    }
                }.exceptionOrNull()?.let { "$change after $pause ms: $it" }
            }
            assertEquals(failures.joinToString("\n"), 0, failures.size)
        }
    }

    /** Ends the connection at request number [at], before the server gets it or before the app gets the answer. */
    private class Cut(val at: Int, val answered: Boolean, val lasting: Boolean) : Interceptor {
        val requests = AtomicInteger()
        @Volatile var method = ""
        @Volatile var repaired = false

        override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
            val n = if (repaired) 0 else requests.incrementAndGet()
            if (n == at) {
                method = chain.request().method
                if (answered) chain.proceed(chain.request()).close()
                throw IOException("cut")
            }
            if (lasting && n > at) throw IOException("still cut")
            return chain.proceed(chain.request())
        }

        override fun toString() = "$method, request $at, ${if (answered) "answer lost" else "not sent"}, ${if (lasting) "no connection after it" else "once"}"
    }

    /** What a job starts with. Every path begins with "phone/" or "server/". */
    private class Interrupted(val title: String, val source: String, val dest: String, val move: Boolean, val files: Map<String, String>) {
        /** Where each source file has to arrive. */
        val incoming = files.filterKeys(::isSource).entries.associate { dest + it.key.removePrefix(source.substringBeforeLast('/')) to it.value }
        fun isSource(path: String) = path == source || path.startsWith("$source/")
    }

    /**
     * Ends the connection at every request of a job, before or after the server acts, once or until
     * the job has ended. No contents may be lost. A message must name a hidden file that holds the
     * only copy, and a job may only claim success if everything arrived.
     */
    @Test fun webdavJobsKeepEveryFileWhenTheConnectionEnds() {
        val a = "new a"
        val b = "new b"
        val old = "old a, longer"
        val jobs = listOf(
            Interrupted("move from the phone over a file", "phone/a.txt", "server/d", true, mapOf("phone/a.txt" to a, "server/d/a.txt" to old)),
            Interrupted("move from the phone to a free name", "phone/a.txt", "server/d", true, mapOf("phone/a.txt" to a, "server/d/b.txt" to b)),
            Interrupted("copy from the phone over a file", "phone/a.txt", "server/d", false, mapOf("phone/a.txt" to a, "server/d/a.txt" to old)),
            Interrupted("move from the server over a file", "server/s/a.txt", "phone/d", true, mapOf("server/s/a.txt" to a, "phone/d/a.txt" to old)),
            Interrupted("move from the server to a free name", "server/s/a.txt", "phone/d", true, mapOf("server/s/a.txt" to a, "phone/d/b.txt" to b)),
            Interrupted("move on the server over a file", "server/s/a.txt", "server/d", true, mapOf("server/s/a.txt" to a, "server/d/a.txt" to old)),
            Interrupted("move on the server to a free name", "server/s/a.txt", "server/d", true, mapOf("server/s/a.txt" to a, "server/d/b.txt" to b)),
            Interrupted("move a folder from the server", "server/s/x", "phone/d", true, mapOf("server/s/x/a.txt" to a, "server/s/x/y/b.txt" to b)),
            Interrupted("move a folder from the phone over a folder", "phone/x", "server/d", true,
                mapOf("phone/x/a.txt" to a, "phone/x/y/b.txt" to b, "server/d/x/a.txt" to old)),
        )
        val cuts = ConcurrentHashMap<String, Cut>()
        webDavFolders(cuts::getValue) { folder, local ->
            val numbers = AtomicInteger()
            fun run(job: Interrupted, cut: Cut): String? {
                val id = "cut${numbers.incrementAndGet()}".also { cuts[it] = cut }
                val server = folder(id)
                val phone = Files.createDirectory(local.resolve(id)).toRealPath()
                val roots = mapOf("phone" to phone.toFile(), "server" to onServer(server))
                fun file(path: String) = File(roots.getValue(path.substringBefore('/')), path.substringAfter('/'))
                fun at(path: String): Location = if (path.startsWith("phone/")) phone.resolve(path.substringAfter('/')).loc()
                    else server.copy(path = "${server.path}/${path.substringAfter('/')}")
                for ((path, text) in job.files) file(path).old(text)
                file(job.dest).mkdirs()

                val spec = JSONObject().put("sources", JSONArray().put(at(job.source).toJson())).put("dest", at(job.dest).toJson()).put("move", job.move)
                val ctx = FakeJobContext(id = id)
                val failure = runCatching { runBlocking { TransferJob.run(spec, ctx) } }.exceptionOrNull()
                if (failure != null && failure !is FsException && failure !is IOException) return "fault in the test: ${failure.stackTraceToString()}"
                val messages = ctx.results.map { "${it.name}: ${it.outcome} ${it.message}" }.toMutableList()
                if (failure != null) messages += "$failure"
                // The app pauses such a job. If the user then cancels it, it names what may remain.
                if (failure?.cause is InvalidCheckpoint) {
                    cut.repaired = !cut.lasting
                    messages += Leftovers.find(spec, ctx.state, ctx.results, if (cut.lasting) Leftovers.UNKNOWN else Leftovers.STORAGE)
                        .map { "${it.name}: ${it.outcome} ${it.message}" }
                }

                val after = roots.flatMap { (name, root) ->
                    root.walkTopDown().filter { it.isFile }.map { "$name/${it.relativeTo(root)}" to it.readText() }
                }.toMap()
                fun hidden(path: String) = path.split('/').firstOrNull { it.startsWith(".") }
                fun named(path: String) = messages.any { hidden(path)!! in it }
                val faults = mutableListOf<String>()
                for ((path, text) in job.files) {
                    val copies = after.filterValues { it == text }.keys
                    val replaced = path in job.incoming && after[path] == job.incoming[path]
                    if (replaced || copies.any { hidden(it) == null }) continue
                    faults += if (copies.isEmpty()) "LOST $path" else if (copies.none(::named)) "ONLY COPY NOT NAMED $path" else continue
                }
                for ((path, text) in after) {
                    if (hidden(path) == null && text !in job.files.values) faults += "PARTIAL $path"
                    // A spare copy of a source that is still in its place may remain without a message.
                    val spare = hidden(path)?.startsWith(".fx-stage-") == true && after.any { it.value == text && job.isSource(it.key) }
                    if (hidden(path) != null && !named(path) && !spare) faults += "NOT NAMED $path"
                }
                val complete = job.incoming.all { after[it.key] == it.value } && after.keys.none { hidden(it) != null }
                val claimed = failure == null && ctx.results.all { it.outcome == ItemOutcome.DONE }
                val told = ctx.results.any { "kept" in it.message.orEmpty() || "remain" in it.message.orEmpty() }
                if (claimed && (!complete || (job.move && !told && after.keys.any(job::isSource)))) faults += "FALSE SUCCESS"
                if (cut.at == Int.MAX_VALUE && (!complete || !claimed)) faults += "Fails without a cut"
                return if (faults.isEmpty()) null else "$faults\n  messages: $messages\n  left: $after"
            }
            val steps = jobs.flatMap { job ->
                val whole = Cut(Int.MAX_VALUE, answered = false, lasting = false)
                assertNull(job.title, run(job, whole))
                println("CUT ${job.title}: ${whole.requests.get()} requests")
                (1..whole.requests.get()).flatMap { at ->
                    listOf(false, true).flatMap { answered -> listOf(false, true).map { job to Cut(at, answered, it) } }
                }
            }
            val faults = atOnce(steps, threads = 96) { (job, cut) -> run(job, cut)?.let { "CUT ${job.title}: $cut\n  $it" } }
            println("CUT ${steps.size} cases, ${faults.size} with a fault")
            faults.forEach(::println)
            assertEquals(faults.joinToString("\n"), 0, faults.size)
        }
    }

    /** Runs the delete job for [folder]. [planned] runs between the user's confirmation and the job. */
    private fun deleteJob(folder: Location.Remote, planned: () -> Unit = {}): Deleted {
        val ctx = FakeJobContext(id = folder.connectionId)
        val failure = runCatching {
            val spec = runBlocking { Operations.prepareDelete(listOf(FileSystems.of(folder).stat(folder))) }
            planned()
            runBlocking { DeleteJob.run(spec, ctx) }
        }.exceptionOrNull()
        return Deleted(ctx.results.map { "${it.name}: ${it.outcome} ${it.message}" } + listOfNotNull(failure?.toString()),
            done = failure == null && ctx.results.all { it.outcome == ItemOutcome.DONE })
    }

    private class Deleted(val messages: List<String>, val done: Boolean)

    /**
     * Apache ends idle connections early when it stops a worker process, which happens after many tests at
     * once. A job that this stopped is run again. Its messages don't always tell: a move of a folder without
     * an answer is only "not confirmed". So the connection itself must have ended, see [broken].
     */
    private fun Deleted.cut(dir: Location.Remote) =
        dir.connectionId in broken || messages.any { "The connection to localhost failed" in it }

    private fun File.names() = walkTopDown().drop(1).map { it.relativeTo(this).path }.toList()

    /** Apache's tag for a folder turns from weak to strong a second after its last child is deleted. */
    @Test fun webdavDeletesNestedFoldersInOneGo() {
        val cases = (3..5).flatMap { depth -> (1..10).map { depth to it } }
        // A slow network, so that the second can end at any step of the job.
        val slow = { name: String ->
            val random = java.util.Random(name.hashCode().toLong())
            Interceptor { chain ->
                chain.proceed(chain.request()).also { Thread.sleep(random.nextInt(300).toLong()) }
            }
        }
        val repeated = AtomicInteger()
        webDavFolders(slow) { folder, _ ->
            fun run(depth: Int, n: Int, tries: Int = 3): String? {
                val dir = folder("depth$depth-$n-$tries")
                val files = onServer(dir)
                var inner = files
                repeat(depth) {
                    inner = File(inner, "level$it")
                    File(inner, "file.txt").old("file")
                }
                files.walkBottomUp().filter { it.isDirectory }.forEach { it.setLastModified(1_600_000_000_000) }
                val job = deleteJob(dir.copy(path = "${dir.path}/level0"))
                val left = files.names()
                return when {
                    job.done && left.isEmpty() -> null
                    // A job that says it is done but left something is a fault, so it is not run again.
                    !job.done && job.cut(dir) && left.none { PRIVATE in it } && tries > 1 -> {
                        repeated.incrementAndGet()
                        Thread.sleep(1_000) // Apache needs a moment to stop the process
                        run(depth, n, tries - 1)
                    }
                    else -> "depth $depth, number $n: ${job.messages}, left: $left"
                }
            }
            val failures = atOnce(cases, threads = 20) { (depth, n) -> run(depth, n) }
            println("NESTED ${cases.size} deletes, $repeated repeated after a lost connection, ${failures.size} incomplete")
            assertEquals(failures.joinToString("\n"), 0, failures.size)
        }
    }

    /**
     * Another program adds something just before request number [at] of a delete job. It goes into the
     * folder, also when the job has given it a private name, or into a new folder with the old name
     * ([recreate]). With [timeBack] the program also puts the folder's time back, so its tag stays the same.
     * With [hold] a second passes before the job looks at the folder again, so its tag has become strong.
     */
    private class Added(val at: Int, val what: String, val recreate: Boolean, val timeBack: Boolean, val hold: Boolean) : Interceptor {
        val requests = AtomicInteger()
        /** The folder to delete, once the job starts. */
        @Volatile var folder: File? = null
        @Volatile var method: String? = null
        private var held = false

        /** The same case for another try. */
        fun again() = Added(at, what, recreate, timeBack, hold)

        override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
            val folder = folder ?: return chain.proceed(chain.request())
            val request = chain.request()
            if (requests.incrementAndGet() == at) add(folder, request.method)
            val response = chain.proceed(request)
            // First the job checks that the private name is free. The folder was seen before that.
            if (hold && !held && PRIVATE in request.url.encodedPath) {
                held = true
                Thread.sleep(1_200)
            }
            return response
        }

        private fun add(folder: File, before: String) {
            val moved = folder.parentFile!!.listFiles()!!.singleOrNull { PRIVATE in it.name }
            val into = when {
                recreate -> folder.takeIf { it.mkdir() }
                folder.isDirectory -> folder
                else -> moved
            } ?: return
            // Nothing the server says would show this one.
            if (timeBack && before == "DELETE" && into == moved) return
            val time = Files.getLastModifiedTime(into.toPath())
            val late = File(into, "late")
            if (what == "a file") late.writeText("late") else check(late.mkdir())
            if (what == "a folder with a file") File(late, "more").writeText("late")
            if (timeBack) Files.setLastModifiedTime(into.toPath(), time)
            method = before
        }

        override fun toString() = "$what before request $at, $method" + (if (recreate) ", old name" else "") +
            (if (timeBack) ", time put back" else "") + (if (hold) ", tag strong" else "")
    }

    /** A WebDAV DELETE also takes whatever is in the folder by then. */
    @Test fun webdavFolderDeleteKeepsWhatAnotherProgramAdds() {
        val programs = ConcurrentHashMap<String, Added>()
        val repeated = AtomicInteger()
        webDavFolders(programs::getValue) { folder, _ ->
            val numbers = AtomicInteger()
            // [last] gets the try whose result counts.
            fun run(added: Added, tries: Int = 3, last: (Added) -> Unit = {}): String? {
                val id = "added${numbers.incrementAndGet()}".also { programs[it] = added }
                val dir = folder(id)
                val root = onServer(dir)
                val target = File(root, "x")
                File(target, "a.txt").old("a")
                target.setLastModified(1_600_000_000_000)
                val job = deleteJob(dir.copy(path = "${dir.path}/x")) { added.folder = target }
                val left = root.names()
                val kept = left.singleOrNull { it.endsWith(if (added.what == "a folder with a file") "/late/more" else "/late") }
                val fault = when {
                    added.method == null -> if (job.done && left.isEmpty()) null else "NOT DELETED"
                    kept == null -> "LOST"
                    !kept.startsWith("x/") && job.messages.none { kept.substringBefore('/') in it } -> "NOT NAMED"
                    job.done && !added.recreate -> "FALSE SUCCESS"
                    else -> null
                }
                // The job doesn't claim success, nothing was added, and the folder is still there under its own name.
                val untouched = !job.done && added.method == null && (left == listOf("x") || left == listOf("x", "x/a.txt"))
                if (job.cut(dir) && (fault == null || (fault == "NOT DELETED" && untouched)) && tries > 1) {
                    repeated.incrementAndGet()
                    Thread.sleep(1_000) // Apache needs a moment to stop the process
                    return run(added.again(), tries - 1, last)
                }
                last(added)
                return fault?.let { "$it\n  messages: ${job.messages}\n  left: $left" }
            }
            val cases = listOf(false, true).flatMap { hold ->
                var whole = Added(Int.MAX_VALUE, "", recreate = false, timeBack = false, hold)
                // A try that broke off made fewer requests.
                assertNull(run(whole) { whole = it })
                // The number of looks at a weak tag can vary.
                (1..whole.requests.get() + 3).flatMap { at ->
                    listOf("a file", "a folder", "a folder with a file").flatMap { what ->
                        listOf(false, true).flatMap { recreate -> listOf(false, true).map { Added(at, what, recreate, it, hold) } }
                    }
                }
            }
            val faults = atOnce(cases, threads = 32) { added -> run(added)?.let { "ADDED $added: $it" } }
            val before = cases.mapNotNull { it.method }.groupingBy { it }.eachCount()
            println("ADDED ${before.values.sum()} times, before $before, $repeated repeated after a lost connection: ${faults.size} with a fault")
            faults.forEach(::println)
            assertTrue("$before", before.keys.containsAll(listOf("PROPFIND", "MOVE", "DELETE")))
            assertEquals(faults.joinToString("\n"), 0, faults.size)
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
            s.openOutput(f).use { it.write("abcdef".toByteArray()) }
            try {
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
            s.writeWithReceipt(f) { it.write("hello dav".toByteArray()) }
            // Cleanup needs its own current validator and must not hide a test failure.
            AutoCloseable {
                s.delete(f)
            }.use {
                assertEquals("dav", String(read(s.openInput(f, 6))))
                expect(FsError.UNSUPPORTED) { s.openOutput(f) }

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
            assertEquals("${e.message} <- ${e.cause}", FsError.AUTH, e.error); assertTrue(e.message!!.contains("does not know"))
        }
        try { WebDavSession.open(davConn(), FixedCredentials("deliberately-wrong")); fail() } catch (e: FsException) {
            assertEquals(FsError.AUTH, e.error)
        }
    }
}
