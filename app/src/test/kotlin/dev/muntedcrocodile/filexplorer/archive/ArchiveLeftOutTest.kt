// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ForegroundSession
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.JobForeground
import dev.muntedcrocodile.filexplorer.jobs.JobJournal
import dev.muntedcrocodile.filexplorer.jobs.JobKind
import dev.muntedcrocodile.filexplorer.jobs.JobQueue
import dev.muntedcrocodile.filexplorer.jobs.JobRecord
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * A job that leaves something out must not end as Completed, because the user may then delete the original.
 * A hard link that the destination cannot hold is not left out: it becomes a copy.
 */
class ArchiveLeftOutTest {
    private val root = TestEnv.init()
    private val out = Files.createDirectory(root.resolve("out"))
    private val src = Files.createDirectory(root.resolve("src"))
    private val tar = root.resolve("input.tar")

    private fun tar(build: (TarFixtures.Builder, TarArchiveOutputStream) -> Unit) =
        TarArchiveOutputStream(Files.newOutputStream(tar)).use { build(TarFixtures.Builder(it), it) }

    private fun TarArchiveOutputStream.hardLink(name: String, target: String) {
        putArchiveEntry(TarArchiveEntry(name, TarConstants.LF_LINK).apply { linkName = target })
        closeArchiveEntry()
    }

    private fun extractSpec(members: List<String>? = null) = ExtractJob.spec(tar.loc(), members, out.loc(), null, null)

    /**
     * Runs a job through the real queue, which decides its final status. At the first checkpoint where
     * [interruptAt] is true, the job is interrupted as if Android had stopped it, and then resumed.
     * With [saved], the job was already in the journal when the app started.
     */
    private fun run(
        kind: JobKind, spec: JSONObject, answer: ConflictDecision? = null, saved: FakeJobContext? = null,
        interruptAt: ((JSONObject) -> Boolean)? = null,
    ): JobSnapshot = runBlocking {
        val owner = Executors.newSingleThreadExecutor()
        val current = AtomicReference<ForegroundSession>()
        val foreground = object : JobForeground {
            override fun start(session: ForegroundSession) { current.set(session); session.promoted() }
            override fun stop(session: ForegroundSession) = Unit
        }
        val stalled = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val worker = object : JobKind by kind {
            override suspend fun run(spec: JSONObject, ctx: JobContext) {
                if (interruptAt == null || stalled.isCompleted) return kind.run(spec, ctx)
                try {
                    kind.run(spec, object : JobContext by ctx {
                        override suspend fun checkpoint() {
                            ctx.checkpoint()
                            if (!interruptAt(ctx.state)) return
                            stalled.complete(Unit)
                            awaitCancellation()
                        }
                    })
                } finally {
                    stopped.complete(Unit)
                }
            }
        }
        try {
            withTimeout(60000) {
                val journal = Files.createTempDirectory(root, "jobs").toFile()
                val queue = JobQueue({ JobJournal(journal) }, mapOf(kind.kind to worker), foreground,
                    { error("No Android context") }, owner) { true }
                saved?.let {
                    val snapshot = JobSnapshot(UUID.randomUUID().toString(), kind.kind, "Job", JobStatus.RUNNING, results = it.results)
                    JobJournal(journal).write(JobRecord(snapshot, spec, it.state))
                }
                queue.start()
                val id = if (saved == null) queue.submit(kind.kind, "Job", spec)
                    else queue.jobs.first { it.isNotEmpty() }.single().id
                suspend fun await(ready: (JobSnapshot) -> Boolean) =
                    queue.jobs.first { all -> all.any { it.id == id && ready(it) } }.single { it.id == id }
                if (answer != null) await { it.question != null }.question!!.answer.complete(answer)
                if (interruptAt != null) {
                    stalled.await()
                    current.get().unavailable("Timed out")
                    await { it.status == JobStatus.PAUSED }
                    stopped.await()
                    queue.resume(id)
                }
                await { it.status.finished }
            }
        } finally {
            owner.shutdown()
            assertTrue(owner.awaitTermination(30, TimeUnit.SECONDS))
        }
    }

    private fun assertLeftOut(job: JobSnapshot, name: String, reason: String) {
        assertEquals(job.results.toString(), JobStatus.COMPLETED_WITH_ISSUES, job.status)
        // The job row counts these.
        val result = job.results.single { it.outcome == ItemOutcome.FAILED }
        assertEquals(name, result.name)
        assertTrue(result.message, reason in result.message.orEmpty())
    }

    /** Shows entries of [src] differently from what the test machine can create. */
    private fun sources(change: (Entry) -> Entry) = FileSystems.register(object : FileSystem by JavaIoFileSystem {
        override fun handles(location: Location) = location is Location.Local && location.path.startsWith(src.toString())
        override fun stat(location: Location) = change(JavaIoFileSystem.stat(location))
        override fun list(dir: Location) = JavaIoFileSystem.list(dir).let { it.copy(entries = it.entries.map(change)) }
    })

    private fun compress(vararg sources: Location) =
        run(CreateJob, CreateJob.spec(sources.toList(), out.loc(), "a.tar", ArchiveFormat.TAR, null))

    private fun stored() = ArchiveFileSystem.list(archiveRootOf(out.resolve("a.tar").loc())).entries.map { it.name }

    @Test fun compressNamesALinkWhoseTargetCannotBeRead() {
        Files.writeString(src.resolve("file"), "data")
        Files.createSymbolicLink(src.resolve("link"), src.resolve("file"))
        sources { if (it.name == "link") it.copy(linkTarget = null) else it }
        val job = compress(src.loc())
        assertLeftOut(job, "src/link", "link target could not be read")
        assertEquals("2 items, 4 B before compression", job.results.last().message)
    }

    @Test fun compressNamesASpecialFile() {
        Files.writeString(src.resolve("file"), "data")
        Files.writeString(src.resolve("pipe"), "")
        sources { if (it.name == "pipe") it.copy(type = EntryType.FIFO) else it }
        assertLeftOut(compress(src.loc()), "src/pipe", "Special files")
    }

    @Test fun compressNamesASecondItemWithTheSameName() {
        val first = Files.writeString(src.resolve("same"), "one")
        val second = Files.writeString(Files.createDirectory(root.resolve("other")).resolve("same"), "two")
        assertLeftOut(compress(first.loc(), second.loc()), "same", "same name")
        assertEquals(listOf("same"), stored())
    }

    @Test fun compressWithNothingLeftOutIsCompleted() {
        Files.writeString(src.resolve("file"), "data")
        Files.createSymbolicLink(src.resolve("link"), src.resolve("file"))
        assertEquals(JobStatus.COMPLETED, compress(src.loc()).status)
    }

    @Test fun extractNamesAHardLinkWithoutItsTarget() {
        tar { files, stream -> files.file("file", byteArrayOf(1)); stream.hardLink("hard", "missing") }
        assertLeftOut(run(ExtractJob, extractSpec()), "hard", "Target was not extracted")
    }

    /** [out] on storage without hard links. With [refused], only the attempt shows that. */
    private fun withoutHardLinks(refused: Boolean = false) =
        FileSystems.register(object : FileSystem by JavaIoFileSystem {
            override fun handles(location: Location) = location is Location.Local && location.path.startsWith(out.toString())
            override fun capabilities(location: Location) = JavaIoFileSystem.capabilities(location).copy(hardlink = refused)
            override fun createHardLink(dir: Location, name: String, existing: Location): Location =
                throw FsException(FsError.ACCESS_DENIED, "Not allowed")
        })

    private val big = ByteArray(5 shl 20) { (it % 251).toByte() }
    private fun bigWithLink() = tar { files, stream -> files.file("file", big); stream.hardLink("dir/hard", "file") }

    /** The copy is complete and separate, and nothing else is left in the folder. */
    private fun assertCopied(job: JobSnapshot) {
        assertEquals(job.results.toString(), JobStatus.COMPLETED, job.status)
        assertEquals("2 extracted (${formatBytes(2L * big.size)})", job.results.single().message)
        assertArrayEquals(big, Files.readAllBytes(out.resolve("file")))
        assertArrayEquals(big, Files.readAllBytes(out.resolve("dir/hard")))
        assertFalse(Files.isSameFile(out.resolve("file"), out.resolve("dir/hard")))
        assertEquals(setOf("file", "dir"), out.toFile().list()!!.toSet())
        assertEquals(listOf("hard"), out.resolve("dir").toFile().list()!!.toList())
    }

    @Test fun aHardLinkBecomesACopyWhereTheStorageHasNone() {
        withoutHardLinks()
        bigWithLink()
        assertCopied(run(ExtractJob, extractSpec()))
    }

    @Test fun aHardLinkBecomesACopyWhereAndroidRefusesIt() {
        withoutHardLinks(refused = true)
        bigWithLink()
        assertCopied(run(ExtractJob, extractSpec()))
    }

    @Test fun aCopiedHardLinkSurvivesAnInterruption() {
        withoutHardLinks()
        bigWithLink()
        assertCopied(run(ExtractJob, extractSpec()) { it.optJSONObject("pending")?.optInt("ordinal") == 1 })
    }

    @Test fun aHardLinkCopyFoundInPlaceIsNotMadeAgain() {
        withoutHardLinks()
        bigWithLink()
        var snapshot: String? = null
        val first = FakeJobContext()
        runBlocking {
            ExtractJob.run(extractSpec(), object : JobContext by first {
                override fun saveState(vararg paths: List<String>) = saveState()
                override fun saveState() {
                    val pending = state.optJSONObject("pending") ?: return
                    if (pending.getInt("ordinal") == 1 && pending.has("sealed") && !pending.has("published")) snapshot = state.toString()
                }
            })
            val made = JavaIoFileSystem.stat(out.resolve("dir/hard").loc())
            val resumed = FakeJobContext(recovered = true, state = JSONObject(snapshot!!))
            ExtractJob.run(extractSpec(), resumed)
            assertEquals(made, JavaIoFileSystem.stat(out.resolve("dir/hard").loc()))
            assertEquals(first.results, resumed.results)
            assertTrue(resumed.conflicts.isEmpty())
        }
    }

    @Test fun copiedHardLinksCountTowardsTheSizeLimit() {
        bigWithLink()
        val spec = ExtractJob.spec(tar.loc(), null, out.loc(), null, null, maxBytes = 2L * big.size - 1)
        // Known before anything is written, or only once Android refuses the link.
        for ((refused, written) in listOf(false to emptySet(), true to setOf("file", "dir"))) {
            withoutHardLinks(refused)
            val job = run(ExtractJob, spec)
            assertEquals(JobStatus.FAILED, job.status)
            assertTrue(job.error, "the limit" in job.error.orEmpty())
            assertEquals(written, out.toFile().list()!!.toSet())
        }
        assertTrue(out.resolve("dir").toFile().list()!!.isEmpty())
    }

    @Test fun aHardLinkIsNotCopiedFromAFileThatChanged() {
        withoutHardLinks()
        tar { files, stream -> files.file("file", byteArrayOf(1)); stream.hardLink("hard", "file") }
        val ctx = FakeJobContext()
        runBlocking {
            ExtractJob.run(extractSpec(), object : JobContext by ctx {
                override fun saveState(vararg paths: List<String>) = saveState()
                override fun saveState() {
                    if (state.optInt("next") == 1 && !state.has("pending")) Files.write(out.resolve("file"), byteArrayOf(9))
                }
            })
        }
        assertEquals(listOf(ItemResult("hard", ItemOutcome.FAILED, "Hard link target changed")), ctx.results.dropLast(1))
        assertEquals(listOf("file"), out.toFile().list()!!.toList())
    }

    @Test fun extractNamesUnsafeLinksUnsafeNamesAndSpecialFiles() {
        for ((name, reason, member) in listOf<Triple<String, String, (TarFixtures.Builder) -> Unit>>(
            Triple("link", "outside the destination") { it.symlink("link", "../../outside") },
            Triple("../up", "outside the archive") { it.file("../up", byteArrayOf(1)) },
            Triple("pipe", "Special files") { it.fifo("pipe") },
        )) {
            tar { files, _ -> member(files) }
            val job = run(ExtractJob, extractSpec())
            assertLeftOut(job, name, reason)
            assertEquals("0 extracted, 1 failed (0 B)", job.results.last().message)
        }
    }

    @Test fun extractingAFolderNamesTheUnsafeItemsStoredUnderIt() {
        tar { files, _ ->
            files.file("docs/file", byteArrayOf(1))
            files.file("docs/../up", byteArrayOf(1))
            files.file("other/../up", byteArrayOf(1))
        }
        val job = run(ExtractJob, extractSpec(listOf("docs")))
        assertLeftOut(job, "docs/../up", "outside the archive")
        assertTrue(job.results.none { it.name.startsWith("other") })
    }

    @Test fun whatTheUserChoseToSkipIsNotAProblem() {
        val skip = ConflictDecision(ConflictChoice.SKIP, applyToAll = true)
        Files.writeString(out.resolve("file"), "mine")
        tar { files, _ -> files.file("file", byteArrayOf(1)); files.file("new", byteArrayOf(2)) }
        val extracted = run(ExtractJob, extractSpec(), skip)
        assertEquals(extracted.results.toString(), JobStatus.COMPLETED, extracted.status)
        assertEquals(ItemOutcome.SKIPPED, extracted.results.single { it.name == "file" }.outcome)
        assertEquals("1 extracted, 1 skipped (1 B)", extracted.results.last().message)

        Files.writeString(out.resolve("a.tar"), "mine")
        val created = run(CreateJob, CreateJob.spec(listOf(tar.loc()), out.loc(), "a.tar", ArchiveFormat.TAR, null), skip)
        assertEquals(created.results.toString(), JobStatus.COMPLETED, created.status)
        assertEquals(ItemOutcome.SKIPPED, created.results.single().outcome)
        assertEquals("mine", Files.readString(out.resolve("a.tar")))
    }

    @Test fun manyChosenSkipsDoNotHideWhatWasLeftOut() {
        tar { files, _ ->
            repeat(600) { files.file("file$it", byteArrayOf(1)) }
            repeat(450) { files.fifo("pipe$it") }
        }
        repeat(600) { Files.writeString(out.resolve("file$it"), "mine") }
        val ctx = FakeJobContext(onConflict = { _, _ -> ConflictDecision(ConflictChoice.SKIP) })
        runBlocking { ExtractJob.run(extractSpec(), ctx) }
        assertEquals("0 extracted, 600 skipped, 450 failed (0 B)", ctx.results.last().message)
        // As many as the Jobs page shows.
        assertEquals(500, ctx.results.size)
        val failed = ctx.results.filter { it.outcome == ItemOutcome.FAILED }.map { it.name }
        assertEquals((0 until 400).map { "pipe$it" } + "…", failed)
    }

    /** As 0.2.0 left it: what the job left out by itself is recorded as skipped. */
    private fun saved(ctx: FakeJobContext) = ctx.results.dropLast(1).map { it.copy(outcome = ItemOutcome.SKIPPED) }

    @Test fun extractionStartedByAnOlderVersionStillEndsWithProblems() {
        Files.writeString(out.resolve("mine"), "mine")
        tar { files, _ -> files.fifo("pipe"); files.fifo("pipe"); files.file("mine", byteArrayOf(1)) }
        val first = FakeJobContext(onConflict = { _, _ -> ConflictDecision(ConflictChoice.SKIP) })
        runBlocking { ExtractJob.run(extractSpec(), first) }
        val state = JSONObject(first.state.toString()).put("skipped", 3).put("failed", 0).put("reported", 3)
        val resumed = FakeJobContext(recovered = true, state = state).apply { results += saved(first) }
        repeat(2) { runBlocking { ExtractJob.run(extractSpec(), resumed) } }
        assertEquals(listOf("pipe", "pipe"),
            resumed.results.filter { it.outcome == ItemOutcome.FAILED }.map { it.name })
        assertEquals("0 extracted, 1 skipped, 2 failed (0 B)", resumed.results.last().message)
    }

    @Test fun aSummaryThatAnOlderVersionSavedIsNotRepeated() {
        Files.createDirectory(out.resolve("folder"))
        val pipe = ItemResult("pipe", ItemOutcome.SKIPPED, "Special files (devices, FIFOs, sockets) are never created")
        val folder = ItemResult("folder", ItemOutcome.FAILED, "A directory with this name exists and cannot be replaced by a file")
        fun summary(outcome: ItemOutcome, message: String) = ItemResult(out.toString(), outcome, message)
        // What 0.2.0 recorded before it stopped, just before the job's status was saved.
        for (before in listOf(
            listOf(folder, summary(ItemOutcome.FAILED, "0 extracted, 1 failed (0 B)")),
            listOf(pipe, folder, summary(ItemOutcome.FAILED, "0 extracted, 1 skipped, 1 failed (0 B)")),
            listOf(pipe, summary(ItemOutcome.DONE, "0 extracted, 1 skipped (0 B)")),
        )) {
            tar { files, _ ->
                if (pipe in before) files.fifo("pipe")
                if (folder in before) files.file("folder", byteArrayOf())
            }
            val old = FakeJobContext()
            runBlocking { ExtractJob.run(extractSpec(), old) }
            old.state.put("skipped", if (pipe in before) 1 else 0).put("failed", if (folder in before) 1 else 0)
            old.results.clear()
            old.results += before
            val job = run(ExtractJob, extractSpec(), saved = old)
            assertEquals(JobStatus.COMPLETED_WITH_ISSUES, job.status)
            val corrected = if (pipe in before) listOf(pipe.copy(outcome = ItemOutcome.FAILED)) else emptyList()
            assertEquals(before + corrected, job.results.toList())
        }
    }

    @Test fun compressionStartedByAnOlderVersionStillEndsWithProblems() {
        Files.writeString(src.resolve("pipe"), "")
        sources { if (it.name == "pipe") it.copy(type = EntryType.FIFO) else it }
        val spec = CreateJob.spec(listOf(src.loc()), out.loc(), "a.tar", ArchiveFormat.TAR, null)
        val first = FakeJobContext()
        runBlocking { CreateJob.run(spec, first) }
        // Once with the archive already written, once starting again.
        for (state in listOf(JSONObject(first.state.toString()), JSONObject())) {
            if (!state.has("output")) Files.delete(out.resolve("a.tar"))
            val resumed = FakeJobContext(recovered = true, state = state).apply { results += saved(first) }
            repeat(2) { runBlocking { CreateJob.run(spec, resumed) } }
            assertEquals(listOf(ItemResult("src/pipe", ItemOutcome.FAILED, first.results.first().message)),
                resumed.results.filter { it.outcome == ItemOutcome.FAILED })
        }
    }
}
