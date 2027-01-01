// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.thumbs.LifoLimiter
import dev.muntedcrocodile.filexplorer.thumbs.ThumbPlans
import dev.muntedcrocodile.filexplorer.thumbs.sources.ThumbKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class RemoteThumbFetcherTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Remote files by "connection:path"; counts borrows per connection. */
    private class Server : IdleSessionBorrower {
        val files = ConcurrentHashMap<String, FakeFile>()
        val borrows = ConcurrentHashMap<String, AtomicInteger>()
        @Volatile var available = true

        override suspend fun <T> withIdleSession(target: Location.Remote, block: suspend (RemoteReader) -> T): T? {
            borrows.getOrPut(target.connectionId) { AtomicInteger() }.incrementAndGet()
            if (!available) return null
            return block { path, offset -> files.getValue("${target.connectionId}:$path").open(offset) }
        }

        fun borrowsOf(c: String) = borrows[c]?.get() ?: 0
    }

    /** Decodes to descriptive strings; records staged files. */
    private class Decoders(var exifSize: Pair<Int, Int>? = null) : RemoteDecoders<String> {
        val staged = Collections.synchronizedList(mutableListOf<File>())
        override fun imageSize(bytes: ByteArray) = exifSize
        /** Pictures up to this many bytes are broken. */
        var brokenUpTo = 0
        var videoFailure: RuntimeException? = null
        override fun decodeImage(bytes: ByteArray, px: Int, orientation: Int) =
            if (bytes.size <= brokenUpTo) null else "image:${bytes.size}:o$orientation"
        override fun decodeFile(kind: ThumbKind, file: File, px: Int): String? {
            staged += file
            return if (kind == ThumbKind.IMAGE && file.length() <= brokenUpTo) null else "${kind.name.lowercase()}:${file.length()}"
        }
        override fun videoFrame(source: BlockReader, px: Int): String? {
            videoFailure?.let { throw it }
            val buf = ByteArray(100)
            return if (source.readAt(source.size - 100, buf, 0, 100) == 100) "video:${buf.last()}" else null
        }
    }

    private val jobs = MutableStateFlow<List<JobSnapshot>>(emptyList())
    private val server = Server()
    private val decoders = Decoders()
    private val limiter = LifoLimiter(RemoteThumbFetcher.MAX_PARALLEL)

    private fun fetcher(deadline: Long = RemoteThumbFetcher.DEADLINE_MILLIS) =
        RemoteThumbFetcher(server, JobPressure(jobs), decoders, PrivateTempFiles(File(tmp.root, "thumbs-tmp")), deadline, limiter = limiter)

    private fun put(conn: String, name: String, data: ByteArray, reported: Long? = data.size.toLong()): Entry {
        server.files["$conn:/m/$name"] = FakeFile(data)
        return Entry(Location.Remote(conn, "/m/$name"), name, EntryType.FILE, size = reported)
    }

    private fun file(conn: String, name: String) = server.files.getValue("$conn:/m/$name")

    private fun busy(vararg connections: String) {
        jobs.value = connections.map { jobOn(it) }
    }

    @Test fun usesTheEmbeddedExifThumbnailFromTheHeadOnly() = runBlocking {
        decoders.exifSize = 200 to 150
        val e = put("c1", "p.jpg", Jpeg.file(tail = 200_000))
        assertEquals("image:${Jpeg.THUMB.size}:o6", fetcher().fetch(e, 128))
        assertEquals(listOf(0L), file("c1", "p.jpg").opened)
    }

    @Test fun smallExifThumbnailFallsBackToTheWholeCappedFile() = runBlocking {
        decoders.exifSize = 160 to 120
        val data = Jpeg.file(tail = 200_000)
        val e = put("c1", "p.jpg", data)
        assertEquals("image:${data.size}", fetcher().fetch(e, 256))
        // The head stream is continued, not re-read.
        assertEquals(listOf(0L), file("c1", "p.jpg").opened)
        assertTrue(decoders.staged.none { it.exists() })
    }

    /** As for local files: the tile is marked as failed, and the status line counts it. */
    @Test fun aBrokenPictureOrVideoFails() = runBlocking {
        decoders.brokenUpTo = 200_000
        for (size in listOf(14, 200_000)) { // read whole with the head, and staged in a file
            try { fetcher().fetch(put("c1", "p$size.png", bytes(size)), 128); fail() } catch (ex: ThumbFetchException) {
                assertEquals(RemoteThumbFetcher.BROKEN, ex.message)
            }
        }
        decoders.videoFailure = IllegalArgumentException("setDataSource failed")
        try { fetcher().fetch(put("c1", "v.mp4", bytes(500)), 128); fail() } catch (ex: IllegalArgumentException) { /* Failed */ }
        assertEquals(0, limiter.running)
    }

    @Test fun aBrokenEmbeddedThumbnailFallsBackToThePicture() = runBlocking {
        decoders.exifSize = 200 to 150
        decoders.brokenUpTo = Jpeg.THUMB.size
        val data = Jpeg.file(tail = 200_000)
        assertEquals("image:${data.size}", fetcher().fetch(put("c1", "p.jpg", data), 128))
    }

    @Test fun serverSendingMoreThanReportedFails() = runBlocking {
        val e = put("c1", "big.png", bytes(300_000), reported = 100_000)
        try { fetcher().fetch(e, 128); fail() } catch (ex: ThumbFetchException) { assertEquals(CappedReader.OVER_REPORTED, ex.message) }
        assertTrue(File(tmp.root, "thumbs-tmp").listFiles().isNullOrEmpty())
    }

    @Test fun pdfIsStagedPrivatelyAndDeleted() = runBlocking {
        val e = put("c1", "d.pdf", bytes(70_000))
        assertEquals("pdf:70000", fetcher().fetch(e, 128))
        val staged = decoders.staged.single()
        assertEquals(File(tmp.root, "thumbs-tmp"), staged.parentFile)
        assertFalse(staged.exists())
    }

    @Test fun videoReadsThroughRangedBlocks() = runBlocking {
        val data = bytes(500_000)
        val e = put("c1", "v.mp4", data)
        assertEquals("video:${data.last()}", fetcher().fetch(e, 128))
        assertTrue(file("c1", "v.mp4").opened.single() > 0) // seeked straight to the tail
    }

    @Test fun skippedEntriesAreNeverFetched() = runBlocking {
        val e = put("c1", "huge.jpg", bytes(10), reported = ThumbPlans.REMOTE_MAX_BYTES + 1)
        assertNull(fetcher().fetch(e, 128))
        assertEquals(0, server.borrowsOf("c1"))
    }

    @Test fun noPromptFreeSessionMeansIconNotFailure() = runBlocking {
        server.available = false
        val e = put("c1", "p.jpg", bytes(100))
        assertNull(fetcher().fetch(e, 128)) // null = ThumbState.Icon, not Failed
        assertEquals(1, server.borrowsOf("c1"))
        assertEquals(0, limiter.running)
    }

    @Test fun jobPressureBlocksNewFetchesOnThatConnectionOnly() = runBlocking {
        busy("c1")
        val f = fetcher()
        val one = async(Dispatchers.Default) { f.fetch(put("c1", "a.pdf", bytes(1000)), 64) }
        val two = async(Dispatchers.Default) { f.fetch(put("c2", "b.pdf", bytes(2000)), 64) }
        assertEquals("pdf:2000", withTimeout(5000) { two.await() })
        delay(100)
        assertFalse(one.isCompleted)
        assertEquals(0, server.borrowsOf("c1"))
        assertEquals(0, limiter.running) // a blocked fetch holds no permit
        jobs.value = emptyList()
        assertEquals("pdf:1000", withTimeout(5000) { one.await() })
    }

    /** With the limiter the app uses: more fetches than two would crowd a phone's link and the servers. */
    @Test fun twoFetchesRunAtOnceAppWide() = runBlocking {
        val f = RemoteThumbFetcher(server, JobPressure(jobs), decoders, PrivateTempFiles(File(tmp.root, "thumbs-tmp")))
        val gate = CountDownLatch(1)
        val names = (1..4).map { "c$it" }
        val all = names.map { c ->
            val e = put(c, "a.pdf", bytes(100))
            file(c, "a.pdf").gate = gate
            async(Dispatchers.Default) { f.fetch(e, 64) }
        }
        fun reading() = names.count { file(it, "a.pdf").reading.count == 0L }
        withTimeout(5000) { while (reading() < 2) delay(5) }
        delay(100)
        assertEquals(2, reading())
        gate.countDown()
        assertEquals(List(4) { "pdf:100" }, withTimeout(5000) { all.awaitAll() })
    }

    @Test fun jobPressureCancelsInFlightFetchesOnThatConnectionOnly() = runBlocking {
        val f = fetcher()
        val a = put("c1", "a.pdf", bytes(5000))
        val b = put("c2", "b.pdf", bytes(6000))
        val gateA = CountDownLatch(1).also { file("c1", "a.pdf").gate = it }
        val gateB = CountDownLatch(1).also { file("c2", "b.pdf").gate = it }
        val one = async(Dispatchers.Default) { f.fetch(a, 64) }
        val two = async(Dispatchers.Default) { f.fetch(b, 64) }
        assertTrue(file("c1", "a.pdf").reading.await(5, TimeUnit.SECONDS))
        assertTrue(file("c2", "b.pdf").reading.await(5, TimeUnit.SECONDS))
        assertEquals(2, limiter.running)

        busy("c1")
        val first = file("c1", "a.pdf").streams.first()
        withTimeout(5000) { while (!first.closed) delay(5) }
        delay(50)
        // Abandoned, not failed: still loading, permit returned, c2 untouched.
        assertFalse(one.isCompleted)
        assertEquals(1, limiter.running)
        assertFalse(file("c2", "b.pdf").streams.single().closed)
        assertEquals(1, server.borrowsOf("c1"))

        gateB.countDown()
        assertEquals("pdf:6000", withTimeout(5000) { two.await() })

        // Pressure ends: the c1 fetch re-queues and completes.
        gateA.countDown()
        jobs.value = emptyList()
        assertEquals("pdf:5000", withTimeout(5000) { one.await() })
        assertEquals(2, server.borrowsOf("c1"))
        assertEquals(0, limiter.running)
        assertTrue(File(tmp.root, "thumbs-tmp").listFiles().isNullOrEmpty())
    }

    @Test fun borrowRefusedBecauseOfAJobWaitsInsteadOfShowingIcon() = runBlocking {
        // The borrower refuses; by then a job has started on c1: keep loading, retry later.
        val refusing = object : IdleSessionBorrower {
            val calls = AtomicInteger()
            override suspend fun <T> withIdleSession(target: Location.Remote, block: suspend (RemoteReader) -> T): T? {
                if (calls.incrementAndGet() == 1) { busy("c1"); return null }
                return server.withIdleSession(target, block)
            }
        }
        val f = RemoteThumbFetcher(refusing, JobPressure(jobs), decoders, PrivateTempFiles(File(tmp.root, "thumbs-tmp")), limiter = limiter)
        val e = put("c1", "a.pdf", bytes(100))
        val one = async(Dispatchers.Default) { f.fetch(e, 64) }
        delay(100)
        assertFalse(one.isCompleted)
        jobs.value = emptyList()
        assertEquals("pdf:100", withTimeout(5000) { one.await() })
        assertEquals(2, refusing.calls.get())
    }

    @Test fun aDrippingServerHitsTheDeadlineAndFreesItsSlot() = runBlocking {
        val e = put("c1", "slow.pdf", bytes(5000))
        file("c1", "slow.pdf").dripMillis = 20 // 5000 bytes would take ~100 s
        val started = System.nanoTime()
        try { fetcher(deadline = 300).fetch(e, 64); fail() } catch (ex: ThumbFetchTimeout) { /* Failed, not Loading */ }
        assertTrue((System.nanoTime() - started) / 1_000_000 < 5000)
        assertEquals(0, limiter.running)
        assertTrue(file("c1", "slow.pdf").streams.single().closed)
        assertTrue(File(tmp.root, "thumbs-tmp").listFiles().isNullOrEmpty())
    }

    @Test fun exifFollowUpBytesAreNotReadTwice() = runBlocking {
        decoders.exifSize = 10 to 10 // too small: whole file needed
        val data = Jpeg.file(Jpeg.tiff(), padding = 65_490, tail = 100_000)
        val e = put("c1", "p.jpg", data)
        assertEquals("image:${data.size}", fetcher().fetch(e, 256))
        // Head, then the follow-up range, then the rest: one stream, read straight through.
        assertEquals(listOf(0L), file("c1", "p.jpg").opened)
    }

    @Test fun scrollingAwayCancelsAndClosesTheStream() = runBlocking {
        val f = fetcher()
        val e = put("c1", "a.pdf", bytes(5000))
        file("c1", "a.pdf").gate = CountDownLatch(1)
        val one = async(Dispatchers.Default) { f.fetch(e, 64) }
        assertTrue(file("c1", "a.pdf").reading.await(5, TimeUnit.SECONDS))
        one.cancel()
        try { withTimeout(5000) { one.await() }; fail() } catch (ex: CancellationException) { /* expected */ }
        assertTrue(file("c1", "a.pdf").streams.single().closed)
        assertEquals(0, limiter.running)
        assertTrue(File(tmp.root, "thumbs-tmp").listFiles().isNullOrEmpty())
    }
}
