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
import dev.muntedcrocodile.filexplorer.remote.Secrets
import dev.muntedcrocodile.filexplorer.remote.SessionPool
import dev.muntedcrocodile.filexplorer.remote.Ssh
import dev.muntedcrocodile.filexplorer.remote.TrustedHostKey
import dev.muntedcrocodile.filexplorer.remote.httpChain
import dev.muntedcrocodile.filexplorer.remote.httpReply
import dev.muntedcrocodile.filexplorer.thumbs.DiskThumbCache
import dev.muntedcrocodile.filexplorer.thumbs.FakeCodec
import dev.muntedcrocodile.filexplorer.thumbs.FakeSource
import dev.muntedcrocodile.filexplorer.thumbs.LifoLimiter
import dev.muntedcrocodile.filexplorer.thumbs.MemoryThumbCache
import dev.muntedcrocodile.filexplorer.thumbs.NoThumbnailYet
import dev.muntedcrocodile.filexplorer.thumbs.ThumbKey
import dev.muntedcrocodile.filexplorer.thumbs.ThumbLoaders
import dev.muntedcrocodile.filexplorer.thumbs.ThumbnailPipeline
import dev.muntedcrocodile.filexplorer.thumbs.loadOf
import dev.muntedcrocodile.filexplorer.thumbs.remoteFile
import dev.muntedcrocodile.filexplorer.thumbs.sources.ThumbKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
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
        override fun openOutput(path: String, append: Boolean): OutputStream = throw AssertionError("thumbnails never write")
        override fun mkdir(path: String) = throw AssertionError("thumbnails never write")
        override fun createFile(path: String) = throw AssertionError("thumbnails never write")
        override fun delete(path: String) = throw AssertionError("thumbnails never write")
        override fun rename(from: String, to: String) = throw AssertionError("thumbnails never write")
        override fun capabilities() = Capabilities()
    }

    /** What the fake SSH server accepts, and how many passwords it has been sent. */
    @Volatile private var serverPassword = "pw"
    private val submissions = AtomicInteger()

    /** Server side of SSH password and keyboard-interactive sign-in, driven by the real [Ssh.passwordLogin]. */
    private inner class FakeServer : Ssh.PasswordAuth {
        override val connected = true
        override val partial = false
        override val allowed = listOf("password", "keyboard-interactive")
        override fun authenticate(method: String, exchange: Ssh.PasswordExchange) {
            if (method == "none") throw UserAuthException("methods")
            submissions.incrementAndGet()
            if (exchange.password() != serverPassword) throw UserAuthException("rejected")
        }
    }

    /** SSH server that holds its answer to the first password until [answer] opens. */
    private inner class SlowAnswerServer(private val sent: CountDownLatch, private val answer: CountDownLatch) : Ssh.PasswordAuth {
        override val connected = true
        override val partial = false
        override val allowed = listOf("password", "keyboard-interactive")
        override fun authenticate(method: String, exchange: Ssh.PasswordExchange) {
            if (method == "none") throw UserAuthException("methods")
            submissions.incrementAndGet()
            val ok = exchange.password() == serverPassword
            sent.countDown()
            if (!answer.await(10, TimeUnit.SECONDS)) throw AssertionError("never answered")
            if (!ok) throw UserAuthException("rejected")
        }
    }

    /** SSH server that drops the connection after one wrong password (MaxAuthTries reached). */
    private inner class MaxAuthTriesServer : Ssh.PasswordAuth {
        @Volatile override var connected = true
        override val partial = false
        override val allowed = listOf("password", "keyboard-interactive")
        override fun authenticate(method: String, exchange: Ssh.PasswordExchange) {
            if (method == "none") throw UserAuthException("methods")
            submissions.incrementAndGet()
            if (exchange.password() == serverPassword) return
            connected = false
            throw UserAuthException("Too many authentication failures")
        }
    }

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
            val auth = HttpAuth(c.username, creds.password(c, retry = false), c.host, c.port,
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
    private fun stall(aborted: CountDownLatch) {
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

    private fun fetcher(b: IdleSessionBorrower) = RemoteThumbFetcher(b, JobPressure(jobs), decoders,
        PrivateTempFiles(File(tmp.root, "thumbs-tmp")), limiter = limiter)

    private fun location(path: String, conn: Connection = profile) = Location.Remote(conn.id, path, conn.address, conn.fingerprint)

    private fun entry(name: String, data: ByteArray, reported: Long = data.size.toLong(), conn: Connection = profile): Entry {
        files["/m/$name"] = FakeFile(data)
        return Entry(location("/m/$name", conn), name, EntryType.FILE, size = reported)
    }

    private fun signedIn(password: String = "pw") = store.save(profile, Secrets(password = password))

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
        signedIn("stale")
        serverPassword = "changed-on-the-server"
        val f = fetcher(borrower())
        val tiles = (1..25).map { entry("t$it.pdf", bytes(100)) }
        // Scrolling over many tiles: one sign-in, which sends the password once per method.
        for (tile in tiles) assertNull(withTimeout(5000) { f.fetch(tile, 64) })
        assertEquals(1, opened.get())
        assertEquals(2, submissions.get())
        // Rescrolling, revisiting and Refresh-driven reloads still never sign in again.
        for (tile in tiles) assertNull(f.fetch(tile, 128))
        assertEquals(1, opened.get())
        assertNoPrompts()
        assertEquals("stale", store.secrets(profile.id).password) // thumbnails never forget a secret
        // The user enters the new password: exactly one new attempt, which succeeds.
        store.remember(profile.id, Secrets(password = "changed-on-the-server"))
        assertEquals("pdf:100", f.fetch(tiles[0], 64))
        for (tile in tiles.drop(1)) assertEquals("pdf:100", f.fetch(tile, 64))
        assertEquals(2, opened.get()) // later tiles reuse the idle session
        assertEquals(3, submissions.get())
    }

    @Test fun aWrongNewSecretIsTriedOnceThenRefusedAgain() = runBlocking {
        signedIn("stale")
        serverPassword = "right"
        val f = fetcher(borrower())
        assertNull(f.fetch(entry("a.pdf", bytes(10)), 64))
        store.remember(profile.id, Secrets(password = "also-wrong"))
        repeat(10) { assertNull(f.fetch(entry("b$it.pdf", bytes(10)), 64)) }
        assertEquals(2, opened.get())
        assertEquals(4, submissions.get())
    }

    @Test fun promptFreeCredentialsNeverAskOrForget() {
        store.save(profile, Secrets(password = "pw"))
        val creds = PromptFreeCredentials(store)
        assertEquals("pw", creds.password(profile, retry = false))
        for (call in listOf<() -> Unit>(
            { creds.password(profile, retry = true) },
            { creds.privateKey(profile, retry = false) },
            { creds.passphrase(profile, retry = false) },
            { creds.password(profile.copy(host = "elsewhere"), retry = false) }, // another identity's secret
        )) {
            try { call(); fail() } catch (e: FsException) { assertEquals(FsError.AUTH, e.error) }
        }
        assertFalse(creds.trustNewHostKey(profile, TrustedHostKey("ssh-ed25519", "SHA256:new")))
        creds.rejected(profile, password = true)
        assertEquals("pw", store.secrets(profile.id).password)
        assertNoPrompts()
    }

    @Test fun twoParallelFetchesOnOneConnectionBothCompleteOnOneSession() = runBlocking {
        signedIn()
        val f = fetcher(borrower())
        val a = entry("a.pdf", bytes(3000))
        val b = entry("b.pdf", bytes(4000))
        val gate = CountDownLatch(1).also { files.getValue("/m/a.pdf").gate = it }
        val one = async(Dispatchers.Default) { f.fetch(a, 64) }
        assertTrue(files.getValue("/m/a.pdf").reading.await(5, TimeUnit.SECONDS))
        val two = async(Dispatchers.Default) { f.fetch(b, 64) }
        // The waiting fetch holds no app-wide slot: another connection can still load.
        val other = profile.copy(id = "b")
        store.save(other, Secrets(password = "pw"))
        assertEquals("pdf:500", withTimeout(5000) { f.fetch(entry("c.pdf", bytes(500), conn = other), 64) })
        assertFalse(two.isCompleted) // waits for its connection, not an icon
        assertEquals(1, limiter.running)
        gate.countDown()
        assertEquals("pdf:3000", withTimeout(5000) { one.await() })
        assertEquals("pdf:4000", withTimeout(5000) { two.await() })
        assertEquals(2, opened.get()) // one per connection; the second fetch on "a" reused its idle session
    }

    @Test fun pressureMidFetchAbortsTheSessionAndRequeues() = runBlocking {
        signedIn()
        val f = fetcher(borrower())
        val a = entry("a.pdf", bytes(3000))
        val gate = CountDownLatch(1).also { files.getValue("/m/a.pdf").gate = it }
        val one = async(Dispatchers.Default) { f.fetch(a, 64) }
        assertTrue(files.getValue("/m/a.pdf").reading.await(5, TimeUnit.SECONDS))
        jobs.value = listOf(jobOn(profile.id))
        until("the session to be aborted") { sessions.first().aborted }
        until("the slot to be released") { limiter.running == 0 }
        assertFalse(one.isCompleted) // Loading, not Failed
        gate.countDown()
        jobs.value = emptyList()
        assertEquals("pdf:3000", withTimeout(5000) { one.await() })
        assertEquals(2, opened.get()) // the aborted session was discarded, not reused
    }

    @Test fun aSettingsChangeStopsTheInFlightReadAndRequeues() = runBlocking {
        signedIn()
        val b = borrower()
        val f = fetcher(b)
        val a = entry("a.pdf", bytes(3000))
        val gate = CountDownLatch(1).also { files.getValue("/m/a.pdf").gate = it }
        val one = async(Dispatchers.Default) { f.fetch(a, 64) }
        assertTrue(files.getValue("/m/a.pdf").reading.await(5, TimeUnit.SECONDS))
        b.interrupt(profile.id)
        until("the session to be aborted") { sessions.first().aborted }
        gate.countDown()
        assertEquals("pdf:3000", withTimeout(5000) { one.await() })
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
        signedIn()
        val f = fetcher(borrower())
        val a = entry("a.pdf", bytes(3000))
        files.getValue("/m/a.pdf").gate = CountDownLatch(1)
        val one = async(Dispatchers.Default) { f.fetch(a, 64) }
        assertTrue(files.getValue("/m/a.pdf").reading.await(5, TimeUnit.SECONDS))
        one.cancel()
        try { withTimeout(5000) { one.await() }; fail() } catch (e: CancellationException) { /* expected */ }
        assertTrue(sessions.single().aborted)
        assertEquals(0, limiter.running)
    }

    @Test fun aTimedOutFetchDropsItsSession() = runBlocking {
        signedIn()
        val f = RemoteThumbFetcher(borrower(), JobPressure(jobs), decoders,
        PrivateTempFiles(File(tmp.root, "thumbs-tmp")), deadlineMillis = 300, limiter = limiter)
        val slow = entry("slow.pdf", bytes(5000)).also { files.getValue("/m/slow.pdf").dripMillis = 20 }
        try { f.fetch(slow, 64); fail() } catch (e: ThumbFetchTimeout) { /* Failed */ }
        assertEquals("pdf:100", f.fetch(entry("next.pdf", bytes(100)), 64))
        assertEquals(2, opened.get()) // the dripping session was not reused
    }

    @Test fun capIsEnforcedEndToEnd() = runBlocking {
        signedIn()
        val e = entry("big.png", bytes(400_000), reported = 100_000)
        try { fetcher(borrower()).fetch(e, 64); fail() } catch (ex: ThumbFetchException) { assertEquals(CappedReader.OVER_REPORTED, ex.message) }
        assertTrue(File(tmp.root, "thumbs-tmp").listFiles().isNullOrEmpty())
    }

    @Test fun missingFileFailsInsteadOfIcon() = runBlocking {
        signedIn()
        val e = entry("gone.pdf", bytes(10))
        files.remove("/m/gone.pdf")
        try { fetcher(borrower()).fetch(e, 64); fail() } catch (ex: FsException) { assertEquals(FsError.NOT_FOUND, ex.error) }
    }

    /** Through the real pipeline: a refused tile is an Icon, and neither revisiting nor Refresh signs in again. */
    @Test fun pipelineRefreshAfterARefusalMakesNoSecondAttempt() = runBlocking {
        signedIn("stale")
        serverPassword = "right"
        val source = RemoteThumbnailSource(bitmapFetcher(), RemoteThumbScopes(File(tmp.root, "scopes.json")), store::matches)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
        val pipeline = dev.muntedcrocodile.filexplorer.thumbs.ThumbnailPipeline(
            dev.muntedcrocodile.filexplorer.thumbs.MemoryThumbCache(1_000_000, codec::byteCount), null, scope, ThumbLoaders({ null }, { null }, source::load))
        val tiles = (1..6).map { entry("t$it.pdf", bytes(100)) }
        fun showAll() = tiles.map { pipeline.request(it, 64) }
        suspend fun settle(requests: List<dev.muntedcrocodile.filexplorer.thumbs.ThumbRequest>) {
            until("tiles to settle") { requests.all { it.state.value is dev.muntedcrocodile.filexplorer.thumbs.ThumbState.Icon } }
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

    private fun slowFetcher(deadline: Long = 300) = RemoteThumbFetcher(borrower(signInMillis = deadline), JobPressure(jobs), decoders,
        PrivateTempFiles(File(tmp.root, "thumbs-tmp")), deadlineMillis = deadline, limiter = limiter)

    // ---- the deadline covers connect, sign-in and open ----

    @Test fun aConnectStallingBeforeSignInIsAbortedByTheDeadline() = runBlocking {
        signedIn()
        val aborted = CountDownLatch(1)
        connect = { stall(aborted) }
        val f = slowFetcher()
        try { withTimeout(5000) { f.fetch(entry("a.pdf", bytes(100)), 64) }; fail() } catch (e: ThumbFetchTimeout) { /* Failed */ }
        assertTrue(aborted.await(5, TimeUnit.SECONDS))
        until("the aborted sign-in to end") { inSignIn.get() == 0 }
        assertEquals(0, submissions.get())
        // No secret was sent: after the backoff the next tile may connect again.
        connect = {}
        backoffEnds()
        assertEquals("pdf:100", withTimeout(5000) { f.fetch(entry("b.pdf", bytes(100)), 64) })
        assertEquals(2, opened.get())
    }

    @Test fun aSignInStallingAfterThePasswordIsAbortedAndCountsAsARefusal() = runBlocking {
        signedIn()
        val aborted = CountDownLatch(1)
        login = { c -> creds.password(c, retry = false); submissions.incrementAndGet(); stall(aborted) }
        val f = slowFetcher()
        try { withTimeout(5000) { f.fetch(entry("a.pdf", bytes(100)), 64) }; fail() } catch (e: ThumbFetchTimeout) { /* Failed */ }
        assertTrue(aborted.await(5, TimeUnit.SECONDS))
        until("the aborted sign-in to end") { inSignIn.get() == 0 }
        repeat(5) { assertNull(withTimeout(5000) { f.fetch(entry("b$it.pdf", bytes(100)), 64) }) }
        assertEquals(1, opened.get())
        assertEquals(1, submissions.get())
    }

    @Test fun anOpenStallingBeforeTheBodyIsAbortedByTheDeadline() = runBlocking {
        signedIn()
        val f = slowFetcher()
        val stalled = entry("headers.pdf", bytes(100))
        files["/m/headers.pdf"] = object : FakeFile(bytes(100)) {
            override fun open(offset: Long): FakeStream { stall(CountDownLatch(1)); error("unreachable") }
        }
        try { withTimeout(5000) { f.fetch(stalled, 64) }; fail() } catch (e: ThumbFetchTimeout) { /* Failed */ }
        assertEquals(0, limiter.running)
        assertTrue(sessions.single().aborted)
        // Signed in fine, so this is not a refusal: the next tile gets a fresh session.
        assertEquals("pdf:100", withTimeout(5000) { f.fetch(entry("next.pdf", bytes(100)), 64) })
        assertEquals(2, opened.get())
    }

    // ---- any failure once a secret went out is a refusal ----

    @Test fun sshMaxAuthTriesDisconnectIsARefusal() = runBlocking {
        signedIn("stale")
        serverPassword = "right"
        login = { c -> Ssh.passwordLogin(c, creds, MaxAuthTriesServer()) }
        val f = fetcher(borrower())
        val tiles = (1..25).map { entry("t$it.pdf", bytes(100)) }
        try { f.fetch(tiles[0], 64); fail() } catch (e: FsException) { assertEquals(FsError.IO, e.error) }
        for (tile in tiles) assertNull(withTimeout(5000) { f.fetch(tile, 64) })
        assertEquals(1, opened.get())
        assertEquals(1, submissions.get())
        store.remember(profile.id, Secrets(password = "right"))
        assertEquals("pdf:100", f.fetch(tiles[0], 64))
        assertEquals(2, opened.get())
        assertEquals(2, submissions.get())
    }

    @Test fun smbLockoutOrExpiredPasswordReportedAsAConnectionErrorIsARefusal() = runBlocking {
        for ((i, error) in listOf(FsError.IO to "STATUS_ACCOUNT_LOCKED_OUT", FsError.DISCONNECTED to "STATUS_PASSWORD_EXPIRED").withIndex()) {
            val conn = Connection("smb$i", Protocol.SMB, "S", "host", username = "me", share = "data")
            store.save(conn, Secrets(password = "pw"))
            val before = opened.get()
            login = { c -> creds.password(c, retry = false); throw FsException(error.first, "The connection failed", java.io.IOException(error.second)) }
            val f = fetcher(borrower())
            val tiles = (1..10).map { entry("s$i-$it.pdf", bytes(100), conn = conn) }
            try { f.fetch(tiles[0], 64); fail() } catch (e: FsException) { assertEquals(error.first, e.error) }
            for (tile in tiles) assertNull(withTimeout(5000) { f.fetch(tile, 64) })
            assertEquals(error.second, 1, opened.get() - before)
        }
    }

    @Test fun failuresBeforeTheAuthPhaseStayRetryable() = runBlocking {
        signedIn()
        val f = fetcher(borrower())
        // DNS, TCP or TLS failed before any secret went out.
        connect = { throw FsException(FsError.DISCONNECTED, "Could not reach host", java.net.UnknownHostException("host")) }
        repeat(3) {
            try { f.fetch(entry("a$it.pdf", bytes(100)), 64); fail() } catch (e: FsException) { assertEquals(FsError.DISCONNECTED, e.error) }
            backoffEnds()
        }
        assertEquals(3, opened.get())
        for (cause in listOf(java.net.ConnectException("refused"), javax.net.ssl.SSLHandshakeException("bad cert"))) {
            connect = { throw FsException(FsError.IO, "Could not connect", cause) }
            try { f.fetch(entry("w.pdf", bytes(100)), 64); fail() } catch (e: FsException) { assertEquals(FsError.IO, e.error) }
            backoffEnds()
        }
        assertEquals(5, opened.get())
        connect = {}
        assertEquals("pdf:100", f.fetch(entry("ok.pdf", bytes(100)), 64))
        assertEquals(6, opened.get())
    }

    /** Both are reported as AUTH, like a refused password, but come before anything is sent. */
    @Test fun aBadCertificateOrHostKeyIsNotARefusal() = runBlocking {
        signedIn()
        signedInDav()
        val certificate = javax.net.ssl.SSLHandshakeException("Trust anchor for certification path not found")
        val hostKey = TransportException(DisconnectReason.HOST_KEY_NOT_VERIFIABLE, "Could not verify the host key")
        for ((conn, cause) in listOf(davConn to certificate, profile to hostKey)) {
            val f = fetcher(borrower())
            connect = { throw FsException(FsError.AUTH, "Not the expected server", cause) }
            val before = opened.get()
            for (i in 1..3) { // one tile finds out, the others do not ask
                try { f.fetch(entry("a$i.pdf", bytes(100), conn = conn), 64); fail(conn.id) } catch (e: FsException) { assertEquals(FsError.AUTH, e.error) }
            }
            assertEquals(conn.id, before + 1, opened.get())
            connect = {}
            backoffEnds()
            assertEquals("pdf:100", withTimeout(5000) { f.fetch(entry("b.pdf", bytes(100), conn = conn), 64) })
        }
    }

    /** The same, when the session was lost and the tile's own fetch signs in again. */
    @Test fun aBadCertificateOnAnInlineReSignInIsNotARefusal() = runBlocking {
        signedIn()
        val f = fetcher(borrower())
        assertEquals("pdf:100", f.fetch(entry("warm.pdf", bytes(100)), 64))
        val lost = entry("a.pdf", bytes(100))
        files["/m/a.pdf"] = object : FakeFile(bytes(100)) {
            override fun open(offset: Long): FakeStream = throw FsException(FsError.DISCONNECTED, "Connection lost")
        }
        connect = { throw FsException(FsError.AUTH, "Not trusted", javax.net.ssl.SSLHandshakeException("bad certificate")) }
        try { f.fetch(lost, 64); fail() } catch (e: FsException) { assertEquals(FsError.AUTH, e.error) }
        connect = {}
        backoffEnds()
        assertEquals("pdf:100", withTimeout(5000) { f.fetch(entry("b.pdf", bytes(100)), 64) })
    }

    @Test fun aMissingFileAfterSignInIsNotARefusal() = runBlocking {
        signedInDav()
        val f = fetcher(borrower())
        val gone = davEntry("gone.pdf").also { files.remove("/m/gone.pdf") }
        try { f.fetch(gone, 64); fail() } catch (e: FsException) { assertEquals(FsError.NOT_FOUND, e.error) }
        assertEquals("pdf:100", f.fetch(davEntry("here.pdf"), 64))
    }

    // ---- a sign-in whose secret went out finishes even if its tile is cancelled ----

    @Test fun aTileCancelledAfterAWrongPasswordWasSentStillMakesOneSignIn() = runBlocking {
        signedIn("stale")
        serverPassword = "right"
        val sent = CountDownLatch(1)
        val answer = CountDownLatch(1)
        login = { c -> Ssh.passwordLogin(c, creds, SlowAnswerServer(sent, answer)) }
        val f = fetcher(borrower())
        val first = async(Dispatchers.Default) { f.fetch(entry("a.pdf", bytes(100)), 64) }
        assertTrue(sent.await(5, TimeUnit.SECONDS))
        first.cancel() // scrolled away right after the password went out
        val rest = (1..25).map { async(Dispatchers.Default) { f.fetch(entry("t$it.pdf", bytes(100)), 64) } }
        answer.countDown()
        for (tile in rest) assertNull(withTimeout(5000) { tile.await() })
        for (it in 1..25) assertNull(withTimeout(5000) { f.fetch(entry("again$it.pdf", bytes(100)), 64) })
        assertEquals(1, opened.get())
        assertNoPrompts()
    }

    @Test fun aTileCancelledAfterARightPasswordWasSentLeavesTheSessionForTheNext() = runBlocking {
        signedIn()
        val sent = CountDownLatch(1)
        val answer = CountDownLatch(1)
        login = { c -> Ssh.passwordLogin(c, creds, SlowAnswerServer(sent, answer)) }
        val f = fetcher(borrower())
        val first = async(Dispatchers.Default) { f.fetch(entry("a.pdf", bytes(100)), 64) }
        assertTrue(sent.await(5, TimeUnit.SECONDS))
        first.cancel()
        val next = async(Dispatchers.Default) { f.fetch(entry("b.pdf", bytes(200)), 64) }
        answer.countDown()
        assertEquals("pdf:200", withTimeout(5000) { next.await() })
        assertEquals(1, opened.get())
    }

    @Test fun aTileCancelledBeforeAnySecretWentOutStopsItsSignIn() = runBlocking {
        signedIn()
        val aborted = CountDownLatch(1)
        connect = { stall(aborted) }
        val f = fetcher(borrower())
        val first = async(Dispatchers.Default) { f.fetch(entry("a.pdf", bytes(100)), 64) }
        until("the connect to start") { opened.get() == 1 }
        first.cancel()
        assertTrue(aborted.await(5, TimeUnit.SECONDS))
        assertEquals(0, submissions.get())
        connect = {}
        assertEquals("pdf:100", withTimeout(5000) { f.fetch(entry("b.pdf", bytes(100)), 64) })
        assertEquals(2, opened.get())
    }

    // ---- sign-in sits outside the fetch slots, capped app-wide, keyed at its start ----

    private fun saved(id: String) = profile.copy(id = id).also { store.save(it, Secrets(password = "pw")) }
    private fun reading(name: String) = files.getValue("/m/$name").reading.count == 0L

    @Test fun aStalledSignInHoldsNoFetchSlotAndBlocksNoOtherConnection() = runBlocking {
        signedIn()
        val others = listOf("b", "c", "d").map(::saved)
        val aborted = CountDownLatch(1)
        connect = { c -> if (c.id == profile.id) stall(aborted) }
        val f = fetcher(borrower())
        val stalled = async(Dispatchers.Default) { f.fetch(entry("a.pdf", bytes(100)), 64) }
        until("a's sign-in to stall") { profile.id in signingInIds }
        val gate = CountDownLatch(1)
        val names = others.map { "${it.id}.pdf" }
        val tiles = others.zip(names).map { (c, name) -> entry(name, bytes(1000), conn = c).also { files.getValue("/m/$name").gate = gate } }
        val fetches = tiles.map { t -> async(Dispatchers.Default) { f.fetch(t, 64) } }
        until("two other connections to be reading") { names.count(::reading) == 2 }
        assertEquals(2, limiter.running) // both slots serve other connections while a's sign-in stalls
        delay(200)
        assertEquals(2, names.count(::reading)) // the 2-fetch cap still holds: the third waits
        assertEquals(2, limiter.running)
        assertTrue(profile.id in signingInIds)
        assertFalse(stalled.isCompleted)
        gate.countDown()
        for (fetch in fetches) assertEquals("pdf:1000", withTimeout(5000) { fetch.await() })
        stalled.cancel()
        assertTrue(aborted.await(5, TimeUnit.SECONDS))
    }

    @Test fun atMostTwoSignInsRunAppWide() = runBlocking {
        signedIn()
        val all = listOf(profile) + listOf("b", "c", "d").map(::saved)
        val stalls = all.associate { it.id to CountDownLatch(1) }
        connect = { c -> stall(stalls.getValue(c.id)) }
        val f = fetcher(borrower())
        val fetches = all.associate { c -> c.id to async(Dispatchers.Default) { f.fetch(entry("${c.id}-x.pdf", bytes(100), conn = c), 64) } }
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
    private fun kotlinx.coroutines.CoroutineScope.settingsChangeMidSignIn(password: String, save: Boolean): kotlinx.coroutines.Deferred<String?> {
        signedIn(password)
        serverPassword = "right"
        val sent = CountDownLatch(1)
        val answer = CountDownLatch(1)
        login = { c -> Ssh.passwordLogin(c, creds, SlowAnswerServer(sent, answer)) }
        val b = borrower()
        val f = fetcher(b)
        current = f
        val tile = async(Dispatchers.Default) { f.fetch(entry("a.pdf", bytes(100)), 64) }
        assertTrue(sent.await(5, TimeUnit.SECONDS))
        if (save) store.save(store.get(profile.id)!!.copy(hostKey = TrustedHostKey("ssh-ed25519", "SHA256:repinned")))
        b.reconnect(profile.id) // what RemoteThumbInvalidation does on that change
        answer.countDown()
        return tile
    }

    private lateinit var current: RemoteThumbFetcher<String>

    @Test fun aSettingsChangeMidSignInDoesNotRefuseARightPassword() = runBlocking {
        val tile = settingsChangeMidSignIn("right", save = false)
        assertEquals("pdf:100", withTimeout(5000) { tile.await() }) // re-queued, not an icon
        assertEquals("pdf:50", withTimeout(5000) { current.fetch(entry("b.pdf", bytes(50)), 64) })
        assertEquals(2, opened.get()) // the old-settings session was dropped and replaced once
        assertEquals(2, submissions.get())
    }

    @Test fun aSettingsChangeMidSignInDoesNotResendAWrongPassword() = runBlocking {
        val tile = settingsChangeMidSignIn("stale", save = false)
        assertNull(withTimeout(5000) { tile.await() })
        for (i in 1..25) assertNull(withTimeout(5000) { current.fetch(entry("t$i.pdf", bytes(100)), 64) })
        assertEquals(1, opened.get()) // its real outcome was recorded under the key it started with
    }

    @Test fun aSavedSettingsEditIsANewRevisionWithExactlyOneNewAttempt() = runBlocking {
        val tile = settingsChangeMidSignIn("stale", save = true)
        assertNull(withTimeout(5000) { tile.await() })
        for (i in 1..25) assertNull(withTimeout(5000) { current.fetch(entry("t$i.pdf", bytes(100)), 64) })
        assertEquals(2, opened.get()) // the in-flight one (old revision) and one for the saved edit
        assertNoPrompts()
    }

    // ---- inline re-sign-in and INVALID ----

    @Test fun aTileCancelledDuringAnInlineReSignInAfterTheSecretWentOutIsARefusal() = runBlocking {
        signedIn("pw")
        val f = fetcher(borrower())
        assertEquals("pdf:100", f.fetch(entry("warm.pdf", bytes(100)), 64))
        assertEquals(1, opened.get())
        // The server changes the password and drops the idle session as the next fetch opens its
        // file, so pool.input signs in again inside that fetch.
        serverPassword = "rotated"
        val sent = CountDownLatch(1)
        val answer = CountDownLatch(1)
        login = { c -> Ssh.passwordLogin(c, creds, SlowAnswerServer(sent, answer)) }
        val b = entry("b.pdf", bytes(100))
        files["/m/b.pdf"] = object : FakeFile(bytes(100)) {
            private val dropped = java.util.concurrent.atomic.AtomicBoolean()
            override fun open(offset: Long): FakeStream =
                if (dropped.compareAndSet(false, true)) throw FsException(FsError.DISCONNECTED, "Connection lost") else super.open(offset)
        }
        val tile = async(Dispatchers.Default) { f.fetch(b, 64) }
        assertTrue(sent.await(5, TimeUnit.SECONDS))
        tile.cancel() // scrolled away after the password went out
        answer.countDown()
        withTimeout(5000) { tile.join() }
        for (i in 1..25) assertNull(withTimeout(5000) { f.fetch(entry("t$i.pdf", bytes(100)), 64) })
        assertEquals(2, opened.get())
        assertNoPrompts()
    }

    // ---- WebDAV with an anonymous base folder: the password first goes out for a tile's own path ----

    private fun signedInDav(password: String = "pw") = store.save(davConn, Secrets(password = password))
    private fun davEntry(name: String) = entry(name, bytes(100), conn = davConn)

    /** A file whose open blocks (the GET is in flight) after [drops] lost connections. */
    private fun stallingOpen(name: String, opening: CountDownLatch, drops: Int = 0): Entry = davEntry(name).also {
        files["/m/$name"] = object : FakeFile(bytes(100)) {
            private val left = AtomicInteger(drops)
            override fun open(offset: Long): FakeStream {
                if (left.getAndDecrement() > 0) throw FsException(FsError.DISCONNECTED, "Connection lost")
                opening.countDown()
                stall(CountDownLatch(1))
                error("unreachable")
            }
        }
    }

    /** Holds the server's answer to the first password until [answer] opens. */
    private fun holdPassword(sent: CountDownLatch, answer: CountDownLatch) {
        dav.onPassword = {
            sent.countDown()
            if (!answer.await(10, TimeUnit.SECONDS)) throw AssertionError("never answered")
        }
    }

    @Test fun tilesCancelledMidOpenSendAWrongWebDavPasswordOnce() = runBlocking {
        signedInDav("stale")
        val sent = CountDownLatch(1)
        val answer = CountDownLatch(1)
        holdPassword(sent, answer)
        val f = fetcher(borrower())
        val first = async(Dispatchers.Default) { f.fetch(davEntry("a.pdf"), 64) }
        assertTrue(sent.await(5, TimeUnit.SECONDS))
        first.cancel() // scrolled away with the password on its way
        withTimeout(5000) { first.join() }
        for (i in 1..5) { // each next tile finds that sign-in still running, and scrolls away too
            val tile = async(Dispatchers.Default) { f.fetch(davEntry("c$i.pdf"), 64) }
            delay(20)
            tile.cancel()
            withTimeout(5000) { tile.join() }
        }
        answer.countDown()
        for (i in 1..25) assertNull(withTimeout(5000) { f.fetch(davEntry("t$i.pdf"), 64) })
        assertEquals(1, dav.wrong.get())
        assertEquals(1, opened.get())
        assertNoPrompts()
    }

    @Test fun aJobPreemptingATileMidOpenSendsAWrongWebDavPasswordOnce() = runBlocking {
        signedInDav("stale")
        val sent = CountDownLatch(1)
        val answer = CountDownLatch(1)
        holdPassword(sent, answer)
        val f = fetcher(borrower())
        val tile = async(Dispatchers.Default) { f.fetch(davEntry("a.pdf"), 64) }
        assertTrue(sent.await(5, TimeUnit.SECONDS))
        jobs.value = listOf(jobOn(davConn.id))
        delay(50)
        answer.countDown()
        jobs.value = emptyList()
        assertNull(withTimeout(5000) { tile.await() })
        for (i in 1..25) assertNull(withTimeout(5000) { f.fetch(davEntry("t$i.pdf"), 64) })
        assertEquals(1, dav.wrong.get())
    }

    @Test fun aWrongWebDavPasswordAnsweredWithAnotherErrorOrADisconnectIsSentOnce() = runBlocking {
        for ((status, error) in listOf(403 to FsError.ACCESS_DENIED, 429 to FsError.IO, 503 to FsError.IO, null to FsError.DISCONNECTED)) {
            signedInDav("stale $status")
            dav.toWrong = status
            val before = dav.wrong.get()
            val f = fetcher(borrower())
            try { f.fetch(davEntry("a.pdf"), 64); fail() } catch (e: FsException) { assertEquals(error, e.error) }
            for (i in 1..25) assertNull(withTimeout(5000) { f.fetch(davEntry("t$i.pdf"), 64) })
            assertEquals("answer $status", 1, dav.wrong.get() - before)
        }
        assertNoPrompts()
    }

    /** Anyone may look files up, so the password first goes out in the tile's own fetch. */
    @Test fun aWrongPasswordThatOnlyDownloadsAskForIsSentOnce() = runBlocking {
        dav.protects = { false }
        dav.protectsDownloads = { true }
        for ((status, error) in listOf(401 to null, 403 to FsError.ACCESS_DENIED, 429 to FsError.IO, 503 to FsError.IO, null to FsError.DISCONNECTED)) {
            signedInDav("stale $status")
            dav.toWrong = status
            val before = dav.wrong.get()
            val f = fetcher(borrower())
            val first = try { assertNull(f.fetch(davEntry("a.pdf"), 64)); null } catch (e: FsException) { e.error }
            assertEquals("answer $status", error, first)
            for (i in 1..25) assertNull(withTimeout(5000) { f.fetch(davEntry("t$i.pdf"), 64) })
            assertEquals("answer $status", 1, dav.wrong.get() - before)
        }
        assertNoPrompts()
    }

    @Test fun aTileCancelledWhileItsDownloadSendsAWrongPasswordSendsItOnce() = runBlocking {
        signedInDav("stale")
        dav.protects = { false }
        dav.protectsDownloads = { true }
        val sent = CountDownLatch(1)
        val answer = CountDownLatch(1)
        holdPassword(sent, answer)
        val f = fetcher(borrower())
        val tile = async(Dispatchers.Default) { f.fetch(davEntry("a.pdf"), 64) }
        assertTrue(sent.await(5, TimeUnit.SECONDS))
        tile.cancel()
        answer.countDown()
        withTimeout(5000) { tile.join() }
        for (i in 1..25) assertNull(withTimeout(5000) { f.fetch(davEntry("t$i.pdf"), 64) })
        assertEquals(1, dav.wrong.get())
    }

    /** Once the server has accepted the password, a lost connection is opened again as before. */
    @Test fun aRightPasswordThatOnlyDownloadsAskForSurvivesALostConnection() = runBlocking {
        signedInDav()
        dav.protects = { false }
        dav.protectsDownloads = { true }
        val f = fetcher(borrower())
        assertEquals("pdf:100", f.fetch(davEntry("a.pdf"), 64))
        dav.drops.set(1)
        for (i in 1..5) assertEquals("pdf:100", withTimeout(5000) { f.fetch(davEntry("t$i.pdf"), 64) })
        assertEquals(2, opened.get())
        assertEquals(0, dav.wrong.get())
    }

    @Test fun aNewWebDavPasswordReplacesTheOneInTheRefusedSession() = runBlocking {
        signedInDav("stale")
        dav.toWrong = 403 // leaves the session itself alive
        val f = fetcher(borrower())
        try { f.fetch(davEntry("a.pdf"), 64); fail() } catch (e: FsException) { assertEquals(FsError.ACCESS_DENIED, e.error) }
        assertNull(f.fetch(davEntry("b.pdf"), 64))
        store.remember(davConn.id, Secrets(password = "pw"))
        assertEquals("pdf:100", withTimeout(5000) { f.fetch(davEntry("c.pdf"), 64) })
        assertEquals(1, dav.wrong.get())
        assertEquals(2, opened.get())
    }

    @Test fun aRightWebDavPasswordIsNotRefusedWhenItsFirstTileIsCancelled() = runBlocking {
        signedInDav()
        val sent = CountDownLatch(1)
        val answer = CountDownLatch(1)
        holdPassword(sent, answer)
        val f = fetcher(borrower())
        val first = async(Dispatchers.Default) { f.fetch(davEntry("a.pdf"), 64) }
        assertTrue(sent.await(5, TimeUnit.SECONDS))
        first.cancel()
        withTimeout(5000) { first.join() }
        answer.countDown()
        for (i in 1..5) assertEquals("pdf:100", withTimeout(5000) { f.fetch(davEntry("t$i.pdf"), 64) })
        assertEquals(1, opened.get())
    }

    /** The session is already open and in use when a folder first asks for the password. */
    @Test fun aRightWebDavPasswordIsNotRefusedWhenALaterFolderAsksForIt() = runBlocking {
        signedInDav()
        dav.protects = { "locked" in it }
        val f = fetcher(borrower())
        for (i in 1..3) assertEquals("pdf:100", f.fetch(davEntry("open$i.pdf"), 64))
        assertEquals(0, dav.passwords.get())
        val sent = CountDownLatch(1)
        val answer = CountDownLatch(1)
        holdPassword(sent, answer)
        val tile = async(Dispatchers.Default) { f.fetch(davEntry("locked.pdf"), 64) }
        assertTrue(sent.await(5, TimeUnit.SECONDS))
        tile.cancel()
        withTimeout(5000) { tile.join() }
        answer.countDown()
        for (i in 1..5) assertEquals("pdf:100", withTimeout(5000) { f.fetch(davEntry("locked$i.pdf"), 64) })
        assertEquals(1, opened.get())
    }

    @Test fun aFileForbiddenToEveryoneIsNotARefusal() = runBlocking {
        signedInDav()
        dav.protects = { false }
        dav.forbids = { "secret" in it }
        val f = fetcher(borrower())
        try { f.fetch(davEntry("secret.pdf"), 64); fail() } catch (e: FsException) { assertEquals(FsError.ACCESS_DENIED, e.error) }
        assertEquals("pdf:100", f.fetch(davEntry("a.pdf"), 64))
        assertEquals(0, dav.passwords.get())
    }

    @Test fun aTileCancelledAfterAnAnonymousSignInIsNotARefusal() = runBlocking {
        signedInDav()
        dav.protects = { false }
        val f = fetcher(borrower())
        val opening = CountDownLatch(1)
        val tile = async(Dispatchers.Default) { f.fetch(stallingOpen("a.pdf", opening), 64) }
        assertTrue(opening.await(5, TimeUnit.SECONDS))
        tile.cancel() // scrolled away while its GET was in flight
        withTimeout(5000) { tile.join() }
        for (i in 1..5) assertEquals("pdf:100", withTimeout(5000) { f.fetch(davEntry("t$i.pdf"), 64) })
        assertEquals(2, opened.get()) // only the aborted session was replaced
        assertEquals(0, dav.passwords.get())
    }

    @Test fun aJobPreemptingATileAfterAnAnonymousSignInIsNotARefusal() = runBlocking {
        signedInDav()
        dav.protects = { false }
        val f = fetcher(borrower())
        val opening = CountDownLatch(1)
        val tile = async(Dispatchers.Default) { f.fetch(stallingOpen("a.pdf", opening), 64) }
        assertTrue(opening.await(5, TimeUnit.SECONDS))
        jobs.value = listOf(jobOn(davConn.id))
        until("the session to be aborted") { sessions.first().aborted }
        files["/m/a.pdf"] = FakeFile(bytes(100))
        jobs.value = emptyList()
        assertEquals("pdf:100", withTimeout(5000) { tile.await() })
    }

    @Test fun aTileCancelledAfterAnAnonymousInlineReSignInIsNotARefusal() = runBlocking {
        signedInDav()
        dav.protects = { false }
        val f = fetcher(borrower())
        assertEquals("pdf:100", f.fetch(davEntry("warm.pdf"), 64))
        // The idle session is lost as the file opens: pool.input signs in again and reopens it.
        val opening = CountDownLatch(1)
        val tile = async(Dispatchers.Default) { f.fetch(stallingOpen("a.pdf", opening, drops = 1), 64) }
        assertTrue(opening.await(5, TimeUnit.SECONDS))
        assertEquals(2, opened.get())
        tile.cancel()
        withTimeout(5000) { tile.join() }
        for (i in 1..5) assertEquals("pdf:100", withTimeout(5000) { f.fetch(davEntry("t$i.pdf"), 64) })
        assertEquals(3, opened.get())
    }

    @Test fun anIdleAnonymousSessionTheServerClosedIsReopenedOnce() = runBlocking {
        signedInDav()
        dav.protects = { false }
        val f = fetcher(borrower())
        assertEquals("pdf:100", f.fetch(davEntry("warm.pdf"), 64))
        dav.drops.set(1)
        assertEquals("pdf:100", withTimeout(5000) { f.fetch(davEntry("a.pdf"), 64) })
        assertEquals(2, opened.get())
        // The new connection fails too: no session could be opened, so the connection backs off.
        dav.drops.set(2)
        try { f.fetch(davEntry("b.pdf"), 64); fail() } catch (e: FsException) { assertEquals(FsError.DISCONNECTED, e.error) }
        try { f.fetch(davEntry("c.pdf"), 64); fail() } catch (e: FsException) { assertEquals(FsError.DISCONNECTED, e.error) }
        assertEquals(3, opened.get())
        backoffEnds()
        assertEquals("pdf:100", withTimeout(5000) { f.fetch(davEntry("d.pdf"), 64) })
        assertEquals(4, opened.get())
        assertEquals(0, dav.passwords.get())
    }

    @Test fun aWrongPasswordThatDropsAnIdleAnonymousSessionIsSentOnce() = runBlocking {
        signedInDav("stale")
        dav.protects = { "locked" in it }
        dav.toWrong = null
        val f = fetcher(borrower())
        assertEquals("pdf:100", f.fetch(davEntry("warm.pdf"), 64))
        try { f.fetch(davEntry("locked.pdf"), 64); fail() } catch (e: FsException) { assertEquals(FsError.DISCONNECTED, e.error) }
        for (i in 1..5) assertNull(withTimeout(5000) { f.fetch(davEntry("locked$i.pdf"), 64) })
        assertEquals(1, dav.wrong.get())
        assertEquals(1, opened.get())
    }

    @Test fun anInvalidDuringSignInIsNotARefusal() = runBlocking {
        signedIn()
        // The pool's fingerprint check fails after the open: an edit raced matches().
        login = { c -> creds.password(c, retry = false); throw FsException(FsError.INVALID, "This remote address is unavailable") }
        val f = fetcher(borrower())
        assertNull(f.fetch(entry("a.pdf", bytes(100)), 64))
        login = { c -> Ssh.passwordLogin(c, creds, FakeServer()) }
        assertEquals("pdf:100", f.fetch(entry("b.pdf", bytes(100)), 64))
        assertEquals(2, opened.get())
    }

    @Test fun anInvalidOnOpenIsNotARefusal() = runBlocking {
        signedIn()
        val f = fetcher(borrower())
        val a = entry("a.pdf", bytes(100))
        files["/m/a.pdf"] = object : FakeFile(bytes(100)) {
            override fun open(offset: Long): FakeStream = throw FsException(FsError.INVALID, "This remote address is unavailable")
        }
        assertNull(f.fetch(a, 64))
        assertEquals("pdf:100", f.fetch(entry("b.pdf", bytes(100)), 64))
        assertEquals(1, opened.get())
    }

    // ---- unreachable servers: connect bound, backoff, slot wait ----

    private val offline: (Connection) -> Unit = {
        throw FsException(FsError.DISCONNECTED, "Cannot reach host", java.net.NoRouteToHostException("host"))
    }

    private suspend fun assertUnreachable(f: RemoteThumbFetcher<String>, name: String) {
        try { withTimeout(5000) { f.fetch(entry(name, bytes(100)), 64) }; fail() } catch (e: FsException) {
            assertEquals(FsError.DISCONNECTED, e.error)
            assertEquals("Cannot reach host", e.userMessage) // every tile gives the real reason
        }
    }

    @Test fun anUnreachableServerIsTriedOncePerBackoff() = runBlocking {
        signedIn()
        connect = offline
        val f = fetcher(borrower())
        for (i in 1..25) assertUnreachable(f, "t$i.pdf")
        assertEquals(1, opened.get())
        // Other connections are not held back.
        val other = saved("b")
        connect = { c -> if (c.id == profile.id) offline(c) }
        assertEquals("pdf:100", f.fetch(entry("b.pdf", bytes(100), conn = other), 64))
        assertEquals(2, opened.get())
        // The server is back: tiles load on their own once the backoff ends, on one session.
        connect = {}
        assertUnreachable(f, "early.pdf")
        backoffEnds()
        for (i in 1..5) assertEquals("pdf:100", f.fetch(entry("u$i.pdf", bytes(100)), 64))
        assertEquals(3, opened.get())
        assertNoPrompts()
    }

    @Test fun refreshOrASettingsEditTriesAnUnreachableServerAgainAtOnce() = runBlocking {
        signedIn()
        connect = offline
        val b = borrower()
        val f = fetcher(b)
        assertUnreachable(f, "a.pdf")
        b.refresh()
        assertUnreachable(f, "b.pdf")
        assertUnreachable(f, "c.pdf")
        assertEquals(2, opened.get())
        connect = {}
        store.remember(profile.id, Secrets(password = "pw")) // a new credential revision
        assertEquals("pdf:100", f.fetch(entry("d.pdf", bytes(100)), 64))
        assertEquals(3, opened.get())
    }

    @Test fun refreshNeverResendsARefusedSecret() = runBlocking {
        signedIn("stale")
        serverPassword = "right"
        val b = borrower()
        val f = fetcher(b)
        assertNull(f.fetch(entry("a.pdf", bytes(100)), 64))
        b.refresh()
        backoffEnds()
        assertNull(f.fetch(entry("b.pdf", bytes(100)), 64))
        assertEquals(1, opened.get())
    }

    private fun boundedBorrower(connectMillis: Long = 60_000, waitMillis: Long = 60_000, maxSignIns: Int = 1) =
        PoolIdleSessionBorrower(PoolThumbSessions(store, pool(), creds), maxSignIns = maxSignIns, connectMillis = connectMillis,
            signInWaitMillis = waitMillis, backoff = ConnectBackoff(now = clock::get))

    @Test fun aSilentServerFreesItsSignInSlotAfterTheConnectBound() = runBlocking {
        signedIn()
        val other = saved("b")
        val aborted = CountDownLatch(1)
        connect = { c -> if (c.id == profile.id) stall(aborted) }
        val f = fetcher(boundedBorrower(connectMillis = 300)) // one sign-in slot; the sign-in itself may take 60 s
        val silent = async(Dispatchers.Default) { runCatching { f.fetch(entry("a.pdf", bytes(100)), 64) } }
        until("a's connect to stall") { profile.id in signingInIds }
        assertEquals("pdf:100", withTimeout(5000) { f.fetch(entry("b.pdf", bytes(100), conn = other), 64) })
        assertTrue(aborted.await(5, TimeUnit.SECONDS))
        assertTrue(withTimeout(5000) { silent.await() }.exceptionOrNull() is ThumbFetchTimeout)
        // It backs off like any unreachable server, and is not a refusal.
        try { f.fetch(entry("a2.pdf", bytes(100)), 64); fail() } catch (e: ThumbFetchTimeout) { /* Failed */ }
        assertEquals(2, opened.get())
        connect = {}
        backoffEnds()
        assertEquals("pdf:100", f.fetch(entry("a3.pdf", bytes(100)), 64))
    }

    @Test fun theConnectBoundDoesNotCutASignInThatSentItsSecret() = runBlocking {
        signedIn()
        val sent = CountDownLatch(1)
        val answer = CountDownLatch(1)
        login = { c -> Ssh.passwordLogin(c, creds, SlowAnswerServer(sent, answer)) }
        val f = fetcher(boundedBorrower(connectMillis = 3000))
        val tile = async(Dispatchers.Default) { f.fetch(entry("a.pdf", bytes(100)), 64) }
        assertTrue(sent.await(5, TimeUnit.SECONDS))
        delay(3500) // well past the connect bound
        answer.countDown()
        assertEquals("pdf:100", withTimeout(5000) { tile.await() })
        assertEquals(1, opened.get())
    }

    /** WebDAV takes its password at once but sends it only when asked, so until then the bound applies. */
    @Test fun theConnectBoundStopsAWebDavServerThatNeverAsksForThePassword() = runBlocking {
        signedInDav()
        // Silent about the base folder, then about the tile's own path on a session that is open.
        for ((i, silent) in listOf("/", "/m/quiet1.pdf").withIndex()) {
            dav.onAnonymous = { path -> if (path == silent) stall(CountDownLatch(1)) }
            val f = fetcher(boundedBorrower(connectMillis = 300)) // the sign-in itself may take 60 s
            try { withTimeout(5000) { f.fetch(davEntry("quiet$i.pdf"), 64) }; fail(silent) } catch (e: ThumbFetchTimeout) { /* Failed */ }
            // It backs off, and is not a refusal.
            val before = opened.get()
            try { f.fetch(davEntry("next$i.pdf"), 64); fail(silent) } catch (e: ThumbFetchTimeout) { /* Failed */ }
            assertEquals(before, opened.get())
            assertEquals(i, dav.passwords.get()) // none from this round
            dav.onAnonymous = {}
            backoffEnds()
            assertEquals("pdf:100", withTimeout(5000) { f.fetch(davEntry("back$i.pdf"), 64) })
            dav.passwords.set(i + 1)
        }
    }

    /** The network may have dropped an idle connection without a word: a new one may work at once. */
    @Test fun aSilentReusedSessionDoesNotBackOff() = runBlocking {
        signedInDav()
        dav.protects = { false }
        val f = fetcher(boundedBorrower(connectMillis = 300))
        assertEquals("pdf:100", f.fetch(davEntry("warm.pdf"), 64))
        dav.onAnonymous = { path -> if ("quiet" in path) stall(CountDownLatch(1)) }
        try { withTimeout(5000) { f.fetch(davEntry("quiet.pdf"), 64) }; fail() } catch (e: ThumbFetchTimeout) { /* Failed */ }
        assertEquals("pdf:100", withTimeout(5000) { f.fetch(davEntry("next.pdf"), 64) })
        assertEquals(2, opened.get())
        assertEquals(0, dav.passwords.get())
    }

    @Test fun theConnectBoundDoesNotCutAWebDavPasswordThatWaitsForItsAnswer() = runBlocking {
        signedInDav()
        val sent = CountDownLatch(1)
        val answer = CountDownLatch(1)
        holdPassword(sent, answer)
        val f = fetcher(boundedBorrower(connectMillis = 3000))
        val tile = async(Dispatchers.Default) { f.fetch(davEntry("a.pdf"), 64) }
        assertTrue(sent.await(5, TimeUnit.SECONDS))
        delay(3500) // well past the connect bound
        answer.countDown()
        assertEquals("pdf:100", withTimeout(5000) { tile.await() })
        assertEquals(1, opened.get())
    }

    /** An anonymous server never proves the password, so every tile looks its path up on the open session. */
    @Test fun aFailedLookupOnAnOpenSessionBacksOffOnlyWhenTheServerCannotBeReached() = runBlocking {
        signedInDav()
        dav.protects = { false }
        dav.forbids = { "secret" in it }
        val f = fetcher(borrower())
        assertEquals("pdf:100", f.fetch(davEntry("warm.pdf"), 64))
        suspend fun assertFails(tile: Entry, error: FsError) {
            try { withTimeout(5000) { f.fetch(tile, 64) }; fail(tile.name) } catch (e: FsException) { assertEquals(tile.name, error, e.error) }
        }
        // The server answered about one path, or dropped one request: the next tile loads at once.
        dav.onAnonymous = { path -> if ("reset" in path) throw IOException("Connection reset") }
        assertFails(davEntry("secret.pdf"), FsError.ACCESS_DENIED)
        assertEquals("pdf:100", f.fetch(davEntry("a.pdf"), 64))
        assertFails(davEntry("gone.pdf").also { files.remove("/m/gone.pdf") }, FsError.NOT_FOUND)
        assertEquals("pdf:100", f.fetch(davEntry("b.pdf"), 64))
        assertFails(davEntry("reset.pdf"), FsError.DISCONNECTED)
        assertEquals("pdf:100", f.fetch(davEntry("c.pdf"), 64))
        // The server went away: one tile finds out, the others do not ask.
        val asked = AtomicInteger()
        dav.onAnonymous = { asked.incrementAndGet(); throw java.net.ConnectException("refused") }
        for (i in 1..5) assertFails(davEntry("off$i.pdf"), FsError.DISCONNECTED)
        assertEquals(1, asked.get())
        dav.onAnonymous = {}
        backoffEnds()
        assertEquals("pdf:100", f.fetch(davEntry("d.pdf"), 64))
        assertEquals(0, dav.passwords.get())
    }

    /** As when a ban follows a wrong password: the connection drops and the next connect is refused. */
    @Test fun aServerThatBecomesUnreachableAfterThePasswordWentOutIsARefusal() = runBlocking {
        signedInDav("stale")
        dav.onPassword = { throw java.net.ConnectException("refused") }
        val f = fetcher(borrower())
        try { f.fetch(davEntry("a.pdf"), 64); fail() } catch (e: FsException) { assertEquals(FsError.DISCONNECTED, e.error) }
        backoffEnds()
        for (i in 1..5) assertNull(f.fetch(davEntry("t$i.pdf"), 64))
        assertEquals(1, dav.wrong.get())
    }

    @Test fun waitingForASignInSlotIsBoundedAndBlamesNobody() = runBlocking {
        signedIn()
        val other = saved("b")
        connect = { c -> if (c.id == profile.id) stall(CountDownLatch(1)) }
        val f = fetcher(boundedBorrower(waitMillis = 500))
        val stalled = async(Dispatchers.Default) { f.fetch(entry("a.pdf", bytes(100)), 64) }
        until("a's connect to stall") { profile.id in signingInIds }
        try { withTimeout(5000) { f.fetch(entry("b.pdf", bytes(100), conn = other), 64) }; fail() } catch (e: ThumbFetchTimeout) { /* Failed */ }
        assertEquals(1, opened.get()) // b never connected
        stalled.cancel()
        until("the slot to be freed") { inSignIn.get() == 0 }
        // No backoff and no refusal for b: its next tile signs in at once.
        assertEquals("pdf:100", withTimeout(5000) { f.fetch(entry("b2.pdf", bytes(100), conn = other), 64) })
        assertEquals(2, opened.get())
    }

    @Test fun theNewestWaitingTileOfAConnectionGoesNext() = runBlocking {
        signedIn()
        val f = fetcher(borrower())
        val gate = CountDownLatch(1)
        val first = entry("first.pdf", bytes(100)).also { files.getValue("/m/first.pdf").gate = gate }
        val running = async(Dispatchers.Default) { f.fetch(first, 64) }
        assertTrue(files.getValue("/m/first.pdf").reading.await(5, TimeUnit.SECONDS))
        val order = java.util.Collections.synchronizedList(mutableListOf<String>())
        val waiting = listOf("old", "mid", "new").map { name ->
            val tile = entry("$name.pdf", bytes(100))
            files["/m/$name.pdf"] = object : FakeFile(bytes(100)) {
                override fun open(offset: Long): FakeStream { order += name; return super.open(offset) }
            }
            async(Dispatchers.Default) { f.fetch(tile, 64) }.also { delay(100) } // queue in this order
        }
        gate.countDown()
        withTimeout(5000) { running.await(); waiting.forEach { it.await() } }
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

class RemoteThumbInvalidationTest {
    @get:Rule val tmp = TemporaryFolder()

    private val a = Connection("a", Protocol.SFTP, "A", "host-a", username = "me")
    private val b = Connection("b", Protocol.SMB, "B", "host-b", username = "me", share = "data")
    private val wiped = mutableListOf<String>()
    private val wipedAll = mutableListOf<Set<String>>()
    private val reconnected = mutableListOf<String>()

    private fun scopes() = RemoteThumbScopes(File(tmp.root, "scopes.json"))
    /** A record that is known to cover the disk cache (as after a first start). */
    private fun trusted() = scopes().also { it.wipeIfUntrusted {} }
    private fun loc(c: Connection) = Location.Remote(c.id, "/x", c.address, c.fingerprint)

    private fun invalidation(connections: MutableStateFlow<List<Connection>>, scopes: RemoteThumbScopes, failWipe: Boolean = false) =
        RemoteThumbInvalidation(connections, scopes,
            wipe = { synchronized(wiped) { wiped += it }; if (failWipe) error("killed mid-wipe") },
            wipeAll = { synchronized(wipedAll) { wipedAll += it }; if (failWipe) error("killed mid-wipe") },
            reconnect = { synchronized(reconnected) { reconnected += it } },
            dispatcher = Dispatchers.Unconfined)

    @Test fun wipesOnlyDeletedOrRepointedConnections() = runBlocking {
        val connections = MutableStateFlow(listOf(a, b))
        val job = invalidation(connections, trusted()).start(this)
        connections.value = listOf(a.copy(label = "renamed", startPath = "/x"), b) // cosmetic
        yield()
        connections.value = listOf(a.copy(label = "renamed", startPath = "/x"), b, Connection("c", Protocol.WEBDAV, "C", "host-c")) // added
        yield()
        assertTrue(wiped.isEmpty())
        connections.value = listOf(a.copy(host = "moved"), b) // endpoint changed; c deleted
        yield()
        assertEquals(listOf("a", "c"), wiped.sorted())
        connections.value = listOf(a.copy(host = "moved")) // b deleted
        yield()
        assertEquals(listOf("a", "b", "c"), wiped.sorted())
        connections.value = listOf(a.copy(host = "moved", username = "you")) // account changed
        yield()
        assertEquals(listOf("a", "a", "b", "c"), wiped.sorted())
        assertTrue(reconnected.isEmpty())
        job.cancel()
    }

    @Test fun sessionSettingChangesStopReadsWithoutWiping() = runBlocking {
        val pinned = a.copy(hostKey = TrustedHostKey("ssh-ed25519", "SHA256:abc"))
        val connections = MutableStateFlow(listOf(pinned, b))
        val job = invalidation(connections, trusted()).start(this)
        connections.value = listOf(pinned.copy(hostKey = null), b.copy(smbRequireEncryption = true))
        yield()
        assertTrue(wiped.isEmpty())
        assertEquals(listOf("a", "b"), reconnected.sorted())
        job.cancel()
    }

    @Test fun startReconcilesWhatTheProcessMissed() = runBlocking {
        val recorded = trusted()
        recorded.record(loc(a)) // a was later re-pointed while the app was dead
        recorded.record(loc(b)) // b is unchanged
        recorded.record(loc(Connection("gone", Protocol.SFTP, "G", "host-g"))) // deleted while dead
        val connections = MutableStateFlow(listOf(a.copy(host = "moved"), b))
        val job = invalidation(connections, scopes()).start(this) // fresh instance: reads the file
        yield()
        assertEquals(listOf("a", "gone"), wiped.sorted())
        assertTrue(wipedAll.isEmpty())
        assertEquals(setOf("b"), scopes().recorded.keys)
        job.cancel()
    }

    @Test fun anInterruptedWipeIsRedoneAtTheNextStart() = runBlocking {
        val recorded = trusted()
        recorded.record(loc(a))
        val connections = MutableStateFlow(listOf(a))
        val first = invalidation(connections, recorded, failWipe = true).start(this)
        connections.value = emptyList() // deleted; the wipe dies part-way
        yield()
        first.cancel()
        assertEquals(setOf("a"), scopes().recorded.keys)
        wiped.clear()
        val second = invalidation(MutableStateFlow(emptyList()), scopes()).start(this)
        yield()
        assertEquals(listOf("a"), wiped)
        assertTrue(scopes().recorded.isEmpty())
        second.cancel()
    }

    @Test fun scopeRecordHoldsNoPlainEndpoint() {
        scopes().record(loc(a))
        val text = File(tmp.root, "scopes.json").readText()
        assertFalse(text.contains("host-a"))
        assertFalse(text.contains(a.fingerprint))
    }

    // ---- a missing or unreadable record wipes every remote scope ----

    @Test fun aMissingRecordWipesEveryRemoteScopeOnce() = runBlocking {
        val first = invalidation(MutableStateFlow(listOf(a, b)), scopes()).start(this)
        yield()
        assertEquals(listOf(setOf("a", "b")), wipedAll)
        assertTrue(scopes().complete)
        first.cancel()
        val second = invalidation(MutableStateFlow(listOf(a, b)), scopes()).start(this)
        yield()
        assertEquals(1, wipedAll.size)
        assertTrue(wiped.isEmpty())
        second.cancel()
    }

    @Test fun anUnreadableRecordWipesEveryRemoteScopeAndStaysUntrustedUntilThen() = runBlocking {
        val file = File(tmp.root, "scopes.json")
        file.writeText("{\"complete\":true,\"scopes\":{\"a\":[") // torn write
        scopes().record(loc(a)) // tiles load before the start-up wipe: still not trusted on disk
        assertFalse(scopes().complete)
        val failing = invalidation(MutableStateFlow(listOf(a)), scopes(), failWipe = true).start(this)
        yield()
        failing.cancel()
        assertFalse(scopes().complete) // the wipe died: the next start wipes everything again
        wipedAll.clear()
        val job = invalidation(MutableStateFlow(listOf(a)), scopes()).start(this)
        yield()
        assertEquals(listOf(setOf("a")), wipedAll)
        assertTrue(scopes().complete)
        assertEquals(setOf("a"), scopes().recorded.keys) // recorded since; its identity is live
        job.cancel()
    }

    // ---- the wipe of the files and of the running pipeline ----

    private val codec = FakeCodec()
    private val source = FakeSource { codec.bitmap() }
    private val root by lazy { tmp.newFolder("thumbs") }
    private val pipeline by lazy {
        ThumbnailPipeline(MemoryThumbCache(1_000_000, codec::byteCount), DiskThumbCache(root, 1_000_000, codec),
            CoroutineScope(Dispatchers.Unconfined), source.loaders())
    }

    private fun wiping(connections: MutableStateFlow<List<Connection>>, scopes: RemoteThumbScopes) =
        RemoteThumbInvalidation(connections, scopes, pipeline::clearScope, pipeline::clearRemote, dispatcher = Dispatchers.Unconfined)

    /** A file of an earlier process. */
    private fun saved(scope: String) = File(root, "${DiskThumbCache.sha256(scope)}/${DiskThumbCache.sha256("x")}.webp")
        .apply { parentFile!!.mkdirs(); writeText("x") }

    /** A picture of the old server in memory would stay on screen if the wipe only deleted files. */
    @Test fun aRepointedConnectionAlsoLosesThePicturesInMemory() = runBlocking {
        fun show(connection: String) = pipeline.request(remoteFile(connection, "x.jpg"), 64).release()
        val connections = MutableStateFlow(listOf(a, b))
        val job = wiping(connections, trusted()).start(this)
        show("a"); show("b"); show("a"); show("b")
        assertEquals(2, source.started.size) // the second time from memory
        connections.value = listOf(a.copy(host = "moved"), b)
        yield()
        show("b")
        assertEquals(2, source.started.size)
        show("a")
        assertEquals(3, source.started.size)
        job.cancel()
    }

    @Test fun theStartWipesTheFilesOfADeletedConnection() = runBlocking {
        val gone = saved("gone")
        trusted().record(loc(Connection("gone", Protocol.SFTP, "G", "host-g")))
        val job = wiping(MutableStateFlow(emptyList()), scopes()).start(this)
        yield()
        assertFalse(gone.exists())
        assertTrue(scopes().recorded.isEmpty())
        job.cancel()
    }

    @Test fun aWipeThatLeavesFilesKeepsTheRecord() = runBlocking {
        for (trusted in listOf(true, false)) {
            saved("gone")
            (if (trusted) trusted() else scopes()).record(loc(Connection("gone", Protocol.SFTP, "G", "host-g")))
            root.setWritable(false)
            try {
                org.junit.Assume.assumeFalse("running as root", root.canWrite())
                val job = wiping(MutableStateFlow(emptyList()), scopes()).start(this)
                yield()
                assertEquals(setOf("gone"), scopes().recorded.keys)
                assertEquals(trusted, scopes().complete)
                job.cancel()
            } finally {
                root.setWritable(true)
                File(tmp.root, "scopes.json").delete()
            }
        }
    }

    /** Otherwise the next tile would find the scope in memory, and its picture would be saved without a record. */
    @Test fun aRecordThatCouldNotBeWrittenIsWrittenForTheNextTile() {
        val scopes = trusted()
        val blocker = File(tmp.root, "scopes.json.tmp").apply { mkdir() }
        try { scopes.record(loc(a)); fail() } catch (e: java.io.IOException) { /* the tile fails */ }
        assertTrue(scopes().recorded.isEmpty())
        blocker.delete()
        scopes.record(loc(a))
        assertEquals(setOf("a"), scopes().recorded.keys)
    }

    @Test fun withoutARecordOnlyLocalAndDocumentPicturesStay() = runBlocking {
        val kept = listOf(ThumbKey.SCOPE_LOCAL, ThumbKey.SCOPE_DOCUMENT).map(::saved)
        val wiped = listOf("a", "deleted-long-ago").map(::saved)
        pipeline.request(remoteFile("a", "x.jpg"), 64).release()
        val job = wiping(MutableStateFlow(listOf(a)), scopes()).start(this)
        yield()
        assertTrue(kept.all { it.exists() })
        assertTrue(wiped.none { it.exists() })
        pipeline.request(remoteFile("a", "x.jpg"), 64).release()
        assertEquals(2, source.started.size) // gone from memory too
        job.cancel()
    }
}

class RemoteDecodeBudgetTest {
    private val budget = dev.muntedcrocodile.filexplorer.thumbs.sources.Sampling::pixelBudget
    private fun box(w: Int?, h: Int?, px: Int) = dev.muntedcrocodile.filexplorer.thumbs.sources.AndroidThumbDecoders.videoBox(w, h, px)

    @Test fun videoFramesDecodeWithinTheSharedPixelBudgetWhateverTheMetadataSays() {
        val sizes = listOf(3840 to 2160, 1080 to 1920, 100 to 100, 20_000 to 200, 200 to 20_000, 1 to 1,
            1 to 100_000, 65_535 to 1, Int.MAX_VALUE to 1, 1 to Int.MAX_VALUE)
        for (px in listOf(1, 48, 128, 256, 270, 512, 4096)) {
            for ((w, h) in sizes) {
                val b = box(w, h, px).toLong()
                // Any aspect-preserving fit of the real frame into b×b has area ≤ b².
                assertTrue("$w×$h@$px", b * b <= budget(px))
                assertTrue(b >= 1)
            }
            assertTrue(box(null, 10, px).toLong().let { it * it } <= budget(px))
        }
        // Honest metadata still gets the planned size.
        val p = dev.muntedcrocodile.filexplorer.thumbs.sources.Sampling.plan(3840, 2160, 256)
        assertEquals(maxOf(p.scaledWidth, p.scaledHeight), box(3840, 2160, 256))
        assertEquals(724, box(1, 100_000, 256)) // floor(sqrt(8 * 256²))
    }
}
