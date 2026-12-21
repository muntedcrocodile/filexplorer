// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.ConnectionStore
import dev.muntedcrocodile.filexplorer.remote.ProtocolSession
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.RemotePrompts
import dev.muntedcrocodile.filexplorer.remote.RemoteStat
import dev.muntedcrocodile.filexplorer.remote.Secrets
import dev.muntedcrocodile.filexplorer.remote.SessionPool
import dev.muntedcrocodile.filexplorer.remote.TrustedHostKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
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
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The real store, pool and prompt-free credentials, with protocol sessions faked at the opener. */
class PoolIdleSessionBorrowerTest {
    @get:Rule val tmp = TemporaryFolder()

    private val pin = TrustedHostKey("ssh-ed25519", "SHA256:abc")
    private val profile = Connection("a", Protocol.SFTP, "server", "host", username = "me", hostKey = pin)
    private val store by lazy { ConnectionStore(File(tmp.root, "conn"), File(tmp.root, "nb"), null) }
    private val files = ConcurrentHashMap<String, FakeFile>()
    private val opened = AtomicInteger()
    private val sessions = mutableListOf<FakeSession>()

    private inner class FakeSession : ProtocolSession {
        @Volatile override var alive = true
        @Volatile var aborted = false
        val streams = mutableListOf<FakeStream>()
        override fun openInput(path: String, offset: Long): InputStream =
            (files[path] ?: throw FsException(FsError.NOT_FOUND, "Not found: $path")).open(offset).also { synchronized(streams) { streams += it } }
        override fun abort() { aborted = true; close() }
        override fun close() { alive = false; synchronized(streams) { streams.forEach { it.close() } } }
        override fun list(path: String): List<RemoteStat> = emptyList()
        override fun stat(path: String): RemoteStat = throw UnsupportedOperationException()
        override fun openOutput(path: String, append: Boolean): OutputStream = throw AssertionError("thumbnails never write")
        override fun mkdir(path: String) = throw AssertionError("thumbnails never write")
        override fun createFile(path: String) = throw AssertionError("thumbnails never write")
        override fun delete(path: String) = throw AssertionError("thumbnails never write")
        override fun rename(from: String, to: String) = throw AssertionError("thumbnails never write")
        override fun capabilities() = Capabilities()
    }

    /** Thumbnail pool whose "protocol login" asks the prompt-free credentials for the password, as SFTP/SMB/WebDAV do. */
    private fun pool(): SessionPool {
        val creds = PromptFreeCredentials(store)
        return SessionPool(store::get, creds, scheduleReaper = false, opener = { c ->
            opened.incrementAndGet()
            creds.password(c, retry = false)
            FakeSession().also { synchronized(sessions) { sessions += it } }
        })
    }

    private fun borrower(pool: SessionPool = pool()) = PoolIdleSessionBorrower(PoolThumbSessions(store, pool))

    private val jobs = MutableStateFlow<List<JobSnapshot>>(emptyList())
    private val limiter = RemoteThumbLimiter()
    private val decoders = object : RemoteDecoders<String> {
        override fun imageSize(bytes: ByteArray): Pair<Int, Int>? = null
        override fun decodeImage(bytes: ByteArray, px: Int, orientation: Int) = "image:${bytes.size}"
        override fun decodeImageFile(file: File, px: Int) = "file:${file.length()}"
        override fun videoFrame(source: BlockReader, px: Int): String? = null
        override fun pdfPage(file: File, px: Int) = "pdf:${file.length()}"
    }

    private fun fetcher(b: IdleSessionBorrower) = RemoteThumbFetcher(RemoteThumbPolicy(), b, limiter,
        SnapshotJobPressure(jobs) { setOf(it.title) }, decoders, PrivateTempFiles(File(tmp.root, "thumbs-tmp")))

    private fun location(path: String, conn: Connection = profile) = Location.Remote(conn.id, path, conn.address, conn.fingerprint)

    private fun entry(name: String, data: ByteArray, reported: Long = data.size.toLong(), conn: Connection = profile): Entry {
        files["/m/$name"] = FakeFile(data)
        return Entry(location("/m/$name", conn), name, EntryType.FILE, size = reported)
    }

    private fun signedIn() = store.save(profile, Secrets(password = "pw"))

    private fun assertNoPrompts() = assertTrue(RemotePrompts.pending.value.isEmpty())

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
        val seen = mutableListOf<String>()
        val watching = SessionPool(store::get, PromptFreeCredentials(store), scheduleReaper = false, opener = { c ->
            seen += c.host; opened.incrementAndGet(); FakeSession()
        })
        assertNull(fetcher(borrower(watching)).fetch(e, 64))
        assertEquals(0, opened.get())
        assertTrue(seen.isEmpty())
    }

    @Test fun noUsableSecretMeansIconWithoutPromptAndOneAttemptOnly() = runBlocking {
        store.save(profile) // nothing saved or entered this session
        val b = borrower()
        val f = fetcher(b)
        val e = entry("a.pdf", bytes(100))
        // A prompt would block for minutes; the refusal must be immediate.
        assertNull(withTimeout(5000) { f.fetch(e, 64) })
        assertNoPrompts()
        assertEquals(1, opened.get())
        // The refusal is remembered: no login per tile.
        assertNull(withTimeout(5000) { f.fetch(entry("b.pdf", bytes(50)), 64) })
        assertEquals(1, opened.get())
        // After sign-in elsewhere and a Refresh, it tries again and succeeds.
        store.remember(profile.id, Secrets(password = "pw"))
        b.forget(profile.id)
        assertEquals("pdf:100", withTimeout(5000) { f.fetch(e, 64) })
        assertEquals(2, opened.get())
        assertNoPrompts()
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
        delay(100)
        assertFalse(two.isCompleted) // waits for the session, not an icon
        assertEquals(2, limiter.active)
        gate.countDown()
        assertEquals("pdf:3000", withTimeout(5000) { one.await() })
        assertEquals("pdf:4000", withTimeout(5000) { two.await() })
        assertEquals(1, opened.get()) // the second reused the idle session
    }

    @Test fun pressureMidFetchAbortsTheSessionAndRequeues() = runBlocking {
        signedIn()
        val f = fetcher(borrower())
        val a = entry("a.pdf", bytes(3000))
        val gate = CountDownLatch(1).also { files.getValue("/m/a.pdf").gate = it }
        val one = async(Dispatchers.Default) { f.fetch(a, 64) }
        assertTrue(files.getValue("/m/a.pdf").reading.await(5, TimeUnit.SECONDS))
        jobs.value = listOf(JobSnapshot("j", "ops.transfer", profile.id, JobStatus.RUNNING))
        withTimeout(5000) { while (!sessions.first().aborted) delay(5) }
        delay(50)
        assertFalse(one.isCompleted) // Loading, not Failed
        assertEquals(0, limiter.active)
        gate.countDown()
        jobs.value = emptyList()
        assertEquals("pdf:3000", withTimeout(5000) { one.await() })
        assertEquals(2, opened.get()) // the aborted session was discarded, not reused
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
        assertEquals(0, limiter.active)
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
}

class RemoteThumbInvalidationTest {
    private val a = Connection("a", Protocol.SFTP, "A", "host-a", username = "me")
    private val b = Connection("b", Protocol.SMB, "B", "host-b", username = "me", share = "data")

    @Test fun wipesOnlyDeletedOrRepointedConnections() = runBlocking {
        val connections = MutableStateFlow(listOf(a, b))
        val wiped = mutableListOf<String>()
        val job = RemoteThumbInvalidation(connections, { synchronized(wiped) { wiped += it } }, Dispatchers.Unconfined).start(this)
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
        job.cancel()
    }
}

class RemoteDecodeBudgetTest {
    @Test fun videoFramesDecodeWithinTheSharedPixelBudget() {
        val sizes = listOf(3840 to 2160, 1080 to 1920, 100 to 100, 20_000 to 200, 200 to 20_000, 1 to 1)
        for (px in listOf(48, 128, 270, 512)) for ((w, h) in sizes) {
            val box = AndroidRemoteDecoders.videoBox(w, h, px)
            val p = dev.muntedcrocodile.filexplorer.thumbs.sources.Sampling.plan(w, h, px)
            // The retriever keeps the aspect ratio inside box×box, so it decodes exactly the plan's size.
            assertEquals(maxOf(p.scaledWidth, p.scaledHeight), box)
            assertTrue("$w×$h@$px", p.scaledWidth.toLong() * p.scaledHeight <= dev.muntedcrocodile.filexplorer.thumbs.sources.Sampling.pixelBudget(px))
        }
        assertEquals(256, AndroidRemoteDecoders.videoBox(null, 10, 128))
    }
}
