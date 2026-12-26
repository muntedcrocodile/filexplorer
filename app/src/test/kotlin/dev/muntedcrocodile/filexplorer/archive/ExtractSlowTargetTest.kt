// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.CancelStatus
import dev.muntedcrocodile.filexplorer.jobs.ForegroundSession
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.JobForeground
import dev.muntedcrocodile.filexplorer.jobs.JobJournal
import dev.muntedcrocodile.filexplorer.jobs.JobQueue
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import dev.muntedcrocodile.filexplorer.ops.TransferJob
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Extraction to storage where every single write costs time, as on Android's shared storage. */
class ExtractSlowTargetTest {
    private val root = TestEnv.init()
    private val out = Files.createDirectory(root.resolve("out"))
    private val zip = root.resolve("input.zip")
    /** The length of each write that reached the storage. */
    private val writes = CopyOnWriteArrayList<Int>()
    private var beforeWrite: (length: Int) -> Unit = {}
    /** Every look at the storage: a stat, a listing or an open for reading. */
    private val looks = CopyOnWriteArrayList<String>()

    init {
        FileSystems.register(object : FileSystem by JavaIoFileSystem {
            override fun handles(location: Location) = location is Location.Local && location.path.startsWith(out.toString())
            override fun stat(location: Location) = JavaIoFileSystem.stat(location).also { looks.add("stat ${location.name}") }
            override fun list(dir: Location) = JavaIoFileSystem.list(dir).also { looks.add("list ${dir.name}") }
            override fun openInput(location: Location, offset: Long) =
                JavaIoFileSystem.openInput(location, offset).also { looks.add("read ${location.name}") }
            override fun writeWithReceipt(location: Location, write: (OutputStream) -> Unit) = super<FileSystem>.writeWithReceipt(location, write)
            override fun openOutput(location: Location): OutputStream = object : FilterOutputStream(JavaIoFileSystem.openOutput(location)) {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    beforeWrite(len)
                    out.write(b, off, len)
                    writes.add(len)
                }
            }
        })
    }

    @After fun cleanup() {
        FileSystems.register(JavaIoFileSystem)
        root.toFile().deleteRecursively()
    }

    /** Random bytes don't shrink, so the ZIP decoder returns about 512 of them at a time. */
    private fun archive(size: Int): ByteArray {
        val content = ByteArray(size).also { Random(1).nextBytes(it) }
        ZipOutputStream(Files.newOutputStream(zip)).use {
            it.putNextEntry(ZipEntry("file"))
            it.write(content)
            it.closeEntry()
        }
        return content
    }

    private val spec get() = ExtractJob.spec(zip.loc(), null, out.loc(), null, null)
    private fun names() = out.toFile().list()!!.toList()

    /** After [patience], a cancelled job loses its slot. */
    private fun queued(patience: Long = 30_000, test: suspend (JobQueue, id: String) -> Unit) = runBlocking {
        val owner = Executors.newSingleThreadExecutor()
        val foreground = object : JobForeground {
            override fun start(session: ForegroundSession) = session.promoted()
            override fun stop(session: ForegroundSession) = Unit
        }
        try {
            withTimeout(60_000) {
                val journal = Files.createTempDirectory(root, "jobs").toFile()
                val queue = JobQueue({ JobJournal(journal) }, mapOf(ExtractJob.kind to ExtractJob), foreground,
                    { error("No Android context") }, owner, { delay(patience) }, abortMillis = 0) { true }
                queue.start()
                test(queue, queue.submit(ExtractJob.kind, "Job", spec))
            }
        } finally {
            owner.shutdown()
            assertTrue(owner.awaitTermination(30, TimeUnit.SECONDS))
        }
    }

    private suspend fun JobQueue.await(id: String, ready: (JobSnapshot) -> Boolean) =
        jobs.first { all -> all.any { it.id == id && ready(it) } }.single { it.id == id }

    @Test fun smallDecodedPiecesAreCollectedBeforeTheyAreWritten() {
        val content = archive(3 shl 20)
        val job = FakeJobContext()
        runBlocking { ExtractJob.run(spec, job) }
        assertArrayEquals(content, Files.readAllBytes(out.resolve("file")))
        assertEquals(content.size, writes.sum())
        assertTrue("${writes.size} writes", writes.size <= 50)
        assertTrue("${writes.max()} bytes in one write", writes.max() <= 64 * 1024)
    }

    @Test fun aCopyOutOfAnArchiveAlsoCollectsSmallPieces() {
        val content = archive(3 shl 20)
        val job = FakeJobContext()
        val copy = JSONObject().put("sources", JSONArray().put(Location.Archive(zip.loc(), "file").toJson()))
            .put("dest", out.loc().toJson()).put("move", false)
        // Its clock stands still. A slow machine would write more often.
        runBlocking { TransferJob.run(copy, object : JobContext by job { override fun nanoTime() = 0L }) }
        assertEquals("${job.results}", ItemOutcome.DONE, job.results.single().outcome)
        assertArrayEquals(content, Files.readAllBytes(out.resolve("file")))
        assertEquals(content.size, writes.sum())
        assertTrue("${writes.size} writes", writes.size <= 50)
    }

    /** Looking at a folder while a file in it is being written could slow the write down. */
    @Test fun nothingLooksAtTheFolderWhileAFileIsWritten() {
        archive(3 shl 20)
        val before = CopyOnWriteArrayList<Int>()
        beforeWrite = { before.add(looks.size) }
        runBlocking { ExtractJob.run(spec, FakeJobContext()) }
        assertTrue("${before.size} writes", before.size > 10)
        assertTrue(before.first() > 0) // the looks before the file are seen
        assertEquals(emptyList<String>(), looks.subList(before.first(), before.last()).toList())
    }

    @Test fun cancelStopsInsideAFileAndLeavesNothing() {
        archive(3 shl 20)
        val registered = CountDownLatch(1)
        // Slow enough for progress to show. From the tenth write on, storage waits until Cancel is known.
        beforeWrite = { Thread.sleep(50); if (writes.size >= 10) registered.await() }
        queued { queue, id ->
            // Progress within the file shows before its end.
            val running = queue.await(id) { it.bytesDone > 0 || it.status.finished }
            assertEquals(JobStatus.RUNNING, running.status)
            assertEquals("file", running.current)
            val cancel = queue.cancel(id)
            queue.await(id) { it.cancelling || it.status.finished }
            registered.countDown()
            assertEquals(CancelStatus.CANCELLED, cancel.first { it != CancelStatus.CANCELLING })
            assertTrue("${writes.size} writes", writes.size <= 20) // of 49
            val job = queue.await(id) { it.status.finished }
            assertEquals(JobStatus.CANCELLED, job.status)
            assertEquals(emptyList<Any>(), job.results)
            assertEquals(emptyList<String>(), names())
        }
    }

    @Test fun pauseStopsInsideAFileAndResumeFinishesIt() {
        val content = archive(3 shl 20)
        val registered = CountDownLatch(1)
        beforeWrite = { Thread.sleep(50); if (writes.size >= 10) registered.await() }
        queued { queue, id ->
            queue.await(id) { it.bytesDone > 0 }
            queue.pause(id)
            queue.await(id) { it.status == JobStatus.PAUSED }
            registered.countDown()
            delay(1000) // by now it has looked
            val paused = writes.size
            assertTrue(writes.sum() < content.size)
            delay(500)
            assertEquals(paused, writes.size)
            assertTrue("file" !in names())
            queue.resume(id)
            assertEquals(JobStatus.COMPLETED, queue.await(id) { it.status.finished }.status)
            assertArrayEquals(content, Files.readAllBytes(out.resolve("file")))
        }
    }

    /** A single write can hang for longer than the queue waits. */
    @Test fun lastWriteThatReturnsLongAfterCancelPublishesNothing() {
        val content = archive(1000)
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        beforeWrite = { writing.countDown(); release.await() }
        queued(patience = 0) { queue, id ->
            withContext(Dispatchers.IO) { writing.await() }
            val cancel = queue.cancel(id)
            queue.await(id) { it.current == "Waiting for storage to answer. Other jobs can start." }
            assertEquals(CancelStatus.CANCELLING, cancel.value)
            release.countDown()
            assertEquals(CancelStatus.CANCELLED, cancel.first { it != CancelStatus.CANCELLING })
            assertEquals(content.size, writes.sum()) // complete, and still no file
            assertEquals(emptyList<String>(), names())
            assertEquals(emptyList<Any>(), queue.await(id) { it.status.finished }.results)
        }
    }

    /** The last piece is written after the last byte was decoded. */
    @Test fun failureOfTheLastWriteFailsTheFile() {
        for (size in listOf(1000, 100_000)) {
            archive(size)
            writes.clear()
            var refused = 0
            beforeWrite = { length ->
                if (writes.sum() + length == size) {
                    refused++
                    throw IOException("No space left on device")
                }
            }
            val job = FakeJobContext()
            runBlocking { ExtractJob.run(spec, job) }
            assertEquals(1, refused)
            val failed = job.results.single { it.outcome == ItemOutcome.FAILED }
            assertEquals("file", failed.name)
            assertTrue(failed.message, "No space left" in failed.message.orEmpty())
            assertEquals(emptyList<String>(), names())
        }
    }
}
