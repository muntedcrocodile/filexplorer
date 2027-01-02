// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.archive.ArchiveFileSystem
import dev.muntedcrocodile.filexplorer.archive.ArchiveFormat
import dev.muntedcrocodile.filexplorer.archive.ArchivePasswords
import dev.muntedcrocodile.filexplorer.archive.CreateJob
import dev.muntedcrocodile.filexplorer.archive.ExtractJob
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.DirectoryReadException
import dev.muntedcrocodile.filexplorer.fs.DirectoryReader
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.ops.SftpLikeFs
import dev.muntedcrocodile.filexplorer.ops.TransferJob
import dev.muntedcrocodile.filexplorer.ops.TransferTestFs
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.listDirectory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class JobQueueTest {
    @get:Rule val temp = TemporaryFolder()
    private val nextSubmission = AtomicReference<CompletableDeferred<Unit>?>()
    private val owner = object : ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue()) {
        override fun execute(command: Runnable) {
            val signal = nextSubmission.getAndSet(null)
            super.execute(command)
            signal?.complete(Unit)
        }
    }
    private val starts = Channel<ForegroundSession>(Channel.UNLIMITED)
    private val stops = Channel<ForegroundSession>(Channel.UNLIMITED)
    private val foreground = object : JobForeground {
        override fun start(session: ForegroundSession) { starts.trySend(session) }
        override fun stop(session: ForegroundSession) { stops.trySend(session) }
    }

    private val completions = ConcurrentLinkedQueue<CompletableDeferred<Unit>>()

    @After fun shutdown() {
        // A durable pause or cancellation can be visible before the worker finishes.
        // Keep the executor open until the queue's completion handlers have posted.
        try {
            runBlocking { withTimeout(30000) { completions.forEach { it.await() } } }
        } finally {
            owner.shutdown()
            assertTrue(owner.awaitTermination(30, TimeUnit.SECONDS))
        }
    }

    private fun queue(
        journal: JobJournal = JobJournal(temp.root),
        name: String = "test",
        runJob: suspend (JobContext) -> Unit,
    ): JobQueue {
        val kind = object : JobKind {
            override val kind = name
            override suspend fun run(spec: JSONObject, ctx: JobContext) {
                val finished = CompletableDeferred<Unit>()
                completions.add(finished)
                currentCoroutineContext().job.invokeOnCompletion { finished.complete(Unit) }
                runJob(ctx)
            }
        }
        return queue(kind, journal)
    }

    private fun queue(kind: JobKind, journal: JobJournal = JobJournal(temp.root)): JobQueue {
        val caller = Thread.currentThread()
        return JobQueue({
            check(Thread.currentThread() !== caller)
            journal
        }, mapOf(kind.kind to kind), foreground, { error("No Android context") }, owner).also { it.start() }
    }

    private suspend fun JobQueue.submit() = submit("test", "Job", JSONObject())
    private suspend fun JobQueue.await(id: String, status: JobStatus): JobSnapshot =
        jobs.first { list -> list.any { it.id == id && it.status == status } }.single { it.id == id }

    private fun disk(id: String) = JobRecord.decode(File(temp.root, "$id.json"))

    @Test fun aPauseShowsTheReasonOfItsCheckpoint() = runBlocking {
        withTimeout(30000) {
            val q = queue { throw FsException(FsError.INVALID, "refused", InvalidCheckpoint("Storage unavailable.")) }
            val id = q.submit()
            starts.receive().promoted()
            assertEquals("Storage unavailable.", q.await(id, JobStatus.PAUSED).current)
            assertEquals("Storage unavailable.", disk(id).snapshot.current)
        }
    }

    @Test fun workerRejectingCheckpointPausesWithRecoveryUncertain() = runBlocking {
        withTimeout(30000) {
            val q = queue { throw FsException(FsError.INVALID, "damaged", InvalidCheckpoint()) }
            val id = q.submit()
            starts.receive().promoted()
            val paused = q.await(id, JobStatus.PAUSED)
            assertTrue(paused.current!!.startsWith("Recovery uncertain."))
            stops.receive()
            assertEquals(JobStatus.PAUSED, disk(id).snapshot.status)
            assertEquals(paused.current, disk(id).snapshot.current)
            q.cancel(id)
            q.await(id, JobStatus.CANCELLED)
            Unit
        }
    }

    @Test fun confirmablePauseNeedsAnExplicitResumeEvenAfterRestart() = runBlocking {
        withTimeout(30000) {
            fun prompt(name: String) = "Folder $name can't be confirmed on this server. Resume uses the folder now at this path."
            val seen = ConcurrentLinkedQueue<String>()
            // Needs "a" and "b" confirmed, but each pause names only one of them.
            val worker: suspend (JobContext) -> Unit = { ctx ->
                val given = ctx.state.optJSONObject(RESUME_CONFIRMATION)?.optJSONArray("given")
                val confirmed = (0 until (given?.length() ?: 0)).map { given!!.getString(it) }
                seen.add(confirmed.joinToString(",").ifEmpty { "none" })
                val missing = listOf("a", "b").firstOrNull { it !in confirmed }
                if (missing != null) throw FsException(FsError.INVALID, prompt(missing),
                    ConfirmableCheckpoint(prompt(missing), requested = listOf(missing), given = confirmed, names = listOf(missing)))
                ctx.state.remove(RESUME_CONFIRMATION)
                ctx.saveState(listOf(RESUME_CONFIRMATION))
            }
            val q = queue(runJob = worker)
            val id = q.submit()
            starts.receive().promoted()
            assertEquals(prompt("a"), q.await(id, JobStatus.PAUSED).current)
            stops.receive()
            val record = disk(id).state.getJSONObject(RESUME_CONFIRMATION)
            assertEquals("[\"a\"]", record.getJSONArray("requested").toString())
            assertEquals("[]", record.getJSONArray("given").toString())
            // Without a Resume nothing runs, including after a restart.
            val restarted = queue(runJob = worker)
            assertEquals(prompt("a"), restarted.await(id, JobStatus.PAUSED).current)
            assertEquals(listOf("none"), seen.toList())
            restarted.resume(id, listOf("a"))
            starts.receive().promoted()
            assertEquals(prompt("b"), restarted.jobs.first { list ->
                list.any { it.id == id && it.status == JobStatus.PAUSED && it.current == prompt("b") }
            }.single { it.id == id }.current)
            stops.receive()
            assertEquals(listOf("none", "a"), seen.toList())
            restarted.resume(id, listOf("b"))
            starts.receive().promoted()
            restarted.await(id, JobStatus.COMPLETED)
            assertEquals(listOf("none", "a", "a,b"), seen.toList())
            assertFalse(disk(id).state.has(RESUME_CONFIRMATION))
        }
    }

    @Test fun resumeAfterAnOrdinaryUncertainPauseGivesNoConfirmation() = runBlocking {
        withTimeout(30000) {
            val seen = ConcurrentLinkedQueue<String>()
            val q = queue { ctx ->
                seen.add(ctx.state.opt(RESUME_CONFIRMATION)?.toString() ?: "none")
                throw FsException(FsError.INVALID, "damaged", InvalidCheckpoint())
            }
            val id = q.submit()
            starts.receive().promoted()
            q.await(id, JobStatus.PAUSED)
            stops.receive()
            q.resume(id)
            starts.receive().promoted()
            q.jobs.first { list -> list.any { it.id == id && it.status == JobStatus.PAUSED } && seen.size == 2 }
            stops.receive()
            assertEquals(listOf("none", "none"), seen.toList())
            assertFalse(disk(id).state.has(RESUME_CONFIRMATION))
            q.cancel(id)
            q.await(id, JobStatus.CANCELLED)
            Unit
        }
    }

    @Test fun cancelQueuedJobIsDurableAndNeverRunsAfterRestart() = runBlocking {
        withTimeout(30000) {
            val ran = AtomicInteger()
            val q = queue { ran.incrementAndGet(); awaitCancellation() }
            val first = q.submit()
            val second = q.submit()
            val third = q.submit()
            starts.receive().promoted()
            q.await(second, JobStatus.RUNNING)
            q.await(third, JobStatus.QUEUED)
            q.cancel(third)
            q.await(third, JobStatus.CANCELLED)
            assertEquals(JobStatus.CANCELLED, disk(third).snapshot.status)
            q.cancel(first)
            q.cancel(second)
            stops.receive()
            val restarted = queue { ran.incrementAndGet() }
            restarted.await(third, JobStatus.CANCELLED)
            assertTrue(starts.tryReceive().isFailure)
            assertTrue(ran.get() <= 2)
            restarted.remove(third)
            restarted.jobs.first { jobs -> jobs.none { it.id == third } }
            assertFalse(File(temp.root, "$third.json").exists())
        }
    }

    @Test fun cancelDuringPromotionIgnoresLateCallback() = runBlocking {
        withTimeout(30000) {
            val q = queue { error("Must never run") }
            val id = q.submit()
            val old = starts.receive()
            q.cancel(id)
            assertEquals(old, stops.receive())
            val next = q.submit()
            val pending = starts.receive()
            old.promoted()
            pending.unavailable("Refused")
            q.await(next, JobStatus.PAUSED)
            assertEquals(JobStatus.CANCELLED, disk(id).snapshot.status)
            assertEquals(JobStatus.PAUSED, disk(next).snapshot.status)
        }
    }

    @Test fun timeoutPausesAndExplicitResumeRequiresFreshPromotion() = runBlocking {
        withTimeout(30000) {
            val ready = CompletableDeferred<Unit>()
            val q = queue { ctx ->
                if (!ctx.recovered) {
                    ctx.state.put("item", 7)
                    ctx.saveState()
                    ready.complete(Unit)
                    awaitCancellation()
                }
                check(ctx.state.getInt("item") == 7)
            }
            val id = q.submit()
            val session = starts.receive()
            session.promoted()
            ready.await()
            session.unavailable("Timeout")
            val paused = q.await(id, JobStatus.PAUSED)
            assertEquals("Timeout", paused.current)
            assertFalse(paused.recovered)
            assertEquals(JobStatus.PAUSED, disk(id).snapshot.status)
            q.resume(id)
            val replacement = starts.receive()
            q.await(id, JobStatus.QUEUED)
            replacement.promoted()
            q.await(id, JobStatus.COMPLETED)
            assertEquals(replacement, stops.receive())
        }
    }

    @Test fun foregroundTimeoutAfterCopyKeepsAnEditedSourceOnResume() = runBlocking {
        withTimeout(30000) {
            val root = temp.newFolder().toPath()
            FileSystems.register(TransferTestFs(root))
            val source = root.resolve("source").toFile().apply { writeText("before") }
            val originalTime = source.lastModified()
            val dest = java.nio.file.Files.createDirectory(root.resolve("dest"))
            val spec = JSONObject().put("move", true).put("dest", dest.loc().toJson())
                .put("sources", JSONArray().put(source.toPath().loc().toJson()))
            val copied = CompletableDeferred<Unit>()
            val q = queue(name = TransferJob.kind) { ctx ->
                if (ctx.recovered) TransferJob.run(spec, ctx)
                else TransferJob.run(spec, object : JobContext by ctx {
                    override suspend fun checkpoint() {
                        ctx.checkpoint()
                        if (state.optJSONObject("outcomes")?.optString("0") == "DONE") {
                            copied.complete(Unit)
                            awaitCancellation()
                        }
                    }
                })
            }
            val id = q.submit(TransferJob.kind, "Move", spec)
            val session = starts.receive()
            session.promoted()
            copied.await()
            session.unavailable("Timeout")
            assertEquals("Timeout", q.await(id, JobStatus.PAUSED).current)
            assertEquals(ItemOutcome.DONE, disk(id).snapshot.results.single().outcome)
            source.writeText("edited")
            assertTrue(source.setLastModified(originalTime))
            q.resume(id)
            starts.receive().promoted()
            val result = q.await(id, JobStatus.COMPLETED_WITH_ISSUES)
            assertEquals(ItemOutcome.FAILED, result.results.last().outcome)
            assertEquals("edited", source.readText())
            assertEquals("before", dest.resolve("source").toFile().readText())
        }
    }

    /** Local storage under [root] where reading [broken] fails after its first name, as on a failing card. */
    private class FailingCard(root: java.nio.file.Path, private val broken: File) : TransferTestFs(root) {
        override fun list(dir: Location): Listing {
            val path = (dir as Location.Local).path
            val names = File(path).list()!!.sorted().iterator()
            val reader = object : DirectoryReader {
                private var reads = 0
                override fun next(): String? {
                    if (path == broken.path && ++reads == 2) throw DirectoryReadException(5)
                    return if (names.hasNext()) names.next() else null
                }
                override fun close() {}
            }
            return listDirectory(path, { reader }) { stat(child(dir, it)) }
        }
    }

    private fun photos(root: File) = File(root, "card/photos").apply {
        check(mkdirs())
        for (name in listOf("1.jpg", "2.jpg", "3.jpg")) File(this, name).writeText(name)
    }

    private suspend fun JobQueue.end(id: String) =
        jobs.first { list -> list.any { it.id == id && it.status.finished } }.single { it.id == id }

    @Test fun aMoveThatKeepsTheOriginalAfterReplaceEndsWithProblems() = runBlocking {
        withTimeout(30_000) {
            val root = temp.newFolder().toPath()
            val source = Files.createDirectory(root.resolve("folder"))
            val dest = Files.createDirectory(root.resolve("to"))
            val target = Files.createDirectory(dest.resolve("folder"))
            Files.writeString(source.resolve("file"), "new")
            Files.writeString(target.resolve("file"), "old")
            FileSystems.register(TransferTestFs(root))
            val server = SftpLikeFs().also(FileSystems::register)
            val spec = JSONObject().put("sources", JSONArray().put(server.at(source).toJson()))
                .put("dest", dest.loc().toJson()).put("move", true)
            val q = JobQueue({ JobJournal(temp.root) }, mapOf(TransferJob.kind to TransferJob),
                foreground, { error("No Android context") }, owner, matches = { true })
            q.start()
            val id = q.submit(TransferJob.kind, "Move", spec)
            starts.receive().promoted()
            val question = q.await(id, JobStatus.WAITING).question!!
            question.answer.complete(ConflictDecision(ConflictChoice.REPLACE, applyToAll = true))
            starts.receive().promoted()
            val end = q.end(id)
            assertEquals("new", Files.readString(target.resolve("file")))
            assertEquals("new", Files.readString(source.resolve("file")))
            assertTrue(end.results.any { it.name == "folder/file" && "Source kept" in it.message.orEmpty() })
            assertEquals(JobStatus.COMPLETED_WITH_ISSUES, end.status)
            assertEquals(0, end.failedItems)
            assertEquals("Some originals were kept · Move", jobNotices(listOf(end), setOf(id)).stopped!!.text)
        }
    }

    /** A server that cannot promise to delete only an empty folder, such as WebDAV. */
    private class KeepsFolders : SftpLikeFs() {
        override fun capabilities(location: Location) = super.capabilities(location).copy(emptyOnlyDelete = false)
    }

    @Test fun aSourceFolderThatTheStorageCannotRemoveIsNotAProblem() = runBlocking {
        withTimeout(30_000) {
            val root = temp.newFolder().toPath()
            val source = Files.createDirectory(root.resolve("folder"))
            val inner = Files.createDirectory(source.resolve("inner"))
            Files.writeString(inner.resolve("file"), "new")
            val dest = Files.createDirectory(root.resolve("to"))
            val time = java.nio.file.attribute.FileTime.fromMillis(1_500_000_000_000)
            Files.setLastModifiedTime(source, time)
            FileSystems.register(TransferTestFs(root))
            val server = KeepsFolders().also(FileSystems::register)
            val spec = JSONObject().put("sources", JSONArray().put(server.at(source).toJson()))
                .put("dest", dest.loc().toJson()).put("move", true).put("preserveTime", true)
            val q = JobQueue({ JobJournal(temp.root) }, mapOf(TransferJob.kind to TransferJob),
                foreground, { error("No Android context") }, owner, matches = { true })
            q.start()
            val id = q.submit(TransferJob.kind, "Move", spec)
            starts.receive().promoted()
            val end = q.end(id)
            assertEquals("${end.results}", JobStatus.COMPLETED, end.status)
            assertTrue("${end.results}", end.results.all { it.outcome == ItemOutcome.DONE })
            fun message(name: String) = end.results.single { it.name == name }.message.orEmpty()
            assertTrue(message("folder/inner"), message("folder/inner").startsWith(
                "Source folder kept. This storage cannot guarantee that only an empty folder will be deleted."))
            assertTrue(message("folder"), message("folder").startsWith("Source folder kept. It contains an item that was kept."))
            assertEquals("new", Files.readString(dest.resolve("folder/inner/file")))
            assertFalse(Files.exists(inner.resolve("file")))
            assertTrue(Files.isDirectory(inner))
            assertEquals(time, Files.getLastModifiedTime(dest.resolve("folder")))
            assertNull(jobNotices(listOf(end), JobWatch().next(listOf(end.copy(status = JobStatus.RUNNING)), false)
                .next(listOf(end), false).unseen).stopped)
        }
    }

    @Test fun aSkippedFileIsNotAProblemButAFailedOneIs() = runBlocking {
        withTimeout(60_000) {
            for (keeps in listOf(true, false)) for (fails in listOf(false, true)) {
                val root = temp.newFolder().toPath()
                val source = Files.createDirectory(root.resolve("folder"))
                val dest = Files.createDirectory(root.resolve("to"))
                val target = Files.createDirectory(dest.resolve("folder"))
                Files.writeString(source.resolve("file"), "new")
                Files.writeString(source.resolve("other"), "other")
                Files.writeString(target.resolve("file"), "old")
                FileSystems.register(TransferTestFs(root))
                val server = object : SftpLikeFs() {
                    override fun capabilities(location: Location) = super.capabilities(location).copy(emptyOnlyDelete = !keeps)
                    override fun openInput(location: Location, offset: Long) =
                        if (fails && location.name == "other") throw FsException(FsError.IO, "Unreadable")
                        else super.openInput(location, offset)
                }.also(FileSystems::register)
                val spec = JSONObject().put("sources", JSONArray().put(server.at(source).toJson()))
                    .put("dest", dest.loc().toJson()).put("move", true)
                val q = JobQueue({ JobJournal(temp.newFolder()) }, mapOf(TransferJob.kind to TransferJob),
                    foreground, { error("No Android context") }, owner, matches = { true })
                q.start()
                val id = q.submit(TransferJob.kind, "Move", spec)
                starts.receive().promoted()
                for ((name, choice) in listOf("folder" to ConflictChoice.REPLACE, "file" to ConflictChoice.SKIP)) {
                    // The answered question can still show for a moment.
                    q.jobs.first { list -> list.any { it.id == id && it.question?.existing?.name == name } }
                        .single { it.id == id }.question!!.answer.complete(ConflictDecision(choice))
                    starts.receive().promoted()
                }
                val end = q.end(id)
                assertEquals("${end.results}", if (fails) JobStatus.COMPLETED_WITH_ISSUES else JobStatus.COMPLETED, end.status)
                assertEquals("${end.results}", if (fails) 1 else 0, end.failedItems)
                assertEquals(1, end.skippedItems)
                assertEquals("new", Files.readString(source.resolve("file")))
                assertEquals("old", Files.readString(target.resolve("file")))
                val folder = end.results.single { it.name == "folder" }
                assertEquals(ItemOutcome.DONE, folder.outcome)
                if (keeps) assertTrue(folder.message, folder.message!!.startsWith("Source folder kept. Not every item in it was moved."))
            }
        }
    }

    @Test fun extractionCountsMembersEvenWhenAnUploadHasAnotherResult() = runBlocking {
        withTimeout(30_000) {
            val q = queue(name = ExtractJob.kind) { ctx ->
                ctx.commit(ItemResult(".fxpart-1", ItemOutcome.FAILED, "Check stage .fxpart-1"))
                ctx.state.put("failed", 1).put("skipped", 0)
                ctx.commit(ItemResult("file", ItemOutcome.FAILED, "Upload broken"))
            }
            val id = q.submit(ExtractJob.kind, "Extract", JSONObject())
            starts.receive().promoted()
            val end = q.end(id)
            assertEquals(JobStatus.COMPLETED_WITH_ISSUES, end.status)
            assertEquals(1, end.failedItems)
            assertEquals(listOf(".fxpart-1", "file"), end.results.map { it.name })
            val reloaded = queue(name = ExtractJob.kind) { error("Already finished") }
            reloaded.loaded.first { it }
            assertEquals(1, reloaded.jobs.value.single().failedItems)
        }
    }

    @Test fun copyOfAFolderThatCannotBeReadDoesNotComplete() = runBlocking {
        withTimeout(30000) {
            val root = temp.newFolder()
            val photos = photos(root)
            val dest = File(root, "dest").apply { check(mkdir()) }
            FileSystems.register(FailingCard(root.toPath(), photos))
            val spec = JSONObject().put("move", false).put("dest", dest.toPath().loc().toJson())
                .put("sources", JSONArray().put(photos.parentFile!!.toPath().loc().toJson()))
            val q = queue(TransferJob)
            val id = q.submit(TransferJob.kind, "Copy", spec)
            starts.receive().promoted()
            val end = q.end(id)
            assertEquals(JobStatus.FAILED, end.status)
            assertEquals("Cannot read directory ${photos.path}", end.error)
        }
    }

    @Test fun extractionCountsItemsPastTheLimitForIndividualNames() = runBlocking {
        withTimeout(30_000) {
            val q = queue(name = ExtractJob.kind) { ctx ->
                ctx.state.put("failed", 402).put("skipped", 99)
                ctx.commit(ItemResult("…", ItemOutcome.FAILED, "Further failed items are counted in the summary only"))
                ctx.commit(ItemResult("…", ItemOutcome.SKIPPED, "Further skipped items are counted in the summary only"))
            }
            val id = q.submit(ExtractJob.kind, "Extract", JSONObject())
            starts.receive().promoted()
            val end = q.end(id)
            assertEquals(402, end.failedItems)
            assertEquals(99, end.skippedItems)
        }
    }

    @Test fun archiveOfAFolderThatCannotBeReadDoesNotComplete() = runBlocking {
        withTimeout(30000) {
            val out = TestEnv.init()
            try {
                val root = temp.newFolder()
                val photos = photos(root)
                FileSystems.register(FailingCard(root.toPath(), photos))
                val spec = CreateJob.spec(listOf(photos.parentFile!!.toPath().loc()), out.loc(), "card.zip", ArchiveFormat.ZIP, null)
                val q = queue(CreateJob)
                val id = q.submit(CreateJob.kind, "Create ZIP", spec)
                starts.receive().promoted()
                val end = q.end(id)
                assertEquals(JobStatus.FAILED, end.status)
                assertEquals("Cannot read directory ${photos.path}", end.error)
                assertFalse(out.resolve("card.zip").toFile().exists())
            } finally {
                out.toFile().deleteRecursively()
            }
        }
    }

    @Test fun pausedAndWaitingJobsFreeBothSlotsAndStopService() = runBlocking {
        withTimeout(30000) {
            val firstEntered = CompletableDeferred<Unit>()
            val proceed = CompletableDeferred<Unit>()
            val sequence = AtomicInteger()
            val q = queue { ctx ->
                when (sequence.incrementAndGet()) {
                    1 -> {
                        firstEntered.complete(Unit)
                        proceed.await()
                        ctx.checkpoint()
                    }
                    2 -> ctx.resolveConflict(Entry(Location.Local("/file"), "file", EntryType.FILE), "file", null)
                }
            }
            val paused = q.submit()
            val original = starts.receive()
            original.promoted()
            firstEntered.await()
            val waiting = q.submit()
            val question = q.await(waiting, JobStatus.WAITING).question!!
            q.pause(paused)
            q.await(paused, JobStatus.PAUSED)
            proceed.complete(Unit)
            assertEquals(original, stops.receive())
            val a = q.submit()
            val b = q.submit()
            starts.receive().promoted()
            q.await(a, JobStatus.COMPLETED)
            q.await(b, JobStatus.COMPLETED)
            stops.receive()
            question.answer.complete(ConflictDecision(ConflictChoice.SKIP))
            starts.receive().promoted()
            q.await(waiting, JobStatus.COMPLETED)
            stops.receive()
            q.resume(paused)
            starts.receive().promoted()
            q.await(paused, JobStatus.COMPLETED)
            stops.receive()
            Unit
        }
    }

    @Test fun finalProgressAndResultsAreKeptForShortJobs() = runBlocking {
        withTimeout(30000) {
            val q = queue { ctx ->
                ctx.progress(0, 10, 0, 1, "file")
                ctx.progress(10, 10, 1, 1, null)
                ctx.result(ItemResult("file", ItemOutcome.DONE))
            }
            val id = q.submit()
            starts.receive().promoted()
            q.await(id, JobStatus.COMPLETED)
            val saved = disk(id).snapshot
            assertEquals(10L, saved.bytesDone)
            assertEquals(1, saved.itemsDone)
            assertEquals(ItemOutcome.DONE, saved.results.single().outcome)
        }
    }

    @Test fun failedCheckpointStopsWorkerBeforeNextPhase() = runBlocking {
        withTimeout(30000) {
            val phase = AtomicInteger()
            val q = queue { ctx ->
                val target = File(temp.root, "${ctx.id}.json")
                check(target.delete() && target.mkdir()) // force atomic replacement to fail
                phase.incrementAndGet()
                ctx.saveState()
                phase.incrementAndGet()
            }
            val id = q.submit()
            starts.receive().promoted()
            assertTrue(q.await(id, JobStatus.FAILED).error!!.contains("checkpoint"))
            stops.receive()
            assertEquals(1, phase.get())
            // Once the damaged record was set aside, the last save could replace it.
            assertEquals(JobStatus.FAILED, disk(id).snapshot.status)
            assertEquals(listOf("$id.json"), temp.root.list()!!.toList())
        }
    }

    @Test fun checkpointsAndPauseCommandsCannotPublishStaleNestedState() = runBlocking {
        withTimeout(30000) {
            val entered = CompletableDeferred<Unit>()
            val beginBatch = Channel<Unit>()
            val saved = Channel<Unit>()
            val release = CompletableDeferred<Unit>()
            val q = queue { ctx ->
                val items = JSONArray()
                ctx.state.put("items", items)
                entered.complete(Unit)
                repeat(5) {
                    beginBatch.receive()
                    repeat(10) {
                        items.put(items.length())
                        ctx.saveState()
                    }
                    saved.send(Unit)
                }
                release.await()
                ctx.checkpoint()
            }
            val id = q.submit()
            starts.receive().promoted()
            // RUNNING is published before the first worker checkpoint. Wait until past it.
            entered.await()
            repeat(5) { batch ->
                beginBatch.send(Unit)
                repeat(3) { q.pause(id); q.resume(id) }
                saved.receive()
                q.pause(id)
                // Drain every earlier pause/resume and save before reading the file.
                val drained = CompletableDeferred<Unit>()
                owner.execute { drained.complete(Unit) }
                drained.await()
                val items = disk(id).state.getJSONArray("items")
                assertEquals((batch + 1) * 10, items.length())
                repeat(items.length()) { assertEquals(it, items.getInt(it)) }
                if (batch < 4) q.resume(id)
            }
            release.complete(Unit)
            stops.receive()
            assertEquals(JobStatus.PAUSED, disk(id).snapshot.status)
            assertEquals(50, disk(id).state.getJSONArray("items").length())
            q.cancel(id)
            q.await(id, JobStatus.CANCELLED)
            Unit
        }
    }

    @Test fun stateAndResultPublishInOneSynchronousCommit() = runBlocking {
        withTimeout(30000) {
            val writes = mutableListOf<Pair<Int, Int>>()
            val journal = object : JobJournal(temp.root) {
                override fun write(record: JobRecord) {
                    super.write(record)
                    writes.add(record.state.optInt("done") to record.snapshot.results.size)
                }
            }
            val q = queue(journal) { ctx ->
                ctx.state.put("done", 1)
                ctx.commit(ItemResult("one", ItemOutcome.DONE))
                val saved = disk(ctx.id)
                check(saved.state.getInt("done") == 1 && saved.snapshot.results.single().name == "one")
                ctx.state.put("done", 2)
            }
            val id = q.submit()
            starts.receive().promoted()
            q.await(id, JobStatus.COMPLETED)
            assertEquals(listOf(0 to 0, 0 to 0, 1 to 1, 1 to 1), writes)
        }
    }

    @Test fun timeoutDuringAdmissionPreventsLaunchAndStopsAdmittedWorkerAtCheckpoint() = runBlocking {
        withTimeout(30000) {
            val firstEntered = CompletableDeferred<Unit>()
            val checkNow = CompletableDeferred<Unit>()
            val exited = CompletableDeferred<Unit>()
            val writing = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val admissions = AtomicInteger()
            val startsOrContinues = AtomicInteger()
            val restartDir = temp.newFolder()
            val journal = object : JobJournal(temp.root) {
                override fun write(record: JobRecord) {
                    if (record.snapshot.status == JobStatus.RUNNING && admissions.incrementAndGet() == 2) {
                        writing.complete(Unit)
                        check(release.await(30, TimeUnit.SECONDS))
                        super.write(record)
                        val file = File(temp.root, "${record.snapshot.id}.json")
                        file.copyTo(File(restartDir, file.name))
                    } else super.write(record)
                }
            }
            val q = queue(journal, "ops.delete") { ctx ->
                if (startsOrContinues.incrementAndGet() == 1) {
                    firstEntered.complete(Unit)
                    checkNow.await()
                    try {
                        ctx.checkpoint()
                        startsOrContinues.incrementAndGet()
                    } finally {
                        exited.complete(Unit)
                    }
                }
            }
            val first = q.submit("ops.delete", "Delete", JSONObject())
            val session = starts.receive()
            session.promoted()
            firstEntered.await()
            val second = q.submit("ops.delete", "Delete", JSONObject())
            try {
                writing.await()
                session.unavailable("Timeout")
                assertTrue(session.revoked)
                checkNow.complete(Unit)
                exited.await()
            } finally {
                release.countDown()
            }
            q.await(first, JobStatus.PAUSED)
            q.await(second, JobStatus.PAUSED)
            assertEquals(1, startsOrContinues.get())
            assertEquals(JobStatus.PAUSED, disk(second).snapshot.status)
            assertEquals(JobStatus.RUNNING, JobRecord.decode(File(restartDir, "$second.json")).snapshot.status)
            val restarted = queue(JobJournal(restartDir), "ops.delete") { error("Must confirm first") }
            restarted.loaded.first { it }
            assertEquals(JobStatus.PAUSED, restarted.jobs.value.single().status)
            assertTrue(starts.tryReceive().isFailure)
        }
    }

    @Test fun missingDataSyncTypeLeavesQueueGatedUntilRetry() = runBlocking {
        withTimeout(30000) {
            val runs = AtomicInteger()
            val q = queue { runs.incrementAndGet() }
            val id = q.submit()
            val session = starts.receive()
            val adapter = JobServiceAdapter<Unit> {}
            adapter.start(session) {}
            adapter.promoted(Unit, 0)
            session.promoted() // stale callback must not override revocation
            val paused = q.await(id, JobStatus.PAUSED)
            assertTrue(paused.current!!.contains("retry"))
            assertFalse(paused.recovered)
            assertEquals(JobStatus.PAUSED, disk(id).snapshot.status)
            val restarted = queue { runs.incrementAndGet() }
            restarted.loaded.first { it }
            assertEquals(JobStatus.PAUSED, restarted.jobs.value.single().status)
            assertTrue(starts.tryReceive().isFailure)
            assertEquals(0, runs.get())
            restarted.resume(id)
            val retry = starts.receive()
            adapter.start(retry) {}
            adapter.promoted(Unit, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            restarted.await(id, JobStatus.COMPLETED)
            assertEquals(1, runs.get())
        }
    }

    @Test fun failedCancellationLeavingQueuedDeleteRequiresExplicitResume() = runBlocking {
        withTimeout(30000) {
            val broken = object : JobJournal(temp.root) {
                override fun write(record: JobRecord) {
                    if (record.snapshot.status.finished) throw IOException("Read-only disk")
                    super.write(record)
                }
                override fun retire(id: String) { throw IOException("Read-only disk") }
            }
            val q = queue(broken, "ops.delete") { error("Must not start") }
            val id = q.submit("ops.delete", "Delete", JSONObject())
            starts.receive()
            val cancel = q.cancel(id)
            assertTrue(q.await(id, JobStatus.FAILED).error!!.contains("older checkpoint"))
            assertEquals(CancelStatus.NOT_CANCELLED, cancel.first { it != CancelStatus.CANCELLING }) // answered after the status is shown
            assertEquals(JobStatus.QUEUED, disk(id).snapshot.status)
            val runs = AtomicInteger()
            val writes = AtomicInteger()
            val readOnly = object : JobJournal(temp.root) {
                var writable = false
                override fun write(record: JobRecord) {
                    writes.incrementAndGet()
                    if (!writable) throw IOException("Read-only disk")
                    super.write(record)
                }
            }
            val restarted = queue(readOnly, "ops.delete") { runs.incrementAndGet() }
            restarted.loaded.first { it }
            val restored = restarted.jobs.value.single()
            assertEquals(JobStatus.PAUSED, restored.status)
            assertTrue(restored.current!!.contains("Resume"))
            assertEquals(0, writes.get())
            assertEquals(JobStatus.QUEUED, disk(id).snapshot.status)
            assertTrue(temp.root.listFiles()!!.none { it.extension == "bad" })
            assertTrue(starts.tryReceive().isFailure)
            readOnly.writable = true
            restarted.resume(id)
            starts.receive().promoted()
            restarted.await(id, JobStatus.COMPLETED)
            assertEquals(1, runs.get())
        }
    }

    @Test fun newlyPausedJobsAreReportedWhenRecoveryRunsInTheBackground() = runBlocking {
        withTimeout(30_000) {
            val journal = JobJournal(temp.root)
            fun saved(status: JobStatus): String {
                val id = UUID.randomUUID().toString()
                journal.write(JobRecord(JobSnapshot(id, "ops.delete", "Delete", status)))
                return id
            }
            val running = saved(JobStatus.RUNNING)
            saved(JobStatus.PAUSED)
            val queue = queue(name = "ops.delete") { error("Must confirm deletion") }
            val seen = CompletableDeferred<Set<String>>()
            val watcher = watchStops(queue.loaded, queue.jobs, flowOf(false)) { _, unseen, _ -> seen.complete(unseen) }
            try {
                assertEquals(setOf(running), seen.await())
            } finally { watcher.cancel() }
        }
    }

    @Test fun loadingPublishesRecordsBeforeReadyAndRequiresConfirmationForRunningDeletes() = runBlocking {
        withTimeout(30000) {
            val id = UUID.randomUUID().toString()
            JobJournal(temp.root).write(JobRecord(JobSnapshot(id, "ops.delete", "Delete", JobStatus.RUNNING)))
            val release = CountDownLatch(1)
            owner.execute { release.await(30, TimeUnit.SECONDS) }
            val q = queue(name = "ops.delete") { check(it.recovered) }
            assertFalse(q.loaded.value)
            release.countDown()
            q.loaded.first { it }
            assertEquals(id, q.jobs.value.single().id)
            assertEquals(JobStatus.PAUSED, q.jobs.value.single().status)
            assertEquals(JobStatus.RUNNING, disk(id).snapshot.status)
            assertTrue(starts.tryReceive().isFailure)
            q.resume(id)
            starts.receive().promoted()
            q.await(id, JobStatus.COMPLETED)
            Unit
        }
    }

    @Test fun timeoutPreservesAlreadyQueuedStateSave() = queuedWriteBeforeTimeout(withResult = false)

    @Test fun timeoutPreservesAlreadyQueuedItemCommit() = queuedWriteBeforeTimeout(withResult = true)

    private fun queuedWriteBeforeTimeout(withResult: Boolean) = runBlocking {
        withTimeout(30000) {
            val entered = CompletableDeferred<Unit>()
            val renamed = CompletableDeferred<Unit>()
            val holding = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val q = queue { ctx ->
                entered.complete(Unit)
                renamed.await()
                ctx.state.put("renamed", true)
                if (withResult) ctx.commit(ItemResult("archive", ItemOutcome.DONE)) else ctx.saveState()
                ctx.checkpoint()
                error("Work must stop at the execution checkpoint")
            }
            val id = q.submit()
            val session = starts.receive()
            session.promoted()
            entered.await()
            owner.execute {
                holding.complete(Unit)
                release.await(30, TimeUnit.SECONDS)
            }
            try {
                holding.await()
                val submitted = CompletableDeferred<Unit>()
                nextSubmission.set(submitted)
                renamed.complete(Unit)
                submitted.await()
                session.unavailable("Timeout")
            } finally {
                release.countDown()
            }
            q.await(id, JobStatus.PAUSED)
            val saved = disk(id)
            assertTrue(saved.state.getBoolean("renamed"))
            assertEquals(if (withResult) 1 else 0, saved.snapshot.results.size)
            assertEquals(JobStatus.PAUSED, saved.snapshot.status)
        }
    }

    private class CountedObject : JSONObject() {
        var visits = 0

        override fun opt(name: String?): Any? {
            visits++
            return super.opt(name)
        }

        override fun keys(): MutableIterator<String> {
            visits += length()
            return super.keys()
        }
    }

    @Test fun scopedCommitsVisitOneOutcomeRegardlessOfPlanSize() = runBlocking {
        withTimeout(60000) {
            val visits = mutableListOf<Pair<Int, Int>>()
            val q = queue { ctx ->
                val plan = CountedObject()
                val outcomes = CountedObject()
                ctx.state.put("plan", plan).put("outcomes", outcomes)
                for (size in listOf(1, 10000)) {
                    for (i in plan.length() until size) {
                        plan.put(i.toString(), i)
                        outcomes.put(i.toString(), "pending")
                    }
                    ctx.saveState()
                    val key = (size - 1).toString()
                    plan.visits = 0
                    outcomes.visits = 0
                    outcomes.put(key, "done")
                    ctx.commit(ItemResult(key, ItemOutcome.DONE), listOf("outcomes", key))
                    visits.add(plan.visits to outcomes.visits)
                    plan.visits = 0
                    outcomes.visits = 0
                    outcomes.put(key, "saved")
                    ctx.saveState(listOf("outcomes", key))
                    visits.add(plan.visits to outcomes.visits)
                }
            }
            val id = q.submit()
            starts.receive().promoted()
            q.await(id, JobStatus.COMPLETED)
            assertEquals(List(4) { 0 to 1 }, visits)
            val recovered = disk(id)
            assertEquals(10000, recovered.state.getJSONObject("plan").length())
            assertEquals("saved", recovered.state.getJSONObject("outcomes").getString("9999"))
            assertEquals(listOf("0", "9999"), recovered.snapshot.results.map { it.name })
        }
    }

    @Test fun scopedSaveAndCommitRecoverLikeFullDiffWithoutLeakingOtherChanges() = runBlocking {
        withTimeout(30000) {
            suspend fun run(scoped: Boolean): JobRecord {
                val q = queue { ctx ->
                    val outcomes = JSONObject().put("a/b.c", "first").put("remove", 1)
                    ctx.state.put("outcomes", outcomes).put("items", JSONArray().put(0))
                    if (scoped) {
                        ctx.saveState(listOf("outcomes", "a/b.c"), listOf("outcomes", "remove"), listOf("items", "0"))
                    } else ctx.saveState()
                    outcomes.put("a/b.c", "updated").remove("remove")
                    outcomes.put("nested", JSONObject().put("null", JSONObject.NULL))
                    ctx.state.getJSONArray("items").put(1).put(2)
                    val item = ItemResult("file", ItemOutcome.DONE)
                    if (scoped) {
                        ctx.state.put("unselected", "must stay in memory")
                        ctx.commit(item, listOf("outcomes", "a/b.c"), listOf("outcomes", "remove"),
                            listOf("outcomes", "nested", "null"), listOf("outcomes", "nested"),
                            listOf("items", "2"), listOf("items", "1"), listOf("items", "1"))
                    } else ctx.commit(item)
                }
                val id = q.submit()
                starts.receive().promoted()
                q.await(id, JobStatus.COMPLETED)
                stops.receive()
                return disk(id)
            }
            val full = run(false)
            val selected = run(true)
            assertFalse(selected.state.has("unselected"))
            assertEquals(full.snapshot.results, selected.snapshot.results)
            assertEquals(full.state.toString(), selected.state.toString())
        }
    }

    @Test fun failedCompactionDoesNotFailWorkerOrRetireItsJournal() = runBlocking {
        withTimeout(30000) {
            val journal = object : JobJournal(temp.root, minLogBytes = 1) {
                var attempts = 0
                override fun stageSnapshot(tmp: File, bytes: ByteArray) {
                    if (++attempts > 1) throw IOException("No room for a second snapshot")
                    super.stageSnapshot(tmp, bytes)
                }
            }
            val q = queue(journal) { ctx ->
                repeat(4) {
                    ctx.state.put("n", it + 1)
                    ctx.commit(ItemResult("item-$it", ItemOutcome.DONE))
                }
            }
            val id = q.submit()
            starts.receive().promoted()
            q.await(id, JobStatus.COMPLETED)
            assertTrue(journal.attempts > 1)
            val saved = disk(id)
            assertEquals(JobStatus.COMPLETED, saved.snapshot.status)
            assertEquals(4, saved.state.getInt("n"))
            assertEquals(4, saved.snapshot.results.size)
            assertTrue(temp.root.listFiles()!!.none { it.extension == "bad" })
        }
    }

    @Test fun directorySyncFailureAfterRenameUsesReplacementOffsetForTerminalCheckpoint() =
        checkDirectorySyncFailure(persistent = false)

    @Test fun repeatedDirectorySyncFailureReportsUncertainDurabilityAndPreservesReplacement() =
        checkDirectorySyncFailure(persistent = true)

    private fun checkDirectorySyncFailure(persistent: Boolean) = runBlocking {
        withTimeout(30000) {
            val journal = object : JobJournal(temp.root, minLogBytes = 1) {
                var syncs = 0
                override fun sync(directory: File) {
                    if (directory != temp.root) return super.sync(directory)
                    syncs++
                    if (syncs == 2 || (persistent && syncs > 2)) throw IOException("Directory sync failed after compaction")
                    super.sync(directory)
                }
            }
            val q = queue(journal) { ctx ->
                repeat(5) {
                    ctx.state.put("n", it + 1)
                    ctx.commit(ItemResult("item-$it", ItemOutcome.DONE))
                }
            }
            val id = q.submit()
            starts.receive().promoted()
            val failed = q.await(id, JobStatus.FAILED)
            stops.receive()
            assertEquals(persistent, failed.error!!.contains("uncertain"))
            // The failed save, the next one, and if that failed too the last one after the worker.
            assertEquals(if (persistent) 4 else 3, journal.syncs)
            val saved = disk(id)
            assertEquals(JobStatus.FAILED, saved.snapshot.status)
            assertEquals(failed.results, saved.snapshot.results)
            assertTrue(saved.snapshot.results.isNotEmpty())
            assertEquals(saved.snapshot.results.size, saved.state.getInt("n"))
            assertEquals(File(temp.root, "$id.json").length(), saved.offset)
            assertTrue(temp.root.listFiles()!!.none { it.extension == "bad" })
        }
    }

    @Test fun cancellationWhileOwnerReleasesSlotPreventsAdmission() = runBlocking {
        withTimeout(30000) {
            val entered = Channel<String>(Channel.UNLIMITED)
            val releaseWorker = CompletableDeferred<String>()
            val releasingSlot = CompletableDeferred<Unit>()
            val releaseOwner = CountDownLatch(1)
            val admissions = mutableListOf<String>()
            val journal = object : JobJournal(temp.root) {
                override fun write(record: JobRecord) {
                    if (record.snapshot.status == JobStatus.RUNNING) admissions.add(record.snapshot.id)
                    if (record.snapshot.status == JobStatus.COMPLETED) {
                        releasingSlot.complete(Unit)
                        check(releaseOwner.await(30, TimeUnit.SECONDS))
                    }
                    super.write(record)
                }
            }
            val q = queue(journal) { ctx ->
                entered.send(ctx.id)
                if (releaseWorker.await() != ctx.id) awaitCancellation()
            }
            val first = q.submit()
            val second = q.submit()
            val third = q.submit()
            starts.receive().promoted()
            assertEquals(setOf(first, second), setOf(entered.receive(), entered.receive()))
            q.await(third, JobStatus.QUEUED)
            releaseWorker.complete(first)
            val cancel = try {
                releasingSlot.await()
                q.cancel(third).also { assertEquals(CancelStatus.CANCELLING, it.value) }
            } finally {
                releaseOwner.countDown()
            }
            assertEquals(CancelStatus.CANCELLED, cancel.first { it != CancelStatus.CANCELLING })
            assertEquals(JobStatus.CANCELLED, disk(third).snapshot.status)
            assertFalse(third in admissions)
            assertTrue(entered.tryReceive().isFailure)
            q.cancel(second)
            stops.receive()
            Unit
        }
    }

    @Test fun cancellationDuringAdmissionSyncPreventsWorkerLaunch() = runBlocking {
        withTimeout(30000) {
            val writing = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val journal = object : JobJournal(temp.root) {
                override fun write(record: JobRecord) {
                    if (record.snapshot.status == JobStatus.RUNNING) {
                        writing.complete(Unit)
                        check(release.await(30, TimeUnit.SECONDS))
                    }
                    super.write(record)
                }
            }
            val runs = AtomicInteger()
            val q = queue(journal) { runs.incrementAndGet() }
            val id = q.submit()
            starts.receive().promoted()
            try {
                writing.await()
                assertEquals(CancelStatus.CANCELLING, q.cancel(id).value)
            } finally {
                release.countDown()
            }
            q.await(id, JobStatus.CANCELLED)
            assertEquals(0, runs.get())
        }
    }

    @Test fun unambiguousRunningJobStillAutoRecovers() = runBlocking {
        withTimeout(30000) {
            val id = UUID.randomUUID().toString()
            JobJournal(temp.root).write(JobRecord(JobSnapshot(id, "test", "Job", JobStatus.RUNNING)))
            val q = queue { check(it.recovered) }
            starts.receive().promoted()
            assertTrue(q.await(id, JobStatus.COMPLETED).recovered)
        }
    }

    @Test fun damagedCancellationPausesRunningDelete() = damagedTail("ops.delete", JobStatus.RUNNING)
    @Test fun tornCancellationPausesQueuedMove() = damagedTail("ops.transfer", JobStatus.QUEUED)
    @Test fun tornCancellationPausesQueuedArchive() = damagedTail("archive.create", JobStatus.QUEUED)
    @Test fun multipleDamagedFramesRequireConfirmation() = damagedTail("test", JobStatus.RUNNING, multiple = true)

    private fun damagedTail(name: String, status: JobStatus, multiple: Boolean = false) = runBlocking {
        withTimeout(30000) {
            val id = UUID.randomUUID().toString()
            val journal = JobJournal(temp.root)
            val record = JobRecord(JobSnapshot(id, name, "Job", status), JSONObject().put("move", true))
            journal.write(record)
            val file = File(temp.root, "$id.json")
            if (multiple) {
                val offset = record.offset
                journal.write(record)
                java.io.RandomAccessFile(file, "rw").use { it.seek(offset + 18); it.write(0) }
            }
            record.snapshot = record.snapshot.copy(status = JobStatus.CANCELLED)
            val offset = record.offset
            journal.write(record)
            java.io.RandomAccessFile(file, "rw").use {
                if (status == JobStatus.QUEUED) it.setLength(it.length() - 4)
                else { it.seek(offset + 18); it.write(0) }
            }
            val before = file.readBytes()
            val q = queue(name = name) { check(it.recovered) }
            q.loaded.first { it }
            val paused = q.jobs.value.single()
            assertEquals(JobStatus.PAUSED, paused.status)
            assertTrue(paused.current!!.contains("uncertain"))
            assertFalse(paused.recovered)
            assertTrue(starts.tryReceive().isFailure)
            assertTrue(before.contentEquals(file.readBytes()))
            q.resume(id)
            starts.receive().promoted()
            q.await(id, JobStatus.COMPLETED)
            assertFalse(disk(id).recoveryUncertain)
        }
    }

    @Test fun oversizedStateFailsJobAndLeavesReadableRecord() = runBlocking {
        withTimeout(30000) {
            val q = queue { ctx ->
                ctx.state.put("huge", "x".repeat(JobRecord.MAX_PAYLOAD_BYTES + 1))
                ctx.saveState()
                error("Oversized state was accepted")
            }
            val id = q.submit()
            starts.receive().promoted()
            assertTrue(q.await(id, JobStatus.FAILED).error!!.contains("journal limit"))
            val saved = disk(id)
            assertEquals(JobStatus.FAILED, saved.snapshot.status)
            assertFalse(saved.state.has("huge"))
        }
    }

    @Test fun retriedCancelPreservesTornTailUntilAtomicReplacement() = runBlocking {
        withTimeout(30000) {
            val id = UUID.randomUUID().toString()
            val record = JobRecord(JobSnapshot(id, "ops.transfer", "Move", JobStatus.RUNNING))
            JobJournal(temp.root).write(record)
            val file = File(temp.root, "$id.json")
            record.snapshot = record.snapshot.copy(status = JobStatus.CANCELLED)
            file.appendBytes(record.entry().dropLast(4).toByteArray())
            val torn = file.readBytes()
            val interrupted = temp.newFolder()
            val journal = object : JobJournal(temp.root) {
                override fun stageSnapshot(tmp: File, bytes: ByteArray) {
                    super.stageSnapshot(tmp, bytes)
                    // Crash image after staging the new frame, immediately before publication.
                    file.copyTo(File(interrupted, file.name))
                    tmp.copyTo(File(interrupted, tmp.name))
                }
            }
            val q = queue(journal, "ops.transfer") { error("Must never run") }
            q.await(id, JobStatus.PAUSED)
            val cancel = q.cancel(id)
            assertEquals(CancelStatus.CANCELLED, cancel.first { it != CancelStatus.CANCELLING })
            assertEquals(JobStatus.CANCELLED, disk(id).snapshot.status)
            assertFalse(disk(id).recoveryUncertain)
            assertTrue(torn.contentEquals(File(interrupted, file.name).readBytes()))
            val restarted = queue(JobJournal(interrupted), "ops.transfer") { error("Must never run") }
            restarted.loaded.first { it }
            assertEquals(JobStatus.PAUSED, restarted.jobs.value.single().status)
            assertTrue(restarted.jobs.value.single().current!!.contains("uncertain"))
            assertTrue(starts.tryReceive().isFailure)
        }
    }

    @Test fun oversizedEnvelopeKeepsPriorStateAndResults() = oversizedEnvelope(largeResult = false)

    @Test fun oversizedResultKeepsPriorStateAndResults() = oversizedEnvelope(largeResult = true)

    private fun oversizedEnvelope(largeResult: Boolean) = runBlocking {
        withTimeout(120000) {
            val q = queue { ctx ->
                ctx.state.put("n", 1)
                ctx.commit(ItemResult("kept", ItemOutcome.DONE))
                // The value fits alone, as does its edit or result. Adding metadata exceeds the cap.
                val value = "x".repeat(JobRecord.MAX_PAYLOAD_BYTES - 64)
                ctx.state.put("n", 2)
                if (largeResult) {
                    ctx.commit(ItemResult(value, ItemOutcome.DONE))
                } else {
                    ctx.state.put("large", value)
                    ctx.commit(ItemResult("rejected", ItemOutcome.DONE))
                }
                error("Oversized frame was accepted")
            }
            val id = q.submit()
            starts.receive().promoted()
            val failed = q.await(id, JobStatus.FAILED)
            assertTrue(failed.error!!.contains("journal limit"))
            assertEquals(listOf("kept"), failed.results.map { it.name })
            val saved = disk(id)
            assertEquals(JobStatus.FAILED, saved.snapshot.status)
            assertEquals(1, saved.state.getInt("n"))
            assertFalse(saved.state.has("large"))
            assertEquals(failed.results, saved.snapshot.results)
            assertTrue(temp.root.listFiles()!!.none { it.extension == "bad" })
        }
    }

    @Test fun submitWaitsForDirectorySyncBeforeReturningAnId() = submissionSync(fail = false)

    @Test fun failedInitialCommitIsNeverAcknowledgedOrScheduled() = submissionSync(fail = true)

    private fun submissionSync(fail: Boolean) = runBlocking {
        withTimeout(30000) {
            val caller = Thread.currentThread()
            val syncing = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val journal = object : JobJournal(temp.root) {
                override fun sync(directory: File) {
                    check(Thread.currentThread() !== caller)
                    if (directory == temp.root && syncing.complete(Unit)) {
                        check(release.await(30, TimeUnit.SECONDS))
                        if (fail) throw IOException("Cannot sync jobs directory")
                    }
                    super.sync(directory)
                }
            }
            val q = queue(journal) { error("Not promoted") }
            val submit = async { runCatching { q.submit() } }
            try {
                syncing.await()
                assertFalse(submit.isCompleted)
                assertTrue(starts.tryReceive().isFailure)
            } finally {
                release.countDown()
            }
            val result = submit.await()
            if (fail) {
                assertTrue(result.exceptionOrNull() is IOException)
                val failed = q.jobs.first { it.isNotEmpty() }.single()
                assertEquals(JobStatus.FAILED, failed.status)
                assertEquals(failed.error, result.exceptionOrNull()!!.message)
                assertEquals(JobStatus.FAILED, disk(failed.id).snapshot.status)
                assertTrue(starts.tryReceive().isFailure)
            } else {
                val id = result.getOrThrow()
                assertEquals(JobStatus.QUEUED, disk(id).snapshot.status)
                starts.receive()
                q.cancel(id)
                q.await(id, JobStatus.CANCELLED)
            }
            Unit
        }
    }

    @Test fun timeoutKeepsPasswordForEncryptedCreateUntilResumeCompletes() = encryptedCreate(cancel = false)

    @Test fun cancellingAndRemovingInterruptedCreateReleasesPassword() = encryptedCreate(cancel = true)

    private fun encryptedCreate(cancel: Boolean) = runBlocking {
        withTimeout(60000) {
            val root = TestEnv.init()
            val input = root.resolve("input.txt")
            input.toFile().writeText("test content")
            val password = "fixture password".toCharArray()
            val ref = ArchivePasswords.remember(password)
            // Each lookup is a copy. Release proves the stored reference is gone.
            assertTrue(password.contentEquals(ArchivePasswords.byRef(ref)))
            val spec = CreateJob.spec(listOf(input.loc()), root.loc(), "encrypted.zip", ArchiveFormat.ZIP, ref)
            val entered = CompletableDeferred<Unit>()
            val unwound = CompletableDeferred<Unit>()
            val released = CompletableDeferred<Unit>()
            val kind = object : JobKind by CreateJob {
                override fun onTerminal(spec: JSONObject) {
                    CreateJob.onTerminal(spec)
                    released.complete(Unit)
                }

                override suspend fun run(spec: JSONObject, ctx: JobContext) {
                    if (ctx.recovered) return CreateJob.run(spec, ctx)
                    // Interrupt inside the real create worker, after its password lookup.
                    try {
                        CreateJob.run(spec, object : JobContext by ctx {
                            override suspend fun checkpoint() {
                                entered.complete(Unit)
                                awaitCancellation()
                            }
                        })
                    } finally {
                        unwound.complete(Unit)
                    }
                }
            }
            try {
                val q = queue(kind)
                val id = q.submit(kind.kind, "Create ZIP", spec)
                val session = starts.receive()
                session.promoted()
                entered.await()
                session.unavailable("Timeout")
                q.await(id, JobStatus.PAUSED)
                unwound.await()
                assertFalse(released.isCompleted)
                assertTrue(password.contentEquals(ArchivePasswords.byRef(ref)))
                if (cancel) {
                    q.cancel(id)
                    q.await(id, JobStatus.CANCELLED)
                    q.remove(id)
                    q.jobs.first { it.isEmpty() }
                } else {
                    q.resume(id)
                    starts.receive().promoted()
                    val done = q.jobs.first { it.single().status.finished }.single()
                    assertEquals(done.error, JobStatus.COMPLETED, done.status)
                    assertTrue(ArchiveFileSystem.checkPassword(root.resolve("encrypted.zip").loc(), password))
                }
                released.await()
                assertEquals(null, ArchivePasswords.byRef(ref))
            } finally {
                ArchivePasswords.forgetRef(ref)
                root.toFile().deleteRecursively()
            }
        }
    }

    @Test fun cancellingQueuedExtractionReleasesPasswordWithoutWorker() = runBlocking {
        withTimeout(30000) {
            val ref = ArchivePasswords.remember("fixture password".toCharArray())
            val q = queue(ExtractJob)
            val id = q.submit(ExtractJob.kind, "Extract", JSONObject().put("passwordRef", ref))
            starts.receive()
            q.cancel(id)
            q.await(id, JobStatus.CANCELLED)
            assertEquals(null, ArchivePasswords.byRef(ref))
        }
    }
}
