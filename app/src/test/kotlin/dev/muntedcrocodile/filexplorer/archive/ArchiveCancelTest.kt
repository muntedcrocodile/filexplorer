// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ForegroundSession
import dev.muntedcrocodile.filexplorer.jobs.JobForeground
import dev.muntedcrocodile.filexplorer.jobs.JobJournal
import dev.muntedcrocodile.filexplorer.jobs.JobQueue
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import dev.muntedcrocodile.filexplorer.search.Search
import dev.muntedcrocodile.filexplorer.search.SearchQuery
import dev.muntedcrocodile.filexplorer.workspace.WorkspaceStore
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Cancel, and leaving a folder, stop work inside an archive that would go on for many seconds or minutes. */
class ArchiveCancelTest {
    private lateinit var root: Path
    private lateinit var out: Path

    @Before fun setup() { root = TestEnv.init(); out = Files.createDirectory(root.resolve("out")) }
    @After fun cleanup() { root.toFile().deleteRecursively() }

    private fun header(name: String, size: Long) = ByteArray(512).also {
        TarArchiveEntry(name).apply { this.size = size }.writeEntryHeader(it,
            org.apache.commons.compress.archivers.zip.ZipEncodingHelper.getZipEncoding("UTF-8"), true)
    }

    /** Repetitive enough to pack in little time, but within the limit on the compression ratio. */
    private val block = ByteArray(4 shl 20).also { b -> ByteArray(64 * 1024).also { Random(1).nextBytes(it) }.let { r -> for (i in b.indices step r.size) r.copyInto(b, i) } }

    /** 8 GiB in many compressed streams, one after the other. A computer reads it in minutes. */
    private fun compressedTar(): Path = root.resolve("slow.tar.bz2").also { path ->
        fun packed(bytes: ByteArray) = ByteArrayOutputStream().also { o -> BZip2CompressorOutputStream(o).use { it.write(bytes) } }.toByteArray()
        val one = packed(block)
        Files.newOutputStream(path).use { o ->
            o.write(packed(header("big", 8L shl 30)))
            repeat(((8L shl 30) / block.size).toInt()) { o.write(one) }
            o.write(packed(header("last", 0) + ByteArray(1024)))
        }
    }

    /** A plain TAR with one member of [size] that takes no space on the disk, and a small one after it. */
    private fun sparseTar(size: Long): Path = root.resolve("sparse.tar").also { path ->
        RandomAccessFile(path.toFile(), "rw").use {
            it.write(header("big", size))
            it.seek(512 + size)
            it.write(header("last", 0))
            it.setLength(it.filePointer + 1024)
        }
    }

    /** 32 MB, which take a computer more than a second to unpack and much longer to pack. */
    private fun sevenZ(password: String? = null): Path = root.resolve("slow.7z").also { path ->
        if (Files.exists(path)) return path
        val random = ByteArray(4 shl 20).also { Random(2).nextBytes(it) }
        (if (password == null) SevenZOutputFile(path.toFile()) else SevenZOutputFile(path.toFile(), password.toCharArray())).use { z ->
            z.setContentCompression(SevenZMethod.BZIP2)
            z.putArchiveEntry(SevenZArchiveEntry().apply { name = "big" })
            repeat(BLOCKS) { z.write(random) }
            z.closeArchiveEntry()
            z.putArchiveEntry(SevenZArchiveEntry().apply { name = "last" })
            z.write(1)
            z.closeArchiveEntry()
        }
    }

    private fun report(what: String, millis: Long) {
        println("$what stopped after $millis ms")
        assertTrue("$what took $millis ms", millis < 1000)
    }

    /**
     * Cancels an extraction when [ready] and measures until the job has really ended. With [writing]
     * it measures until the partial file stops growing. Closing that file can take longer, because
     * the system may first store what was written, and how long that takes depends on the disk.
     */
    private fun cancelled(what: String, archive: Path, members: List<String>? = null, writing: Boolean = false,
                          ready: suspend (state: () -> org.json.JSONObject) -> Unit) = runBlocking {
        val owner = Executors.newSingleThreadExecutor()
        val foreground = object : JobForeground {
            override fun start(session: ForegroundSession) = session.promoted()
            override fun stop(session: ForegroundSession) = Unit
        }
        try {
            withTimeout(120_000) {
                var state: () -> org.json.JSONObject = { org.json.JSONObject() }
                val kind = object : dev.muntedcrocodile.filexplorer.jobs.JobKind by ExtractJob {
                    override suspend fun run(spec: org.json.JSONObject, ctx: dev.muntedcrocodile.filexplorer.jobs.JobContext) {
                        state = { ctx.state }
                        ExtractJob.run(spec, ctx)
                    }
                }
                val queue = JobQueue({ JobJournal(root.resolve("jobs").toFile()) }, mapOf(ExtractJob.kind to kind), foreground,
                    { error("No Android context") }, owner) { true }
                queue.start()
                val id = queue.submit(ExtractJob.kind, "Job", ExtractJob.spec(archive.loc(), members, out.loc(), null, null, maxBytes = 1L shl 50))
                suspend fun wait(test: (JobSnapshot) -> Boolean) = queue.jobs.first { all -> all.any { it.id == id && test(it) } }.single { it.id == id }
                wait { it.status == JobStatus.RUNNING }
                ready { state() }
                val start = System.nanoTime()
                queue.cancel(id)
                var grew = 0L
                if (writing) {
                    var size = -1L
                    while (queue.jobs.value.none { it.id == id && it.status.finished }) {
                        val now = out.toFile().listFiles()!!.sumOf { it.length() }
                        if (now > size && size >= 0) grew = System.nanoTime() - start
                        size = now
                        delay(1)
                    }
                }
                val ended = wait { it.status.finished }
                assertEquals("${ended.error}", JobStatus.CANCELLED, ended.status)
                val total = System.nanoTime() - start
                report(what, (if (writing) grew else total) / 1_000_000)
                if (writing) println("$what: the job ended after ${total / 1_000_000} ms")
            }
        } finally {
            owner.shutdown()
            assertTrue(owner.awaitTermination(30, TimeUnit.SECONDS))
        }
        assertEquals("Nothing unfinished may be left", emptyList<String>(), out.toFile().list()!!.toList())
    }

    @Test(timeout = 300_000) fun extractionStopsWhileTheIndexIsMade() {
        cancelled("Index of a compressed TAR", compressedTar()) { delay(700) }
    }

    @Test(timeout = 300_000) fun extractionStopsInsideALargeFile() {
        cancelled("Extraction of a large file", sparseTar(12L shl 30), writing = true) { state ->
            while (state().optJSONObject("pending")?.has("owner") != true) delay(5)
            delay(300)
        }
    }

    @Test(timeout = 300_000) fun extractionStopsWhilePassingOverALargeFile() {
        for (archive in listOf(sevenZ(), sparseTar(12L shl 30))) {
            cancelled("Passing over a file in ${archive.fileName}", archive, listOf("last")) { state ->
                while (!state().has("rootPath")) delay(5)
                delay(100)
            }
        }
    }

    /** Cancels blocking work in a tab. */
    private fun stops(what: String, millis: Long, block: () -> Unit) = runBlocking {
        val work = async(SupervisorJob() + Dispatchers.IO) { ArchivePasswords.withTab("tab") { block() } }
        delay(millis)
        val early = work.isActive
        val start = System.nanoTime()
        work.cancel()
        joinAll(work)
        report(what, (System.nanoTime() - start) / 1_000_000)
        assertTrue("$what was over before it could be cancelled", early)
        assertTrue(work.isCancelled)
    }

    @Test(timeout = 300_000) fun openingStops() {
        val tar = compressedTar()
        stops("Opening a compressed TAR", 700) { ArchiveFileSystem.info(tar.loc()) }
        val sparse = sparseTar(1L shl 40)
        stops("Opening a plain TAR", 700) { ArchiveFileSystem.info(sparse.loc()) }
        stops("Opening a file behind a large one", 700) { ArchiveFileSystem.openInput(Location.Archive(sparse.loc(), "last")).close() }
        val zip = root.resolve("many.zip")
        ArchiveManyFilesTest.write(zip.toFile(), 25_000)
        stops("Opening a ZIP with 25,000 files", 60) { while (true) { ArchiveFileSystem.invalidate(zip.loc()); ArchiveFileSystem.info(zip.loc()) } }
    }

    @Test(timeout = 300_000) fun checkingAPasswordStops() {
        val archive = sevenZ("pass")
        // The check alone takes less than a second. Repeating it lets Cancel come at any point of it.
        for (wait in listOf(50L, 200L, 500L)) {
            stops("Password check", wait) { while (true) ArchiveFileSystem.checkPassword(archive.loc(), "pass".toCharArray()) }
        }
    }

    @Test(timeout = 300_000) fun checkingEarlierFilesOfAResumedJobStops() {
        val spec = ExtractJob.spec(sparseTar(256L shl 20).loc(), listOf("big"), out.loc(), null, null, maxBytes = 1L shl 50)
        val job = FakeJobContext()
        runBlocking { ExtractJob.run(spec, job) }
        val again = FakeJobContext(recovered = true, state = job.state)
        stops("Checking an earlier file", 1500) { while (true) runBlocking(Stopping.job!!) { ExtractJob.run(spec, again) } }
        assertEquals(256L shl 20, Files.size(out.resolve("big")))
    }

    @Test(timeout = 300_000) fun leavingAFolderAndClosingATabStopTheOpening() = runBlocking {
        val archive = archiveRootOf(sparseTar(1L shl 40).loc())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = WorkspaceStore(scope)
            val other = store.openTab(out.loc())
            fun measured(what: String, id: String, leave: () -> Unit) = runBlocking {
                val load = store.loading(id)!!
                delay(500)
                assertTrue(load.isActive)
                val start = System.nanoTime()
                leave()
                load.join()
                report(what, (System.nanoTime() - start) / 1_000_000)
            }
            val left = store.openTab(archive)
            measured("Leaving the folder", left) { store.navigate(left, out.loc()) }
            val closed = store.openTab(archive)
            measured("Closing the tab", closed) { store.closeTab(closed) }
            val hidden = store.openTab(archive)
            measured("Changing the tab", hidden) { store.activate(other) }
        } finally { scope.cancel() }
    }

    @Test(timeout = 300_000) fun aSearchStops() = runBlocking {
        val archive = archiveRootOf(sparseTar(1L shl 40).loc())
        val work = async(SupervisorJob() + Dispatchers.IO) { Search.run(SearchQuery(archive, "x")).collect { } }
        delay(500)
        assertTrue(work.isActive)
        val start = System.nanoTime()
        work.cancel()
        joinAll(work)
        report("Search", (System.nanoTime() - start) / 1_000_000)
    }

    /** A stream is read long after the call that opened it, and by others. */
    @Test fun aStreamOutlivesTheWorkThatOpenedItButCleanupIsNeverStopped() = runBlocking {
        val tar = root.resolve("a.tar")
        TarFixtures.write(tar) { it.file("file", byteArrayOf(1, 2)) }
        val stream = withContext(Dispatchers.IO) { ArchivePasswords.withTab("tab") { ArchiveFileSystem.openInput(Location.Archive(tar.loc(), "file")) } }
        assertEquals(2, withContext(Dispatchers.IO) { stream.use { it.readBytes().size } })

        val gone = Job().apply { cancel() }
        Stopping.with(gone) {
            ArchiveFileSystem.invalidate(tar.loc())
            assertThrows(CancellationException::class.java) { ArchiveFileSystem.info(tar.loc()) }
        }
        withContext(Dispatchers.IO + Stopping.with(gone)) {
            withContext(kotlinx.coroutines.NonCancellable) { ArchivePasswords.withTab("tab") { ArchiveFileSystem.info(tar.loc()) } }
        }
        assertFalse(gone.isActive)
    }

    private companion object { const val BLOCKS = 8 }
}
