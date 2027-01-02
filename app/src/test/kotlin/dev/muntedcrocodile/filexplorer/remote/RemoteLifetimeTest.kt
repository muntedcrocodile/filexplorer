// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import com.sun.net.httpserver.HttpServer
import dev.muntedcrocodile.filexplorer.fs.Failure
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class RemoteLifetimeTest {
    @get:Rule val folder = TemporaryFolder()
    private val store by lazy { ConnectionStore(folder.root, folder.root, null) }
    private val creds by lazy { InteractiveCredentials(store) }
    private val conn = Connection("remote", Protocol.WEBDAV, "label", "127.0.0.1")
    private val root = Location.Remote(conn.id, "/", conn.address, conn.fingerprint)
    private fun session(port: Int = 443) = WebDavSession(conn, OkHttpClient(),
        "http://127.0.0.1:$port/".toHttpUrl(), HttpAuth("", "", conn.host, port))

    @Test fun cancellationRemovesSignInAndTrustPrompts() = runBlocking {
        store.save(conn.copy(protocol = Protocol.SFTP, username = "me"))
        val c = store.get(conn.id)!!
        for (hostKey in listOf(false, true)) {
            val job = launch(Dispatchers.IO) {
                withRemoteCancellation {
                    if (hostKey) creds.trustNewHostKey(c, TrustedHostKey("ssh-ed25519", "abc"))
                    else creds.secret(c, SecretKind.PASSWORD, false)
                }
            }
            withTimeout(5000) {
                val prompt = RemotePrompts.pending.first { it.isNotEmpty() }.single()
                job.cancelAndJoin()
                assertTrue(RemotePrompts.pending.value.isEmpty())
                RemotePrompts.answer(prompt.id, PromptAnswer.Accept)
            }
            assertNull(store.get(c.id)!!.hostKey)
            assertTrue(store.secrets(c.id).isEmpty)
        }
    }

    /** Getting the real fingerprint from the server's administrator can take any time. */
    @Test fun hostKeyQuestionHasNoTimeLimit() = runBlocking {
        for (answer in listOf(PromptAnswer.Accept, PromptAnswer.Cancel)) {
            val question = RemotePrompt.TrustHostKey(RemotePrompts.nextId(), "label", conn.address, "ssh-ed25519", "abc")
            withTimeout(5000) {
                // With this limit any other question ends at once.
                val reply = async(Dispatchers.IO) { withRemoteCancellation { RemotePrompts.ask(question, timeoutMinutes = 0) } }
                assertEquals(question, RemotePrompts.pending.first { it.isNotEmpty() }.single())
                RemotePrompts.answer(question.id, answer)
                assertEquals(answer, reply.await())
                assertTrue(RemotePrompts.pending.value.isEmpty())
            }
        }
    }

    @Test fun deletingTheConnectionEndsItsHostKeyQuestion() = runBlocking {
        store.save(conn.copy(protocol = Protocol.SFTP, username = "me"))
        val c = store.get(conn.id)!!
        val pool = SessionPool(store::get, creds, scheduleReaper = false, opener = {
            creds.trustNewHostKey(it, TrustedHostKey("ssh-ed25519", "abc"))
            error("The question ended like an answered one")
        })
        store.onChanged = { old, _ -> if (old != null) pool.invalidate(old) }
        try {
            withTimeout(5000) {
                val failure = async(Dispatchers.IO) {
                    withRemoteCancellation {
                        runCatching { pool.use(root.copy(fingerprint = c.fingerprint)) { fail("Unexpected session") } }.exceptionOrNull()
                    }
                }
                RemotePrompts.pending.first { it.isNotEmpty() }
                store.delete(c.id)
                assertTrue(failure.await() is CancellationException)
                assertTrue(RemotePrompts.pending.value.isEmpty())
            }
        } finally { pool.shutdown() }
    }

    @Test fun concurrentTrustPromptsDoNotOverwriteTheFirstPin() = runBlocking {
        store.save(conn.copy(protocol = Protocol.SFTP, username = "me"))
        val c = store.get(conn.id)!!
        val pin = TrustedHostKey("ssh-ed25519", "first")
        withTimeout(5000) {
            val first = async(Dispatchers.IO) { creds.trustNewHostKey(c, pin) }
            val prompt = RemotePrompts.pending.first { it.isNotEmpty() }.single()
            val other = async(Dispatchers.IO) { creds.trustNewHostKey(c, pin.copy(fingerprint = "second")) }
            RemotePrompts.answer(prompt.id, PromptAnswer.Accept)
            assertTrue(first.await())
            assertFalse(other.await())
            assertEquals(0, RemotePrompts.trustGateCount)
            assertEquals(pin, store.get(conn.id)?.hostKey)
            assertTrue(RemotePrompts.pending.value.isEmpty())
        }
    }

    @Test fun stalePromptAnswerAfterEditIsRefused() = runBlocking {
        store.save(conn.copy(protocol = Protocol.SFTP, username = "me"))
        val c = store.get(conn.id)!!
        withTimeout(5000) {
            val result = async(Dispatchers.IO) { creds.trustNewHostKey(c, TrustedHostKey("ssh-ed25519", "old")) }
            val prompt = RemotePrompts.pending.first { it.isNotEmpty() }.single()
            store.save(c.copy(host = "new"))
            RemotePrompts.answer(prompt.id, PromptAnswer.Accept)
            assertFalse(result.await())
            assertNull(store.get(c.id)?.hostKey)
        }
    }

    @Test fun cancellingStalledSshHandshakeClosesSocket() = runBlocking {
        Ssh.ensureCrypto()
        ServerSocket().use { server ->
            server.bind(InetSocketAddress("127.0.0.1", 0))
            server.soTimeout = 10000
            val c = conn.copy(protocol = Protocol.SFTP, username = "me", port = server.localPort)
            val pool = SessionPool({ c }, creds)
            try {
                val job = launch(Dispatchers.IO) {
                    withRemoteCancellation {
                        runCatching { pool.use(root.copy(fingerprint = c.fingerprint)) { fail("Unexpected session") } }
                    }
                }
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    withTimeout(5000) { job.cancelAndJoin() }
                    assertEquals(-1, socket.getInputStream().apply { readBytes() }.read())
                }
            } finally { pool.shutdown() }
        }
    }

    @Test fun cancellationUnblocksReadAfterResponseHeaders() = runBlocking {
        val ready = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                it.requestBody.readBytes()
                it.sendResponseHeaders(207, 0)
                it.responseBody.write("<multistatus xmlns=\"DAV:\">".toByteArray())
                it.responseBody.flush()
                ready.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }
        server.start()
        val pool = SessionPool({ conn }, creds, opener = { session(server.address.port) })
        try {
            val job = launch(Dispatchers.IO) {
                withRemoteCancellation { runCatching { RemoteFileSystem(pool).list(root) } }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            withTimeout(3000) { job.cancelAndJoin() }
            assertNull(pool.current(conn.id))
        } finally {
            release.countDown()
            server.stop(0)
            pool.shutdown()
        }
    }

    @Test fun cancellationUnblocksUploadWaitingForConfirmation() = runBlocking {
        val received = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                it.requestBody.readBytes()
                received.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }
        server.start()
        val pool = SessionPool({ conn }, creds, opener = { session(server.address.port) })
        try {
            val job = launch(Dispatchers.IO) {
                withRemoteCancellation {
                    runCatching {
                        RemoteFileSystem(pool).writeWithReceipt(root.copy(path = "/stage")) { it.write(1) }
                    }
                }
            }
            assertTrue(received.await(5, TimeUnit.SECONDS))
            withTimeout(3000) { job.cancelAndJoin() }
            assertNull(pool.current(conn.id))
        } finally {
            release.countDown()
            server.stop(0)
            pool.shutdown()
        }
    }

    @Test fun publishingNewProfileBeforeInvalidationDoesNotCancelItsOpeningOrLease() {
        store.save(conn)
        val edited = conn.copy(host = "edited")
        val location = root.copy(fingerprint = edited.fingerprint)
        lateinit var pool: SessionPool
        lateinit var previous: Connection
        pool = SessionPool(store::get, creds, opener = {
            if (it.host == "edited") pool.invalidate(previous)
            session()
        })
        try {
            val stream = pool.input(root, false) { "old".byteInputStream() }
            store.onChanged = { old, _ ->
                previous = old!!
                val acquired = pool.use(location) {
                    pool.invalidate(previous)
                    it
                }
                pool.invalidate(previous)
                assertSame(acquired, pool.current(conn.id))
            }
            store.save(edited)
            stream.close()
            assertTrue(pool.current(conn.id)!!.alive)
        } finally { pool.shutdown() }
    }

    @Test fun anEditThatChangesTheSignInOpensANewSession() {
        store.save(conn, Secrets("first"))
        val pool = SessionPool(store::get, creds, scheduleReaper = false, opener = { session() })
        Remote.init(store, creds, pool)
        fun current() = pool.use(root) { it }
        try {
            val first = current()
            store.save(conn.copy(label = "renamed"))
            assertSame(first, current())
            store.save(conn, Secrets("first"))
            assertSame(first, current())
            val held = pool.use(root) {
                store.save(conn, Secrets("second"))
                it
            }
            assertSame(first, held)
            val second = current()
            assertNotSame(first, second)
            assertFalse(first.alive)
            assertSame(second, current())
        } finally { pool.shutdown() }
    }

    @Test fun storeStaysUsableWhileAChangeDisposesASessionOnADeadServer() {
        val ssh = conn.copy(protocol = Protocol.SFTP, username = "me")
        val edits = listOf<Pair<String, (Connection) -> Unit>>(
            "save" to { store.save(it.copy(host = "edited")) },
            "edit" to { store.saveEdit(it, it.copy(host = "edited"), Secrets()) },
            "delete" to { store.delete(it.id) },
            "trust" to { check(store.trust(it, TrustedHostKey("ssh-ed25519", "abc"))) },
        )
        for ((name, edit) in edits) {
            store.delete(ssh.id)
            store.save(ssh)
            val profile = store.get(ssh.id)!!
            val closing = CountDownLatch(1)
            val release = CountDownLatch(1)
            store.onChanged = { _, _ ->
                closing.countDown()
                release.await(20, TimeUnit.SECONDS)
            }
            val worker = thread { edit(profile) }
            try {
                assertTrue(name, closing.await(5, TimeUnit.SECONDS))
                val other = CompletableFuture.supplyAsync { store.secrets(ssh.id) }
                assertTrue(name, other.get(5, TimeUnit.SECONDS).isEmpty)
            } finally {
                release.countDown()
                worker.join(5000)
                store.onChanged = { _, _ -> }
            }
        }
    }

    @Test fun editedProfileNeverReusesTheOldSessionWhileItsDisposalIsStuck() {
        val closing = CountDownLatch(1)
        val release = CountDownLatch(1)
        store.save(conn)
        val pool = SessionPool(store::get, creds, scheduleReaper = false, opener = { profile ->
            val real = session()
            if (profile.host != conn.host) real
            else object : ProtocolSession by real {
                override fun close() {
                    closing.countDown()
                    release.await(20, TimeUnit.SECONDS)
                    real.close()
                }
            }
        })
        store.onChanged = { old, _ -> if (old != null) pool.invalidate(old) }
        val edited = conn.copy(host = "edited")
        val old = pool.use(root) { it }
        val worker = thread { store.save(edited) }
        try {
            assertTrue(closing.await(5, TimeUnit.SECONDS))
            assertThrows(FsException::class.java) { pool.use(root) { fail("Old address is still usable") } }
            val location = root.copy(fingerprint = edited.fingerprint)
            val fresh = CompletableFuture.supplyAsync {
                store.secrets(conn.id)
                pool.use(location) { it }
            }.get(5, TimeUnit.SECONDS)
            assertNotSame(old, fresh)
            release.countDown()
            worker.join(5000)
            assertSame(fresh, pool.use(location) { it })
            assertTrue(fresh.alive)
            assertFalse(old.alive)
        } finally {
            release.countDown()
            pool.shutdown()
        }
    }

    @Test fun closingBeforeStartIsIdempotentAndPreventsConnection() {
        val t = SshShellTransport("id", null, "fingerprint", { error("Unexpected lookup") }, { creds })
        t.close()
        t.close()
        // A cancelled start reports a single exit without connecting.
        val exits = mutableListOf<Int>()
        t.start(80, 24, { _, _ -> }, { exits += it })
        assertEquals(listOf(-1), exits)
    }

    @Test fun terminalRefusesAnEditedOrUnboundConnectionBeforeConnecting() {
        val ssh = Connection("ssh", Protocol.SFTP, "label", "host-a.example", username = "me")
        val edited = ssh.copy(host = "host-b.example")
        assertNotEquals(ssh.fingerprint, edited.fingerprint)
        // A tab bound to host A must not open a terminal to host B, and an unbound tab gets none.
        for (expected in listOf(ssh.fingerprint, null)) {
            val t = SshShellTransport(ssh.id, null, expected, { edited }, { error("Unexpected credentials") })
            val error = assertThrows(FsException::class.java) { t.start(80, 24, { _, _ -> }, {}) }
            assertEquals(dev.muntedcrocodile.filexplorer.fs.FsError.INVALID, error.error)
            assertEquals("This connection changed. Reopen the folder to confirm the new server.", error.message)
            t.close()
        }
    }

    @Test fun trustGatesAreReclaimedAfterExceptionsAndConcurrentWaiters() {
        repeat(20) { index ->
            assertThrows(IllegalStateException::class.java) {
                RemotePrompts.withTrustLock(conn.copy(port = index + 1)) { error("abandoned") }
            }
        }
        assertEquals(0, RemotePrompts.trustGateCount)
    }

    @Test fun invalidateAndIdleReaperRespectExclusiveBorrowers() {
        val pool = SessionPool({ conn }, creds, idleMillis = 0, scheduleReaper = false, opener = { session() })
        try {
            lateinit var first: ProtocolSession
            lateinit var second: ProtocolSession
            pool.input(root, false) { first = it; "data".byteInputStream() }.use {
                pool.invalidate(conn.id)
                second = pool.use(root) { it }
                assertNotSame(first, second)
                assertTrue(first.alive)
            }
            assertFalse(first.alive)
            pool.use(root) {
                assertSame(second, it)
                pool.closeIdle()
                assertTrue(it.alive)
            }
            pool.closeIdle()
            assertFalse(second.alive)
        } finally { pool.shutdown() }
    }

    @Test fun connectionInvalidatedDuringOpenIsDisposedAndNeverPublished() {
        lateinit var stale: ProtocolSession
        lateinit var pool: SessionPool
        pool = SessionPool({ conn }, creds, opener = {
            session().also { stale = it; pool.invalidate(conn.id) }
        })
        assertThrows(FsException::class.java) { pool.use(root) { fail() } }
        assertFalse(stale.alive)
        assertNull(pool.current(conn.id))
        pool.shutdown()
    }

    @Test fun missingParentOnCreateNamesTheFolder() {
        val pool = SessionPool({ conn }, creds, scheduleReaper = false, opener = {
            object : ProtocolSession by session() {
                override fun createFile(path: String) = throw FsException(Failure.GONE, path)
                override fun mkdir(path: String) = throw FsException(Failure.GONE, path)
            }
        })
        try {
            val fs = RemoteFileSystem(pool)
            val parent = root.copy(path = "/gone")
            for (create in listOf(fs::createFile, fs::createDirectory)) {
                val error = assertThrows(FsException::class.java) { create(parent, "new") }
                assertEquals(Failure.GONE.text("/gone"), error.userMessage)
            }
        } finally { pool.shutdown() }
    }

    @Test fun staleOrUnboundLocationsFailBeforeAcquisition() {
        val pool = SessionPool({ conn.copy(username = "other") }, creds, opener = { error("Unexpected connection") })
        for (loc in listOf(root, root.copy(fingerprint = null))) {
            assertThrows(FsException::class.java) { RemoteFileSystem(pool).delete(loc) }
        }
        pool.shutdown()
    }
}
