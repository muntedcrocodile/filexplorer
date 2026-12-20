// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class JobQueueTest {
    @get:Rule val temp = TemporaryFolder()
    private val owner = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue())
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
        val caller = Thread.currentThread()
        val kind = object : JobKind {
            override val kind = name
            override suspend fun run(spec: JSONObject, ctx: JobContext) {
                val finished = CompletableDeferred<Unit>()
                completions.add(finished)
                currentCoroutineContext().job.invokeOnCompletion { finished.complete(Unit) }
                runJob(ctx)
            }
        }
        return JobQueue({
            check(Thread.currentThread() !== caller)
            journal
        }, mapOf(name to kind), foreground, { error("No Android context") }, owner).also { it.start() }
    }

    private fun JobQueue.submit() = submit("test", "Job", JSONObject())
    private suspend fun JobQueue.await(id: String, status: JobStatus): JobSnapshot =
        jobs.first { list -> list.any { it.id == id && it.status == status } }.single { it.id == id }

    private fun disk(id: String) = JobRecord.decode(File(temp.root, "$id.json"))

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
            assertEquals("Timeout", q.await(id, JobStatus.PAUSED).current)
            assertEquals(JobStatus.PAUSED, disk(id).snapshot.status)
            q.resume(id)
            val replacement = starts.receive()
            q.await(id, JobStatus.QUEUED)
            replacement.promoted()
            q.await(id, JobStatus.COMPLETED)
            assertEquals(replacement, stops.receive())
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
            assertTrue(temp.root.listFiles()!!.none { it.extension in setOf("tmp", "json") })
        }
    }

    @Test fun checkpointsAndPauseCommandsCannotPublishStaleNestedState() = runBlocking {
        withTimeout(30000) {
            val begin = CompletableDeferred<Unit>()
            val done = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val q = queue { ctx ->
                val items = JSONArray()
                ctx.state.put("items", items)
                begin.await()
                repeat(50) {
                    items.put(it)
                    ctx.saveState()
                }
                done.complete(Unit)
                release.await()
                ctx.checkpoint()
            }
            val id = q.submit()
            starts.receive().promoted()
            q.await(id, JobStatus.RUNNING)
            begin.complete(Unit)
            repeat(12) { q.pause(id); q.resume(id) }
            q.pause(id)
            var previous = 0
            while (!done.isCompleted) {
                val items = disk(id).state.optJSONArray("items")
                val count = items?.length() ?: 0
                assertTrue(count >= previous)
                repeat(count) { assertEquals(it, items!!.getInt(it)) }
                previous = count
                delay(1)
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
            val journal = object : JobJournal(temp.root) {
                override fun write(record: JobRecord) {
                    if (record.snapshot.status == JobStatus.RUNNING && admissions.incrementAndGet() == 2) {
                        writing.complete(Unit)
                        check(release.await(30, TimeUnit.SECONDS))
                    }
                    super.write(record)
                }
            }
            val q = queue(journal) { ctx ->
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
            val first = q.submit()
            val session = starts.receive()
            session.promoted()
            firstEntered.await()
            val second = q.submit()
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
            assertTrue(starts.tryReceive().isFailure)
        }
    }

    @Test fun missingDataSyncTypeLeavesQueueGatedUntilRetry() = runBlocking {
        withTimeout(30000) {
            val runs = AtomicInteger()
            val q = queue { runs.incrementAndGet() }
            val id = q.submit()
            val session = starts.receive()
            assertFalse(JobService.confirmDataSync(session, 0))
            session.promoted() // stale callback must not override revocation
            q.jobs.first { jobs -> jobs.any { it.id == id && it.current?.contains("retry") == true } }
            assertEquals(JobStatus.QUEUED, disk(id).snapshot.status)
            assertTrue(starts.tryReceive().isFailure)
            assertEquals(0, runs.get())
            q.pause(id)
            q.resume(id)
            val retry = starts.receive()
            assertTrue(JobService.confirmDataSync(retry, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC))
            retry.promoted()
            q.await(id, JobStatus.COMPLETED)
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
            q.cancel(id)
            assertTrue(q.await(id, JobStatus.FAILED).error!!.contains("older checkpoint"))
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

    @Test fun loadingPublishesRecordsBeforeReadyAndRecoversRunningDeletes() = runBlocking {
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
                renamed.complete(Unit)
                // The worker has submitted its commit, but the owner cannot execute it yet.
                while (owner.queue.isEmpty()) delay(1)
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
            assertEquals(3, journal.syncs)
            val saved = disk(id)
            assertEquals(JobStatus.FAILED, saved.snapshot.status)
            assertEquals(failed.results, saved.snapshot.results)
            assertTrue(saved.snapshot.results.isNotEmpty())
            assertEquals(saved.snapshot.results.size, saved.state.getInt("n"))
            assertEquals(File(temp.root, "$id.json").length(), saved.offset)
            assertTrue(temp.root.listFiles()!!.none { it.extension == "bad" })
        }
    }
}
