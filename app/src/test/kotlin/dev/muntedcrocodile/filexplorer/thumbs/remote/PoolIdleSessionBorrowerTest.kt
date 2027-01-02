// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.ConnectionStore
import dev.muntedcrocodile.filexplorer.remote.HttpAuth
import dev.muntedcrocodile.filexplorer.remote.ProtocolSession
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.RemoteCancellation
import dev.muntedcrocodile.filexplorer.remote.RemotePrompts
import dev.muntedcrocodile.filexplorer.remote.RemoteStat
import dev.muntedcrocodile.filexplorer.remote.SecretKind
import dev.muntedcrocodile.filexplorer.remote.Secrets
import dev.muntedcrocodile.filexplorer.remote.SessionPool
import dev.muntedcrocodile.filexplorer.remote.Ssh
import dev.muntedcrocodile.filexplorer.remote.TrustedHostKey
import dev.muntedcrocodile.filexplorer.remote.httpChain
import dev.muntedcrocodile.filexplorer.remote.httpReply
import dev.muntedcrocodile.filexplorer.thumbs.DiskThumbCache
import dev.muntedcrocodile.filexplorer.thumbs.FakeCodec
import dev.muntedcrocodile.filexplorer.thumbs.LifoLimiter
import dev.muntedcrocodile.filexplorer.thumbs.MemoryThumbCache
import dev.muntedcrocodile.filexplorer.thumbs.NoThumbnailYet
import dev.muntedcrocodile.filexplorer.thumbs.ThumbLoaders
import dev.muntedcrocodile.filexplorer.thumbs.ThumbRequest
import dev.muntedcrocodile.filexplorer.thumbs.ThumbState
import dev.muntedcrocodile.filexplorer.thumbs.ThumbnailPipeline
import dev.muntedcrocodile.filexplorer.thumbs.loadOf
import dev.muntedcrocodile.filexplorer.thumbs.sources.ThumbKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import net.schmizz.sshj.common.DisconnectReason
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.userauth.UserAuthException
import okhttp3.Credentials
import okhttp3.Request
import okhttp3.Response
import kotlin.coroutines.CoroutineContext

/** The real store, pool and prompt-free credentials, with protocol sessions faked at the opener. */
class PoolIdleSessionBorrowerTest {
    @get:Rule val tmp = TemporaryFolder()

    private val pin = TrustedHostKey("ssh-ed25519", "SHA256:abc")
    private val profile = Connection("a", Protocol.SFTP, "server", "host", username = "me", hostKey = pin)
    private val store by lazy { ConnectionStore(File(tmp.root, "conn"), File(tmp.root, "nb"), null) }
    private val files = ConcurrentHashMap<String, FakeFile>()
    private val opened = AtomicInteger()
    private val sessions = mutableListOf<FakeSession>()

    /** [lookup] stands for the request that looks a file up, [download] for the one that then opens it. */
    private inner class FakeSession(
        private val lookup: (String) -> Unit = {},
        private val download: (String) -> Unit = {},
    ) : ProtocolSession {
        @Volatile override var alive = true
        @Volatile var aborted = false
        val streams = mutableListOf<FakeStream>()
        private fun find(path: String): FakeFile {
            lookup(path)
            return files[path] ?: throw FsException(FsError.NOT_FOUND, "Not found: $path")
        }
        override fun openInput(path: String, offset: Long): InputStream =
            find(path).also { download(path) }.open(offset).also { synchronized(streams) { streams += it } }
        override fun abort() { aborted = true; close() }
        override fun close() { alive = false; synchronized(streams) { streams.forEach { it.close() } } }
        override fun list(path: String): List<RemoteStat> = emptyList()
        override fun stat(path: String): RemoteStat {
            val file = find(path)
            return RemoteStat(path, path.substringAfterLast('/'), EntryType.FILE, size = file.data.size.toLong())
        }
        override fun openOutput(path: String): OutputStream = throw AssertionError("thumbnails never write")
        override fun mkdir(path: String) = throw AssertionError("thumbnails never write")
        override fun createFile(path: String) = throw AssertionError("thumbnails never write")
        override fun delete(path: String) = throw AssertionError("thumbnails never write")
        override fun rename(from: String, to: String) = throw AssertionError("thumbnails never write")
        override fun capabilities() = Capabilities()
    }

    /** What the fake SSH server accepts, and how many passwords it has been sent. */
    @Volatile private var serverPassword = "pw"
    private val submissions = AtomicInteger()

    /** A password that is on its way: the server has it and waits with its answer. */
    private class HeldPassword {
        private val sent = CountDownLatch(1)
        private val answer = CountDownLatch(1)
        fun awaitSent() = assertTrue(sent.await(5, TimeUnit.SECONDS))
        fun answer() = answer.countDown()

        /** On the server's side. */
        fun hold() {
            sent.countDown()
            if (!answer.await(10, TimeUnit.SECONDS)) throw AssertionError("never answered")
        }
    }

    /**
     * Server side of SSH password and keyboard-interactive sign-in, driven by the real [Ssh.passwordLogin].
     * With [maxAuthTries] it drops the connection after one wrong password.
     */
    private inner class FakeServer(private val maxAuthTries: Boolean = false, private val held: HeldPassword? = null) : Ssh.PasswordAuth {
        @Volatile override var connected = true
        override val partial = false
        override val allowed = listOf("password", "keyboard-interactive")
        override fun authenticate(method: String, exchange: Ssh.PasswordExchange) {
            if (method == "none") throw UserAuthException("methods")
            submissions.incrementAndGet()
            val right = exchange.password() == serverPassword
            held?.hold()
            if (right) return
            connected = !maxAuthTries
            throw UserAuthException("rejected")
        }
    }

    /** Holds the SSH server's answer to the next sign-in's password. */
    private fun holdSshPassword() = HeldPassword().also { held -> login = { c -> Ssh.passwordLogin(c, creds, FakeServer(held = held)) } }

    /** Holds the WebDAV server's answer to the first password. */
    private fun holdWebDavPassword() = HeldPassword().also { dav.onPassword = it::hold }

    private val creds by lazy { PromptFreeCredentials(store) }
    /** Before sign-in (DNS, TCP, TLS). */
    @Volatile private var connect: (Connection) -> Unit = {}
    /** The protocol sign-in; by default the real SSH password sign-in against [FakeServer]. */
    @Volatile private var login: (Connection) -> Unit = { c -> Ssh.passwordLogin(c, creds, FakeServer()) }

    /** The WebDAV server behind [Protocol.WEBDAV] connections. */
    private val dav = DavServer()
    private val davConn = Connection("dav", Protocol.WEBDAV, "dav", "dav.example", username = "me")

    /** A WebDAV server with an anonymous base folder, asked through the app's real [HttpAuth]. */
    private inner class DavServer {
        @Volatile var password = "pw"
        /** Paths that need the password. */
        @Volatile var protects: (String) -> Boolean = { it.startsWith("/m") }
        /** Paths that need the password only to download the file, not to look it up. */
        @Volatile var protectsDownloads: (String) -> Boolean = { false }
        /** Paths it refuses to everyone, without asking for a password. */
        @Volatile var forbids: (String) -> Boolean = { false }
        /** Its answer to a wrong password; null drops the connection. */
        @Volatile var toWrong: Int? = 401
        /** Runs when a request with the password has arrived, before the answer. */
        @Volatile var onPassword: () -> Unit = {}
        /** Runs when a request without the password has arrived for a path, before the answer. */
        @Volatile var onAnonymous: (String) -> Unit = {}
        /** How many of the next requests find the connection closed and never arrive. */
        val drops = AtomicInteger()
        /** Requests that carried a password, and those that carried a wrong one. */
        val passwords = AtomicInteger()
        val wrong = AtomicInteger()

        /** Like `WebDavSession.open`: takes the password first, then looks at the base folder. */
        fun connect(c: Connection): FakeSession {
            val auth = HttpAuth(c.username, creds.secret(c, SecretKind.PASSWORD, retry = false), c.host, c.port,
                onAuthenticated = { creds.authenticated(c) }, onSending = { creds.sendingPassword(c) })
            ask(auth, c, "/")
            return FakeSession(lookup = { ask(auth, c, it) }, download = { if (protectsDownloads(it)) ask(auth, c, it, download = true) })
        }

        private fun ask(auth: HttpAuth, c: Connection, path: String, download: Boolean = false) {
            val request = Request.Builder().url("https://${c.host}$path").build()
            fun send(): Int = try {
                auth.intercept(httpChain(request) { answer(it, c, path, download) }).code
            } catch (e: IOException) {
                throw FsException(FsError.DISCONNECTED, "The connection failed", e)
            }
            var code = send()
            // OkHttp's authenticator: learn the scheme from the challenge and try once more.
            if (code == 401 && auth.learn(httpReply(request, 401).challenges())) code = send()
            when (code) {
                401 -> throw FsException(FsError.AUTH, "HTTP 401")
                403 -> throw FsException(FsError.ACCESS_DENIED, "HTTP 403")
                429, 503 -> throw FsException(FsError.IO, "HTTP $code")
            }
        }

        private fun answer(request: Request, c: Connection, path: String, download: Boolean): Response {
            if (drops.getAndUpdate { maxOf(0, it - 1) } > 0) throw IOException("connection closed")
            val given = request.header("Authorization")
            val right = given == Credentials.basic(c.username, password, Charsets.UTF_8)
            if (given != null) {
                passwords.incrementAndGet()
                if (!right) wrong.incrementAndGet()
                onPassword()
            } else onAnonymous(path)
            val code = when {
                forbids(path) -> 403
                given != null && !right -> toWrong ?: throw IOException("connection dropped")
                given == null && (protects(path) || download) -> 401
                path != "/" && files[path] == null -> 404
                else -> 207
            }
            return httpReply(request, code)
        }
    }

    /**
     * Thumbnail pool whose opener connects ([connect]), signs in ([login]) and reports success like
     * `Ssh.connect`. WebDAV connections go to [dav], which reports for itself.
     */
    private fun pool(): SessionPool =
        SessionPool(store::get, creds, scheduleReaper = false, opener = { c ->
            opened.incrementAndGet()
            maxInSignIn.accumulateAndGet(inSignIn.incrementAndGet(), ::maxOf)
            signingInIds += c.id
            try {
                connect(c)
                val session = if (c.protocol == Protocol.WEBDAV) dav.connect(c) else {
                    login(c)
                    creds.authenticated(c)
                    FakeSession()
                }
                session.also { synchronized(sessions) { sessions += it } }
            } finally {
                signingInIds -= c.id
                inSignIn.decrementAndGet()
            }
        })

    /** Sign-ins (openers) running now, the most at once, and for which connections. */
    private val inSignIn = AtomicInteger()
    private val maxInSignIn = AtomicInteger()
    private val signingInIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun borrower(pool: SessionPool = pool(), signInMillis: Long = RemoteThumbFetcher.DEADLINE_MILLIS) =
        PoolIdleSessionBorrower(PoolThumbSessions(store, pool, creds), signInMillis, backoff = ConnectBackoff(now = clock::get))

    /** The connect backoff's clock, in ms; tests move it past the backoff by hand. */
    private val clock = AtomicLong()
    private fun backoffEnds() { clock.addAndGet(ConnectBackoff.BACKOFF_MILLIS) }

    /** Blocks the opener until the attempt's own cancellation scope fires, as a stalled socket would. */
    private fun stall(aborted: CountDownLatch = CountDownLatch(1)) {
        val released = CountDownLatch(1)
        RemoteCancellation.current!!.onCancel { released.countDown() }
        if (!released.await(10, TimeUnit.SECONDS)) throw AssertionError("never aborted")
        aborted.countDown()
        throw java.net.SocketException("Socket closed")
    }

    private val codec = dev.muntedcrocodile.filexplorer.thumbs.FakeCodec()
    private val bitmaps = object : RemoteDecoders<android.graphics.Bitmap> {
        override fun imageSize(bytes: ByteArray): Pair<Int, Int>? = null
        override fun decodeImage(bytes: ByteArray, px: Int, orientation: Int) = codec.bitmap()
        override fun decodeFile(kind: ThumbKind, file: File, px: Int) = codec.bitmap()
        override fun videoFrame(source: BlockReader, px: Int) = codec.bitmap()
    }

    private fun bitmapFetcher(b: IdleSessionBorrower = borrower()) = RemoteThumbFetcher(b, JobPressure(jobs), bitmaps,
        PrivateTempFiles(File(tmp.root, "thumbs-tmp")), limiter = limiter)

    private val jobs = MutableStateFlow<List<JobSnapshot>>(emptyList())
    private val limiter = LifoLimiter(RemoteThumbFetcher.MAX_PARALLEL)
    private val decoders = object : RemoteDecoders<String> {
        override fun imageSize(bytes: ByteArray): Pair<Int, Int>? = null
        override fun decodeImage(bytes: ByteArray, px: Int, orientation: Int) = "image:${bytes.size}"
        override fun decodeFile(kind: ThumbKind, file: File, px: Int) = "${kind.name.lowercase()}:${file.length()}"
        override fun videoFrame(source: BlockReader, px: Int): String? = null
    }

    private fun fetcher(b: IdleSessionBorrower, deadlineMillis: Long = RemoteThumbFetcher.DEADLINE_MILLIS) =
        RemoteThumbFetcher(b, JobPressure(jobs), decoders, PrivateTempFiles(File(tmp.root, "thumbs-tmp")), deadlineMillis, limiter)

    private val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun stop() = background.cancel()

    /** PDF tiles of one connection, each of a new [FakeFile] under that name. Null for a file that is gone. */
    private inner class Tiles(val fetcher: RemoteThumbFetcher<String>, private val conn: Connection = profile, private val px: Int = 64) {
        fun on(other: Connection) = Tiles(fetcher, other, px)
        fun at(px: Int) = Tiles(fetcher, conn, px)

        private suspend fun fetch(name: String, file: FakeFile?): String? {
            val tile = entry(name, file?.data ?: bytes(100), conn = conn)
            if (file == null) files.remove("/m/$name") else files["/m/$name"] = file
            return fetcher.fetch(tile, px)
        }

        /** Starts a tile that the test holds up or cancels. */
        fun start(name: String, file: FakeFile? = FakeFile(bytes(100))): Deferred<String?> = background.async { fetch(name, file) }

        /** Starts a tile of [size] bytes and returns once the server is being read, which stops there until [gate] opens. */
        fun reading(name: String, size: Int, gate: CountDownLatch): Deferred<String?> {
            val file = FakeFile(bytes(size)).also { it.gate = gate }
            return start(name, file).also { assertTrue(file.reading.await(5, TimeUnit.SECONDS)) }
        }

        suspend fun shows(name: String, size: Int = 100) = start(name, FakeFile(bytes(size))).shows(size)
        suspend fun icon(name: String, file: FakeFile? = FakeFile(bytes(100))) = start(name, file).icon()

        /** The tile fails with [error]; for null it is an icon. */
        suspend fun fails(name: String, error: FsError?, file: FakeFile? = FakeFile(bytes(100))) {
            val got = try { icon(name, file); null } catch (e: FsException) { e.error }
            assertEquals(name, error, got)
        }

        suspend fun timesOut(name: String, file: FakeFile? = FakeFile(bytes(100))) {
            try { icon(name, file); fail(name) } catch (e: ThumbFetchTimeout) { /* Failed */ }
        }
    }

    private suspend fun Deferred<String?>.shows(size: Int = 100) = assertEquals("pdf:$size", withTimeout(10_000) { await() })
    private suspend fun Deferred<String?>.icon() = assertNull(withTimeout(10_000) { await() })
    private suspend fun Deferred<String?>.ended() = withTimeout(10_000) { join() }

    /** A file whose open fails with [error] the first [times] times. */
    private fun failingOpen(error: FsError, times: Int = 1) = object : FakeFile(bytes(100)) {
        private val left = AtomicInteger(times)
        override fun open(offset: Long): FakeStream =
            if (left.getAndDecrement() > 0) throw FsException(error, "Could not open") else super.open(offset)
    }

    private fun location(path: String, conn: Connection = profile) = Location.Remote(conn.id, path, conn.address, conn.fingerprint)

    private fun entry(name: String, data: ByteArray, reported: Long = data.size.toLong(), conn: Connection = profile): Entry {
        files["/m/$name"] = FakeFile(data)
        return Entry(location("/m/$name", conn), name, EntryType.FILE, size = reported)
    }

    /** Saves the password and returns the tiles of the SFTP connection. */
    private fun signedIn(password: String = "pw", borrower: PoolIdleSessionBorrower = borrower(), deadlineMillis: Long = RemoteThumbFetcher.DEADLINE_MILLIS): Tiles {
        store.save(profile, Secrets(password = password))
        return Tiles(fetcher(borrower, deadlineMillis))
    }

    /** As [signedIn] for the WebDAV connection. */
    private fun signedInDav(password: String = "pw", borrower: PoolIdleSessionBorrower = borrower()): Tiles {
        store.save(davConn, Secrets(password = password))
        return Tiles(fetcher(borrower), davConn)
    }

    private fun assertNoPrompts() = assertTrue(RemotePrompts.pending.value.isEmpty())

    private suspend fun until(what: String, condition: () -> Boolean) {
        try { withTimeout(5000) { while (!condition()) delay(5) } } catch (e: CancellationException) { throw AssertionError("Timed out waiting for $what") }
    }

    @Test fun missingFingerprintOpensNothing() = runBlocking {
        signedIn()
        val e = entry("a.pdf", bytes(100))
        val legacy = e.copy(location = (e.location as Location.Remote).copy(fingerprint = null))
        assertNull(fetcher(borrower()).fetch(legacy, 64))
        assertEquals(0, opened.get())
    }

    @Test fun changedEndpointOpensNothingAndSendsNoSecret() = runBlocking {
        signedIn()
        val e = entry("a.pdf", bytes(100))
        store.save(profile.copy(host = "elsewhere"))
        assertNull(fetcher(borrower()).fetch(e, 64))
        assertEquals(0, opened.get())
        assertEquals(0, submissions.get())
    }

    @Test fun nothingUsableSavedMeansIconWithoutConnecting() = runBlocking {
        store.save(profile) // no password saved or typed this session
        assertNull(withTimeout(5000) { fetcher(borrower()).fetch(entry("a.pdf", bytes(100)), 64) })
        // SFTP without a pinned host key would need the trust prompt: not even a connection.
        store.save(profile.copy(hostKey = null), Secrets(password = "pw"))
        val unpinned = entry("b.pdf", bytes(100), conn = profile.copy(hostKey = null))
        assertNull(withTimeout(5000) { fetcher(borrower()).fetch(unpinned, 64) })
        assertEquals(0, opened.get())
        assertNoPrompts()
    }

    @Test fun aRefusedSecretIsNeverRetriedUntilTheCredentialsChange() = runBlocking {
        val f = signedIn("stale")
        serverPassword = "changed-on-the-server"
        // Scrolling over many tiles: one sign-in, which sends the password once per method.
        for (i in 1..25) f.icon("t$i.pdf")
        assertEquals(1, opened.get())
        assertEquals(2, submissions.get())
        // Rescrolling, revisiting and Refresh-driven reloads still never sign in again. Nor does another size.
        for (i in 1..25) f.at(128).icon("t$i.pdf")
        assertEquals(1, opened.get())
        assertNoPrompts()
        assertEquals("stale", store.secrets(profile.id).password) // thumbnails never forget a secret
        // The user enters the new password: exactly one new attempt, which succeeds.
        store.remember(profile.id, Secrets(password = "changed-on-the-server"))
        for (i in 1..25) f.shows("t$i.pdf")
        assertEquals(2, opened.get()) // later tiles reuse the idle session
        assertEquals(3, submissions.get())
    }

    @Test fun aWrongNewSecretIsTriedOnceThenRefusedAgain() = runBlocking {
        val f = signedIn("stale")
        serverPassword = "right"
        f.icon("a.pdf")
        store.remember(profile.id, Secrets(password = "also-wrong"))
        repeat(10) { f.icon("b$it.pdf") }
        assertEquals(2, opened.get())
        assertEquals(4, submissions.get())
    }

    @Test fun promptFreeCredentialsNeverAskOrForget() {
        store.save(profile, Secrets(password = "pw"))
        val creds = PromptFreeCredentials(store)
        assertEquals("pw", creds.secret(profile, SecretKind.PASSWORD, retry = false))
        for (call in listOf<() -> Unit>(
            { creds.secret(profile, SecretKind.PASSWORD, retry = true) },
            { creds.secret(profile, SecretKind.PRIVATE_KEY, retry = false) },
            { creds.secret(profile, SecretKind.PASSPHRASE, retry = false) },
            { creds.secret(profile.copy(host = "elsewhere"), SecretKind.PASSWORD, retry = false) }, // another identity's secret
        )) {
            try { call(); fail() } catch (e: FsException) { assertEquals(FsError.AUTH, e.error) }
        }
        assertFalse(creds.trustNewHostKey(profile, TrustedHostKey("ssh-ed25519", "SHA256:new")))
        creds.rejected(profile, SecretKind.PASSWORD)
        assertEquals("pw", store.secrets(profile.id).password)
        assertNoPrompts()
    }

    @Test fun twoParallelFetchesOnOneConnectionBothCompleteOnOneSession() = runBlocking {
        val f = signedIn()
        val gate = CountDownLatch(1)
        val one = f.reading("a.pdf", 3000, gate)
        val two = f.start("b.pdf", FakeFile(bytes(4000)))
        // The waiting fetch holds no app-wide slot: another connection can still load.
        f.on(saved("b")).shows("c.pdf", 500)
        assertFalse(two.isCompleted) // waits for its connection, not an icon
        assertEquals(1, limiter.running)
        gate.countDown()
        one.shows(3000)
        two.shows(4000)
        assertEquals(2, opened.get()) // one per connection; the second fetch on "a" reused its idle session
    }

    @Test fun pressureMidFetchAbortsTheSessionAndRequeues() = runBlocking {
        val f = signedIn()
        val gate = CountDownLatch(1)
        val one = f.reading("a.pdf", 3000, gate)
        jobs.value = listOf(jobOn(profile.id))
        until("the session to be aborted") { sessions.first().aborted }
        until("the slot to be released") { limiter.running == 0 }
        assertFalse(one.isCompleted) // Loading, not Failed
        gate.countDown()
        jobs.value = emptyList()
        one.shows(3000)
        assertEquals(2, opened.get()) // the aborted session was discarded, not reused
    }

    @Test fun aSettingsChangeStopsTheInFlightReadAndRequeues() = runBlocking {
        val b = borrower()
        val gate = CountDownLatch(1)
        val one = signedIn(borrower = b).reading("a.pdf", 3000, gate)
        b.interrupt(profile.id)
        until("the session to be aborted") { sessions.first().aborted }
        gate.countDown()
        one.shows(3000)
        assertEquals(2, opened.get())
    }

    @Test fun aSettingsChangeAtTheStartOfAFetchIsNotLost() = runBlocking {
        signedIn()
        val b = borrower()
        val target = location("/m/a.pdf")
        // Runs each coroutine as soon as it is started, so the fetch cannot begin any earlier.
        val atOnce = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
        }
        try {
            withContext(atOnce) { b.withIdleSession(target) { b.interrupt(profile.id) } }
            fail("The change was lost")
        } catch (e: SessionChanged) { /* the fetch re-queues */ }
    }

    @Test fun cancellationAbortsTheSession() = runBlocking {
        val one = signedIn().reading("a.pdf", 3000, CountDownLatch(1))
        one.cancel()
        one.ended()
        assertTrue(one.isCancelled)
        assertTrue(sessions.single().aborted)
        assertEquals(0, limiter.running)
    }

    @Test fun aTimedOutFetchDropsItsSession() = runBlocking {
        val f = signedIn(deadlineMillis = 300)
        f.timesOut("slow.pdf", FakeFile(bytes(5000)).also { it.dripMillis = 20 })
        f.shows("next.pdf")
        assertEquals(2, opened.get()) // the dripping session was not reused
    }

    @Test fun capIsEnforcedEndToEnd() = runBlocking {
        signedIn()
        val e = entry("big.png", bytes(400_000), reported = 100_000)
        try { fetcher(borrower()).fetch(e, 64); fail() } catch (ex: ThumbFetchException) { assertEquals(CappedReader.OVER_REPORTED, ex.message) }
        assertTrue(File(tmp.root, "thumbs-tmp").listFiles().isNullOrEmpty())
    }

    @Test fun missingFileFailsInsteadOfIcon() = runBlocking {
        signedIn().fails("gone.pdf", FsError.NOT_FOUND, file = null)
    }

    /** Through the real pipeline: a refused tile is an Icon, and neither revisiting nor Refresh signs in again. */
    @Test fun pipelineRefreshAfterARefusalMakesNoSecondAttempt() = runBlocking {
        signedIn("stale")
        serverPassword = "right"
        val source = RemoteThumbnailSource(bitmapFetcher(), RemoteThumbScopes(File(tmp.root, "scopes.json")), store::matches)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val pipeline = ThumbnailPipeline(
            MemoryThumbCache(1_000_000, codec::byteCount), null, scope, ThumbLoaders({ null }, { null }, source::load))
        val tiles = (1..6).map { entry("t$it.pdf", bytes(100)) }
        fun showAll() = tiles.map { pipeline.request(it, 64) }
        suspend fun settle(requests: List<ThumbRequest>) {
            until("tiles to settle") { requests.all { it.state.value is ThumbState.Icon } }
            requests.forEach { it.release() }
        }
        settle(showAll())
        assertEquals(1, opened.get())
        pipeline.retryFailed() // Refresh
        settle(showAll())
        assertEquals(1, opened.get())
        assertEquals(2, submissions.get())
        scope.cancel()
    }

    /** Its sign-ins and its fetches may take 300 ms. */
    private fun signedInWithShortDeadline() = signedIn(borrower = borrower(signInMillis = 300), deadlineMillis = 300)

    // ---- the deadline covers connect, sign-in and open ----

    @Test fun aConnectStallingBeforeSignInIsAbortedByTheDeadline() = runBlocking {
        val f = signedInWithShortDeadline()
        val aborted = CountDownLatch(1)
        connect = { stall(aborted) }
        f.timesOut("a.pdf")
        assertTrue(aborted.await(5, TimeUnit.SECONDS))
        until("the aborted sign-in to end") { inSignIn.get() == 0 }
        assertEquals(0, submissions.get())
        // No secret was sent: after the backoff the next tile may connect again.
        connect = {}
        backoffEnds()
        f.shows("b.pdf")
        assertEquals(2, opened.get())
    }

    @Test fun aSignInStallingAfterThePasswordIsAbortedAndCountsAsARefusal() = runBlocking {
        val f = signedInWithShortDeadline()
        val aborted = CountDownLatch(1)
        login = { c -> creds.secret(c, SecretKind.PASSWORD, retry = false); submissions.incrementAndGet(); stall(aborted) }
        f.timesOut("a.pdf")
        assertTrue(aborted.await(5, TimeUnit.SECONDS))
        until("the aborted sign-in to end") { inSignIn.get() == 0 }
        repeat(5) { f.icon("b$it.pdf") }
        assertEquals(1, opened.get())
        assertEquals(1, submissions.get())
    }

    @Test fun anOpenStallingBeforeTheBodyIsAbortedByTheDeadline() = runBlocking {
        val f = signedInWithShortDeadline()
        f.timesOut("headers.pdf", stallingOpen(CountDownLatch(1)))
        assertEquals(0, limiter.running)
        assertTrue(sessions.single().aborted)
        // Signed in fine, so this is not a refusal: the next tile gets a fresh session.
        f.shows("next.pdf")
        assertEquals(2, opened.get())
    }

    // ---- any failure once a secret went out is a refusal ----

    @Test fun sshMaxAuthTriesDisconnectIsARefusal() = runBlocking {
        val f = signedIn("stale")
        serverPassword = "right"
        login = { c -> Ssh.passwordLogin(c, creds, FakeServer(maxAuthTries = true)) }
        f.fails("t1.pdf", FsError.IO)
        for (i in 1..25) f.icon("t$i.pdf")
        assertEquals(1, opened.get())
        assertEquals(1, submissions.get())
        store.remember(profile.id, Secrets(password = "right"))
        f.shows("t1.pdf")
        assertEquals(2, opened.get())
        assertEquals(2, submissions.get())
    }

    @Test fun smbLockoutOrExpiredPasswordReportedAsAConnectionErrorIsARefusal() = runBlocking {
        for ((status, error) in listOf("STATUS_ACCOUNT_LOCKED_OUT" to FsError.IO, "STATUS_PASSWORD_EXPIRED" to FsError.DISCONNECTED)) {
            val conn = Connection(status, Protocol.SMB, "S", "host", username = "me", share = "data")
            store.save(conn, Secrets(password = "pw"))
            val before = opened.get()
            login = { c -> creds.secret(c, SecretKind.PASSWORD, retry = false); throw FsException(error, "The connection failed", IOException(status)) }
            val f = Tiles(fetcher(borrower()), conn)
            f.fails("s1.pdf", error)
            for (i in 1..10) f.icon("s$i.pdf")
            assertEquals(status, 1, opened.get() - before)
        }
    }

    @Test fun failuresBeforeTheAuthPhaseStayRetryable() = runBlocking {
        val f = signedIn()
        // DNS, TCP or TLS failed before any secret went out.
        connect = { throw FsException(FsError.DISCONNECTED, "Could not reach host", java.net.UnknownHostException("host")) }
        repeat(3) {
            f.fails("a$it.pdf", FsError.DISCONNECTED)
            backoffEnds()
        }
        assertEquals(3, opened.get())
        for (cause in listOf(java.net.ConnectException("refused"), javax.net.ssl.SSLHandshakeException("bad cert"))) {
            connect = { throw FsException(FsError.IO, "Could not connect", cause) }
            f.fails("w.pdf", FsError.IO)
            backoffEnds()
        }
        assertEquals(5, opened.get())
        connect = {}
        f.shows("ok.pdf")
        assertEquals(6, opened.get())
    }

    /** Both are reported as AUTH, like a refused password, but come before anything is sent. */
    @Test fun aBadCertificateOrHostKeyIsNotARefusal() = runBlocking {
        val certificate = javax.net.ssl.SSLHandshakeException("Trust anchor for certification path not found")
        val hostKey = TransportException(DisconnectReason.HOST_KEY_NOT_VERIFIABLE, "Could not verify the host key")
        for ((f, cause) in listOf(signedInDav() to certificate, signedIn() to hostKey)) {
            connect = { throw FsException(FsError.AUTH, "Not the expected server", cause) }
            val before = opened.get()
            for (i in 1..3) f.fails("a$i.pdf", FsError.AUTH) // one tile finds out, the others do not ask
            assertEquals(cause.message, before + 1, opened.get())
            connect = {}
            backoffEnds()
            f.shows("b.pdf")
        }
    }

    /** The same, when the session was lost and the tile's own fetch signs in again. */
    @Test fun aBadCertificateOnAnInlineReSignInIsNotARefusal() = runBlocking {
        val f = signedIn()
        f.shows("warm.pdf")
        connect = { throw FsException(FsError.AUTH, "Not trusted", javax.net.ssl.SSLHandshakeException("bad certificate")) }
        f.fails("a.pdf", FsError.AUTH, failingOpen(FsError.DISCONNECTED, times = Int.MAX_VALUE))
        connect = {}
        backoffEnds()
        f.shows("b.pdf")
    }

    @Test fun aMissingFileAfterSignInIsNotARefusal() = runBlocking {
        val f = signedInDav()
        f.fails("gone.pdf", FsError.NOT_FOUND, file = null)
        f.shows("here.pdf")
    }

    // ---- a sign-in whose secret went out finishes even if its tile is cancelled ----

    @Test fun aTileCancelledAfterAWrongPasswordWasSentStillMakesOneSignIn() = runBlocking {
        val f = signedIn("stale")
        serverPassword = "right"
        val password = holdSshPassword()
        val first = f.start("a.pdf")
        password.awaitSent()
        first.cancel() // scrolled away right after the password went out
        val rest = (1..25).map { f.start("t$it.pdf") }
        password.answer()
        for (tile in rest) tile.icon()
        for (it in 1..25) f.icon("again$it.pdf")
        assertEquals(1, opened.get())
        assertNoPrompts()
    }

    @Test fun aTileCancelledAfterARightPasswordWasSentLeavesTheSessionForTheNext() = runBlocking {
        val f = signedIn()
        val password = holdSshPassword()
        val first = f.start("a.pdf")
        password.awaitSent()
        first.cancel()
        val next = f.start("b.pdf", FakeFile(bytes(200)))
        password.answer()
        next.shows(200)
        assertEquals(1, opened.get())
    }

    @Test fun aTileCancelledBeforeAnySecretWentOutStopsItsSignIn() = runBlocking {
        val f = signedIn()
        val aborted = CountDownLatch(1)
        connect = { stall(aborted) }
        val first = f.start("a.pdf")
        until("the connect to start") { opened.get() == 1 }
        first.cancel()
        assertTrue(aborted.await(5, TimeUnit.SECONDS))
        assertEquals(0, submissions.get())
        connect = {}
        f.shows("b.pdf")
        assertEquals(2, opened.get())
    }

    // ---- sign-in sits outside the fetch slots, capped app-wide, keyed at its start ----

    private fun saved(id: String) = profile.copy(id = id).also { store.save(it, Secrets(password = "pw")) }
    private fun reading(name: String) = files["/m/$name"]?.reading?.count == 0L

    @Test fun aStalledSignInHoldsNoFetchSlotAndBlocksNoOtherConnection() = runBlocking {
        val f = signedIn()
        val others = listOf("b", "c", "d").map(::saved)
        val aborted = CountDownLatch(1)
        connect = { c -> if (c.id == profile.id) stall(aborted) }
        val stalled = f.start("a.pdf")
        until("a's sign-in to stall") { profile.id in signingInIds }
        val gate = CountDownLatch(1)
        val names = others.map { "${it.id}.pdf" }
        val fetches = others.zip(names).map { (c, name) -> f.on(c).start(name, FakeFile(bytes(1000)).also { it.gate = gate }) }
        until("two other connections to be reading") { names.count(::reading) == 2 }
        assertEquals(2, limiter.running) // both slots serve other connections while a's sign-in stalls
        delay(200)
        assertEquals(2, names.count(::reading)) // the 2-fetch cap still holds: the third waits
        assertEquals(2, limiter.running)
        assertTrue(profile.id in signingInIds)
        assertFalse(stalled.isCompleted)
        gate.countDown()
        for (fetch in fetches) fetch.shows(1000)
        stalled.cancel()
        assertTrue(aborted.await(5, TimeUnit.SECONDS))
    }

    @Test fun atMostTwoSignInsRunAppWide() = runBlocking {
        val f = signedIn()
        val all = listOf(profile) + listOf("b", "c", "d").map(::saved)
        val stalls = all.associate { it.id to CountDownLatch(1) }
        connect = { c -> stall(stalls.getValue(c.id)) }
        val fetches = all.associate { c -> c.id to f.on(c).start("${c.id}-x.pdf") }
        until("two sign-ins to start") { inSignIn.get() == 2 }
        delay(200)
        assertEquals(2, opened.get()) // the others wait for a sign-in slot, not for a connection
        // One ends (its tile scrolled away before any secret went out): the next one starts.
        val first = signingInIds.first()
        fetches.getValue(first).cancel()
        assertTrue(stalls.getValue(first).await(5, TimeUnit.SECONDS))
        until("a third sign-in to start") { opened.get() == 3 }
        assertEquals(2, maxInSignIn.get())
        fetches.values.forEach { it.cancel() }
        until("all sign-ins to end") { inSignIn.get() == 0 }
        assertEquals(2, maxInSignIn.get())
    }

    /** A session-settings change (host key, CA, signing …) lands while the password is out. */
    private suspend fun settingsChangeMidSignIn(savedPassword: String, save: Boolean, then: suspend (Tiles, Deferred<String?>) -> Unit) {
        val b = borrower()
        val f = signedIn(savedPassword, b)
        serverPassword = "right"
        val password = holdSshPassword()
        val tile = f.start("a.pdf")
        password.awaitSent()
        if (save) store.save(store.get(profile.id)!!.copy(hostKey = TrustedHostKey("ssh-ed25519", "SHA256:repinned")))
        b.reconnect(profile.id) // what RemoteThumbInvalidation does on that change
        password.answer()
        then(f, tile)
    }

    @Test fun aSettingsChangeMidSignInDoesNotRefuseARightPassword() = runBlocking {
        settingsChangeMidSignIn("right", save = false) { f, tile ->
            tile.shows() // re-queued, not an icon
            f.shows("b.pdf", 50)
        }
        assertEquals(2, opened.get()) // the old-settings session was dropped and replaced once
        assertEquals(2, submissions.get())
    }

    @Test fun aSettingsChangeMidSignInDoesNotResendAWrongPassword() = runBlocking {
        settingsChangeMidSignIn("stale", save = false) { f, tile ->
            tile.icon()
            for (i in 1..25) f.icon("t$i.pdf")
        }
        assertEquals(1, opened.get()) // its real outcome was recorded under the key it started with
    }

    @Test fun aSavedSettingsEditIsANewRevisionWithExactlyOneNewAttempt() = runBlocking {
        settingsChangeMidSignIn("stale", save = true) { f, tile ->
            tile.icon()
            for (i in 1..25) f.icon("t$i.pdf")
        }
        assertEquals(2, opened.get()) // the in-flight one (old revision) and one for the saved edit
        assertNoPrompts()
    }

    // ---- inline re-sign-in and INVALID ----

    @Test fun aTileCancelledDuringAnInlineReSignInAfterTheSecretWentOutIsARefusal() = runBlocking {
        val f = signedIn()
        f.shows("warm.pdf")
        assertEquals(1, opened.get())
        // The server changes the password and drops the idle session as the next fetch opens its
        // file, so pool.input signs in again inside that fetch.
        serverPassword = "rotated"
        val password = holdSshPassword()
        val tile = f.start("b.pdf", failingOpen(FsError.DISCONNECTED))
        password.awaitSent()
        tile.cancel() // scrolled away after the password went out
        password.answer()
        tile.ended()
        for (i in 1..25) f.icon("t$i.pdf")
        assertEquals(2, opened.get())
        assertNoPrompts()
    }

    // ---- WebDAV with an anonymous base folder: the password first goes out for a tile's own path ----

    /** A file whose open blocks (the GET is in flight) after [drops] lost connections. */
    private fun stallingOpen(opening: CountDownLatch, drops: Int = 0) = object : FakeFile(bytes(100)) {
        private val left = AtomicInteger(drops)
        override fun open(offset: Long): FakeStream {
            if (left.getAndDecrement() > 0) throw FsException(FsError.DISCONNECTED, "Connection lost")
            opening.countDown()
            stall()
            error("unreachable")
        }
    }

    @Test fun tilesCancelledMidOpenSendAWrongWebDavPasswordOnce() = runBlocking {
        val f = signedInDav("stale")
        val password = holdWebDavPassword()
        val first = f.start("a.pdf")
        password.awaitSent()
        first.cancel() // scrolled away with the password on its way
        first.ended()
        for (i in 1..5) { // each next tile finds that sign-in still running, and scrolls away too
            val tile = f.start("c$i.pdf")
            delay(20)
            tile.cancel()
            tile.ended()
        }
        password.answer()
        for (i in 1..25) f.icon("t$i.pdf")
        assertEquals(1, dav.wrong.get())
        assertEquals(1, opened.get())
        assertNoPrompts()
    }

    @Test fun aJobPreemptingATileMidOpenSendsAWrongWebDavPasswordOnce() = runBlocking {
        val f = signedInDav("stale")
        val password = holdWebDavPassword()
        val tile = f.start("a.pdf")
        password.awaitSent()
        jobs.value = listOf(jobOn(davConn.id))
        delay(50)
        password.answer()
        jobs.value = emptyList()
        tile.icon()
        for (i in 1..25) f.icon("t$i.pdf")
        assertEquals(1, dav.wrong.get())
    }

    private suspend fun assertSentOnce(answers: Map<Int?, FsError?>) {
        for ((status, error) in answers) {
            dav.toWrong = status
            val before = dav.wrong.get()
            val f = signedInDav("stale $status")
            f.fails("a.pdf", error)
            for (i in 1..25) f.icon("t$i.pdf")
            assertEquals("answer $status", 1, dav.wrong.get() - before)
        }
        assertNoPrompts()
    }

    private val otherAnswers = mapOf<Int?, FsError?>(403 to FsError.ACCESS_DENIED, 429 to FsError.IO, 503 to FsError.IO, null to FsError.DISCONNECTED)

    @Test fun aWrongWebDavPasswordAnsweredWithAnotherErrorOrADisconnectIsSentOnce() = runBlocking { assertSentOnce(otherAnswers) }

    /** Anyone may look files up, so the password first goes out in the tile's own fetch. */
    @Test fun aWrongPasswordThatOnlyDownloadsAskForIsSentOnce() = runBlocking {
        dav.protects = { false }
        dav.protectsDownloads = { true }
        assertSentOnce(mapOf<Int?, FsError?>(401 to null) + otherAnswers)
    }

    @Test fun aTileCancelledWhileItsDownloadSendsAWrongPasswordSendsItOnce() = runBlocking {
        val f = signedInDav("stale")
        dav.protects = { false }
        dav.protectsDownloads = { true }
        val password = holdWebDavPassword()
        val tile = f.start("a.pdf")
        password.awaitSent()
        tile.cancel()
        password.answer()
        tile.ended()
        for (i in 1..25) f.icon("t$i.pdf")
        assertEquals(1, dav.wrong.get())
    }

    /** Once the server has accepted the password, a lost connection is opened again as before. */
    @Test fun aRightPasswordThatOnlyDownloadsAskForSurvivesALostConnection() = runBlocking {
        val f = signedInDav()
        dav.protects = { false }
        dav.protectsDownloads = { true }
        f.shows("a.pdf")
        dav.drops.set(1)
        for (i in 1..5) f.shows("t$i.pdf")
        assertEquals(2, opened.get())
        assertEquals(0, dav.wrong.get())
    }

    @Test fun aNewWebDavPasswordReplacesTheOneInTheRefusedSession() = runBlocking {
        val f = signedInDav("stale")
        dav.toWrong = 403 // leaves the session itself alive
        f.fails("a.pdf", FsError.ACCESS_DENIED)
        f.icon("b.pdf")
        store.remember(davConn.id, Secrets(password = "pw"))
        f.shows("c.pdf")
        assertEquals(1, dav.wrong.get())
        assertEquals(2, opened.get())
    }

    @Test fun aRightWebDavPasswordIsNotRefusedWhenItsFirstTileIsCancelled() = runBlocking {
        val f = signedInDav()
        val password = holdWebDavPassword()
        val first = f.start("a.pdf")
        password.awaitSent()
        first.cancel()
        first.ended()
        password.answer()
        for (i in 1..5) f.shows("t$i.pdf")
        assertEquals(1, opened.get())
    }

    /** The session is already open and in use when a folder first asks for the password. */
    @Test fun aRightWebDavPasswordIsNotRefusedWhenALaterFolderAsksForIt() = runBlocking {
        val f = signedInDav()
        dav.protects = { "locked" in it }
        for (i in 1..3) f.shows("open$i.pdf")
        assertEquals(0, dav.passwords.get())
        val password = holdWebDavPassword()
        val tile = f.start("locked.pdf")
        password.awaitSent()
        tile.cancel()
        tile.ended()
        password.answer()
        for (i in 1..5) f.shows("locked$i.pdf")
        assertEquals(1, opened.get())
    }

    @Test fun aFileForbiddenToEveryoneIsNotARefusal() = runBlocking {
        val f = signedInDav()
        dav.protects = { false }
        dav.forbids = { "secret" in it }
        f.fails("secret.pdf", FsError.ACCESS_DENIED)
        f.shows("a.pdf")
        assertEquals(0, dav.passwords.get())
    }

    @Test fun aTileCancelledAfterAnAnonymousSignInIsNotARefusal() = runBlocking {
        val f = signedInDav()
        dav.protects = { false }
        val opening = CountDownLatch(1)
        val tile = f.start("a.pdf", stallingOpen(opening))
        assertTrue(opening.await(5, TimeUnit.SECONDS))
        tile.cancel() // scrolled away while its GET was in flight
        tile.ended()
        for (i in 1..5) f.shows("t$i.pdf")
        assertEquals(2, opened.get()) // only the aborted session was replaced
        assertEquals(0, dav.passwords.get())
    }

    @Test fun aJobPreemptingATileAfterAnAnonymousSignInIsNotARefusal() = runBlocking {
        val f = signedInDav()
        dav.protects = { false }
        val opening = CountDownLatch(1)
        val tile = f.start("a.pdf", stallingOpen(opening))
        assertTrue(opening.await(5, TimeUnit.SECONDS))
        jobs.value = listOf(jobOn(davConn.id))
        until("the session to be aborted") { sessions.first().aborted }
        files["/m/a.pdf"] = FakeFile(bytes(100))
        jobs.value = emptyList()
        tile.shows()
    }

    @Test fun aTileCancelledAfterAnAnonymousInlineReSignInIsNotARefusal() = runBlocking {
        val f = signedInDav()
        dav.protects = { false }
        f.shows("warm.pdf")
        // The idle session is lost as the file opens: pool.input signs in again and reopens it.
        val opening = CountDownLatch(1)
        val tile = f.start("a.pdf", stallingOpen(opening, drops = 1))
        assertTrue(opening.await(5, TimeUnit.SECONDS))
        assertEquals(2, opened.get())
        tile.cancel()
        tile.ended()
        for (i in 1..5) f.shows("t$i.pdf")
        assertEquals(3, opened.get())
    }

    @Test fun anIdleAnonymousSessionTheServerClosedIsReopenedOnce() = runBlocking {
        val f = signedInDav()
        dav.protects = { false }
        f.shows("warm.pdf")
        dav.drops.set(1)
        f.shows("a.pdf")
        assertEquals(2, opened.get())
        // The new connection fails too: no session could be opened, so the connection backs off.
        dav.drops.set(2)
        f.fails("b.pdf", FsError.DISCONNECTED)
        f.fails("c.pdf", FsError.DISCONNECTED)
        assertEquals(3, opened.get())
        backoffEnds()
        f.shows("d.pdf")
        assertEquals(4, opened.get())
        assertEquals(0, dav.passwords.get())
    }

    @Test fun aWrongPasswordThatDropsAnIdleAnonymousSessionIsSentOnce() = runBlocking {
        val f = signedInDav("stale")
        dav.protects = { "locked" in it }
        dav.toWrong = null
        f.shows("warm.pdf")
        f.fails("locked.pdf", FsError.DISCONNECTED)
        for (i in 1..5) f.icon("locked$i.pdf")
        assertEquals(1, dav.wrong.get())
        assertEquals(1, opened.get())
    }

    @Test fun anInvalidDuringSignInIsNotARefusal() = runBlocking {
        val f = signedIn()
        // The pool's fingerprint check fails after the open: an edit raced matches().
        login = { c -> creds.secret(c, SecretKind.PASSWORD, retry = false); throw FsException(FsError.INVALID, "This remote address is unavailable") }
        f.icon("a.pdf")
        login = { c -> Ssh.passwordLogin(c, creds, FakeServer()) }
        f.shows("b.pdf")
        assertEquals(2, opened.get())
    }

    @Test fun anInvalidOnOpenIsNotARefusal() = runBlocking {
        val f = signedIn()
        f.icon("a.pdf", failingOpen(FsError.INVALID))
        f.shows("b.pdf")
        assertEquals(1, opened.get())
    }

    // ---- unreachable servers: connect bound, backoff, slot wait ----

    private val offline: (Connection) -> Unit = {
        throw FsException(FsError.DISCONNECTED, "Cannot reach host", java.net.NoRouteToHostException("host"))
    }

    private suspend fun assertUnreachable(f: Tiles, name: String) {
        try { f.icon(name); fail(name) } catch (e: FsException) {
            assertEquals(FsError.DISCONNECTED, e.error)
            assertEquals("Cannot reach host", e.userMessage) // every tile gives the real reason
        }
    }

    @Test fun anUnreachableServerIsTriedOncePerBackoff() = runBlocking {
        val f = signedIn()
        connect = offline
        for (i in 1..25) assertUnreachable(f, "t$i.pdf")
        assertEquals(1, opened.get())
        // Other connections are not held back.
        val other = saved("b")
        connect = { c -> if (c.id == profile.id) offline(c) }
        f.on(other).shows("b.pdf")
        assertEquals(2, opened.get())
        // The server is back: tiles load on their own once the backoff ends, on one session.
        connect = {}
        assertUnreachable(f, "early.pdf")
        backoffEnds()
        for (i in 1..5) f.shows("u$i.pdf")
        assertEquals(3, opened.get())
        assertNoPrompts()
    }

    @Test fun refreshOrASettingsEditTriesAnUnreachableServerAgainAtOnce() = runBlocking {
        val b = borrower()
        val f = signedIn(borrower = b)
        connect = offline
        assertUnreachable(f, "a.pdf")
        b.refresh()
        assertUnreachable(f, "b.pdf")
        assertUnreachable(f, "c.pdf")
        assertEquals(2, opened.get())
        connect = {}
        store.remember(profile.id, Secrets(password = "pw")) // a new credential revision
        f.shows("d.pdf")
        assertEquals(3, opened.get())
    }

    @Test fun refreshNeverResendsARefusedSecret() = runBlocking {
        val b = borrower()
        val f = signedIn("stale", b)
        serverPassword = "right"
        f.icon("a.pdf")
        b.refresh()
        backoffEnds()
        f.icon("b.pdf")
        assertEquals(1, opened.get())
    }

    private fun boundedBorrower(connectMillis: Long = 60_000, waitMillis: Long = 60_000, maxSignIns: Int = 1) =
        PoolIdleSessionBorrower(PoolThumbSessions(store, pool(), creds), maxSignIns = maxSignIns, connectMillis = connectMillis,
            signInWaitMillis = waitMillis, backoff = ConnectBackoff(now = clock::get))

    @Test fun aSilentServerFreesItsSignInSlotAfterTheConnectBound() = runBlocking {
        val f = signedIn(borrower = boundedBorrower(connectMillis = 300)) // one sign-in slot; the sign-in itself may take 60 s
        val other = saved("b")
        val aborted = CountDownLatch(1)
        connect = { c -> if (c.id == profile.id) stall(aborted) }
        val silent = f.start("a.pdf")
        until("a's connect to stall") { profile.id in signingInIds }
        f.on(other).shows("b.pdf")
        assertTrue(aborted.await(5, TimeUnit.SECONDS))
        silent.ended()
        assertTrue(silent.getCompletionExceptionOrNull() is ThumbFetchTimeout)
        // It backs off like any unreachable server, and is not a refusal.
        f.timesOut("a2.pdf")
        assertEquals(2, opened.get())
        connect = {}
        backoffEnds()
        f.shows("a3.pdf")
    }

    @Test fun theConnectBoundDoesNotCutASignInThatSentItsSecret() = runBlocking {
        val f = signedIn(borrower = boundedBorrower(connectMillis = 3000))
        val password = holdSshPassword()
        val tile = f.start("a.pdf")
        password.awaitSent()
        delay(3500) // well past the connect bound
        password.answer()
        tile.shows()
        assertEquals(1, opened.get())
    }

    /** WebDAV takes its password at once but sends it only when asked, so until then the bound applies. */
    @Test fun theConnectBoundStopsAWebDavServerThatNeverAsksForThePassword() = runBlocking {
        // Silent about the base folder, then about the tile's own path on a session that is open.
        for ((i, silent) in listOf("/", "/m/quiet1.pdf").withIndex()) {
            dav.onAnonymous = { path -> if (path == silent) stall() }
            val f = signedInDav(borrower = boundedBorrower(connectMillis = 300)) // the sign-in itself may take 60 s
            f.timesOut("quiet$i.pdf")
            // It backs off, and is not a refusal.
            val before = opened.get()
            f.timesOut("next$i.pdf")
            assertEquals(before, opened.get())
            assertEquals(i, dav.passwords.get()) // none from this round
            dav.onAnonymous = {}
            backoffEnds()
            f.shows("back$i.pdf")
            dav.passwords.set(i + 1)
        }
    }

    /** The network may have dropped an idle connection without a word: a new one may work at once. */
    @Test fun aSilentReusedSessionDoesNotBackOff() = runBlocking {
        val f = signedInDav(borrower = boundedBorrower(connectMillis = 300))
        dav.protects = { false }
        f.shows("warm.pdf")
        dav.onAnonymous = { path -> if ("quiet" in path) stall() }
        f.timesOut("quiet.pdf")
        f.shows("next.pdf")
        assertEquals(2, opened.get())
        assertEquals(0, dav.passwords.get())
    }

    @Test fun theConnectBoundDoesNotCutAWebDavPasswordThatWaitsForItsAnswer() = runBlocking {
        val f = signedInDav(borrower = boundedBorrower(connectMillis = 3000))
        val password = holdWebDavPassword()
        val tile = f.start("a.pdf")
        password.awaitSent()
        delay(3500) // well past the connect bound
        password.answer()
        tile.shows()
        assertEquals(1, opened.get())
    }

    /** An anonymous server never proves the password, so every tile looks its path up on the open session. */
    @Test fun aFailedLookupOnAnOpenSessionBacksOffOnlyWhenTheServerCannotBeReached() = runBlocking {
        val f = signedInDav()
        dav.protects = { false }
        dav.forbids = { "secret" in it }
        f.shows("warm.pdf")
        // The server answered about one path, or dropped one request: the next tile loads at once.
        dav.onAnonymous = { path -> if ("reset" in path) throw IOException("Connection reset") }
        f.fails("secret.pdf", FsError.ACCESS_DENIED)
        f.shows("a.pdf")
        f.fails("gone.pdf", FsError.NOT_FOUND, file = null)
        f.shows("b.pdf")
        f.fails("reset.pdf", FsError.DISCONNECTED)
        f.shows("c.pdf")
        // The server went away: one tile finds out, the others do not ask.
        val asked = AtomicInteger()
        dav.onAnonymous = { asked.incrementAndGet(); throw java.net.ConnectException("refused") }
        for (i in 1..5) f.fails("off$i.pdf", FsError.DISCONNECTED)
        assertEquals(1, asked.get())
        dav.onAnonymous = {}
        backoffEnds()
        f.shows("d.pdf")
        assertEquals(0, dav.passwords.get())
    }

    /** As when a ban follows a wrong password: the connection drops and the next connect is refused. */
    @Test fun aServerThatBecomesUnreachableAfterThePasswordWentOutIsARefusal() = runBlocking {
        val f = signedInDav("stale")
        dav.onPassword = { throw java.net.ConnectException("refused") }
        f.fails("a.pdf", FsError.DISCONNECTED)
        backoffEnds()
        for (i in 1..5) f.icon("t$i.pdf")
        assertEquals(1, dav.wrong.get())
    }

    @Test fun waitingForASignInSlotIsBoundedAndBlamesNobody() = runBlocking {
        val f = signedIn(borrower = boundedBorrower(waitMillis = 500))
        val other = saved("b")
        connect = { c -> if (c.id == profile.id) stall() }
        val stalled = f.start("a.pdf")
        until("a's connect to stall") { profile.id in signingInIds }
        f.on(other).timesOut("b.pdf")
        assertEquals(1, opened.get()) // b never connected
        stalled.cancel()
        until("the slot to be freed") { inSignIn.get() == 0 }
        // No backoff and no refusal for b: its next tile signs in at once.
        f.on(other).shows("b2.pdf")
        assertEquals(2, opened.get())
    }

    @Test fun theNewestWaitingTileOfAConnectionGoesNext() = runBlocking {
        val f = signedIn()
        val gate = CountDownLatch(1)
        val running = f.reading("first.pdf", 100, gate)
        val order = java.util.Collections.synchronizedList(mutableListOf<String>())
        val waiting = listOf("old", "mid", "new").map { name ->
            f.start("$name.pdf", object : FakeFile(bytes(100)) {
                override fun open(offset: Long): FakeStream { order += name; return super.open(offset) }
            }).also { delay(100) } // queue in this order
        }
        gate.countDown()
        for (tile in waiting + running) tile.shows()
        assertEquals(listOf("new", "mid", "old"), order)
    }

    // ---- only the current endpoint's scope is recorded ----

    @Test fun aTileWithAnOutdatedFingerprintRecordsNoScope() = runBlocking {
        signedIn()
        val scopes = RemoteThumbScopes(File(tmp.root, "scopes.json"))
        val source = RemoteThumbnailSource(bitmapFetcher(), scopes = scopes, matches = store::matches)
        val outdated = profile.copy(host = "old-host")
        // An icon that Refresh may re-ask (the user can re-point the connection back), still without I/O.
        try { source.load(loadOf(entry("old.pdf", bytes(10), conn = outdated), 64)); fail() } catch (e: NoThumbnailYet) { /* Icon */ }
        assertTrue(scopes.recorded.isEmpty())
        assertEquals(0, opened.get())
        val current = entry("new.pdf", bytes(10))
        assertTrue(source.load(loadOf(current, 64)) != null)
        assertEquals(mapOf(profile.id to setOf(DiskThumbCache.sha256(profile.fingerprint))), scopes.recorded)
    }
}
