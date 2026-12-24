// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Runs jobs through [JobQueue] and [JobServiceAdapter] and counts what happens to the wake lock. */
class JobWakeLockTest {
    @get:Rule val temp = TemporaryFolder()

    private class Lock : JobWakeLock {
        val held = MutableStateFlow(false)
        val extended = MutableStateFlow(0)
        @Volatile var acquired = 0
        @Volatile var released = 0
        @Volatile var timeout = 0L

        override fun acquire(timeoutMillis: Long) {
            timeout = timeoutMillis
            if (held.value) extended.value++ else {
                acquired++
                held.value = true
            }
        }

        // Counts a second release too, so that it breaks the balance.
        override fun release() {
            released++
            held.value = false
        }

        fun assertHeld(times: Int) {
            assertTrue("The lock is not held", held.value)
            assertEquals("acquired", times, acquired)
            assertEquals("released", times - 1, released)
        }

        fun assertReleased(times: Int) {
            assertFalse("The lock is still held", held.value)
            assertEquals("acquired", times, acquired)
            assertEquals("released", times, released)
        }
    }

    private val lock = Lock()
    private val latches = mutableListOf<CountDownLatch>()
    // A worker's completion handler can post just after the test has shut its owner down.
    private val owner = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue(), ThreadPoolExecutor.DiscardPolicy())

    /** Stands in for Android's main thread, which makes every adapter call. */
    private val main = Executors.newSingleThreadExecutor()
    private val teardowns = AtomicInteger()
    private val adapter = JobServiceAdapter<Unit> { teardowns.incrementAndGet() }
    @Volatile private var refuse = false
    @Volatile private var beforePromotion: CountDownLatch? = null
    private val foreground = object : JobForeground {
        override fun start(session: ForegroundSession) = main.execute {
            adapter.start(session) {}
            beforePromotion?.await(30, TimeUnit.SECONDS)
            // JobService stops itself like this when startForeground throws.
            if (refuse) adapter.stop(Unit, JobServiceAdapter.REFUSED)
            else adapter.promoted(Unit, FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        }
        override fun stop(session: ForegroundSession) = main.execute { adapter.idle(session) }
    }

    private fun onMain(action: () -> Unit) { main.submit(Runnable { action() }).get(30, TimeUnit.SECONDS) }

    @After fun shutdown() {
        latches.forEach { it.countDown() }
        owner.shutdown()
        assertTrue(owner.awaitTermination(30, TimeUnit.SECONDS))
        main.shutdown()
        assertTrue(main.awaitTermination(30, TimeUnit.SECONDS))
    }

    private fun latch() = CountDownLatch(1).also { latches.add(it) }

    private fun queue(
        journal: JobJournal = JobJournal(temp.root), stallMillis: Long = 300_000,
        unwindLimit: suspend () -> Unit = { delay(60_000) },
        runJob: suspend (JSONObject, JobContext) -> Unit,
    ): JobQueue {
        val kind = object : JobKind {
            override val kind = "test"
            override suspend fun run(spec: JSONObject, ctx: JobContext) = runJob(spec, ctx)
        }
        return JobQueue({ journal }, mapOf("test" to kind), foreground, { error("No Android context") }, owner,
            unwindLimit, abortMillis = 100, wakeLock = lock, stallMillis = stallMillis) { true }.also { it.start() }
    }

    private suspend fun JobQueue.submit(n: Int = 0) = submit("test", "Job", JSONObject().put("n", n))
    private suspend fun JobQueue.await(id: String, status: JobStatus): JobSnapshot =
        jobs.first { list -> list.any { it.id == id && it.status == status } }.single { it.id == id }

    private fun test(body: suspend () -> Unit) = runBlocking { withTimeout(60_000) { body() } }

    @Test fun aQueuedJobHoldsNothingAndAFinishedJobReleases() = test {
        val promotion = latch()
        beforePromotion = promotion
        val proceed = CompletableDeferred<Unit>()
        val q = queue { _, _ -> proceed.await() }
        val id = q.submit()
        q.await(id, JobStatus.QUEUED)
        assertEquals(0, lock.acquired)
        promotion.countDown()
        q.await(id, JobStatus.RUNNING)
        lock.assertHeld(1)
        proceed.complete(Unit)
        q.await(id, JobStatus.COMPLETED)
        lock.assertReleased(1)
    }

    @Test fun aFailedJobReleases() = failing { FsException(FsError.IO, "Read failed") }
    @Test fun aWorkerWithAnUnexpectedExceptionReleases() = failing { IllegalStateException("Unexpected") }
    @Test fun aWorkerThatThrowsAnErrorReleases() = failing { StackOverflowError() }

    private fun failing(failure: () -> Throwable) = test {
        val proceed = CompletableDeferred<Unit>()
        val q = queue { _, _ ->
            proceed.await()
            throw failure()
        }
        val id = q.submit()
        q.await(id, JobStatus.RUNNING)
        lock.assertHeld(1)
        proceed.complete(Unit)
        q.await(id, JobStatus.FAILED)
        lock.assertReleased(1)
    }

    @Test fun aFailedCheckpointWriteReleases() = test {
        val journal = object : JobJournal(temp.root) {
            @Volatile var broken = false
            override fun write(record: JobRecord) {
                if (broken && !record.snapshot.status.finished) throw IOException("Disk full")
                super.write(record)
            }
        }
        val proceed = CompletableDeferred<Unit>()
        val q = queue(journal) { _, ctx ->
            proceed.await()
            ctx.saveState()
        }
        val id = q.submit()
        q.await(id, JobStatus.RUNNING)
        lock.assertHeld(1)
        journal.broken = true
        proceed.complete(Unit)
        q.await(id, JobStatus.FAILED)
        lock.held.first { !it } // the worker has to return first
        lock.assertReleased(1)
    }

    @Test fun aDamagedCheckpointPausesAndReleases() = test {
        val q = queue { _, _ -> throw FsException(FsError.INVALID, "damaged", InvalidCheckpoint()) }
        q.await(q.submit(), JobStatus.PAUSED)
        lock.assertReleased(1)
    }

    @Test fun pauseReleasesAndResumeAcquiresAgain() = test {
        val finish = CompletableDeferred<Unit>()
        val q = queue { _, ctx ->
            while (!finish.isCompleted) {
                ctx.checkpoint()
                delay(5)
            }
        }
        val id = q.submit()
        q.await(id, JobStatus.RUNNING)
        lock.assertHeld(1)
        q.pause(id)
        q.await(id, JobStatus.PAUSED)
        lock.assertReleased(1)
        q.resume(id)
        q.await(id, JobStatus.RUNNING)
        lock.assertHeld(2)
        finish.complete(Unit)
        q.await(id, JobStatus.COMPLETED)
        lock.assertReleased(2)
    }

    /** An archive password prompt pauses the job, then waits without reaching a checkpoint. */
    @Test fun aPausedWorkerThatNeverReachesACheckpointReleases() = test {
        val asked = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        val q = queue { _, ctx ->
            asked.complete(Unit)
            answered.await()
            ctx.checkpoint()
        }
        val id = q.submit()
        asked.await()
        q.pause(id)
        q.await(id, JobStatus.PAUSED)
        lock.assertReleased(1)
        q.resume(id)
        q.await(id, JobStatus.RUNNING)
        lock.assertHeld(2)
        answered.complete(Unit)
        q.await(id, JobStatus.COMPLETED)
        lock.assertReleased(2)
    }

    @Test fun aJobWaitingForAnAnswerHoldsNothing() = test {
        val proceed = CompletableDeferred<Unit>()
        val q = queue { _, ctx ->
            ctx.resolveConflict(Entry(Location.Local("/file"), "file", EntryType.FILE), "file", null)
            proceed.await()
        }
        val id = q.submit()
        val question = q.await(id, JobStatus.WAITING).question!!
        lock.assertReleased(1)
        question.answer.complete(ConflictDecision(ConflictChoice.SKIP))
        q.await(id, JobStatus.RUNNING)
        lock.assertHeld(2)
        proceed.complete(Unit)
        q.await(id, JobStatus.COMPLETED)
        lock.assertReleased(2)
    }

    @Test fun aCancelledJobReleasesOnlyAfterItsRollback() = test {
        val entered = CompletableDeferred<Unit>()
        val unwinding = CompletableDeferred<Unit>()
        val rolledBack = latch()
        val q = queue { _, _ ->
            try {
                entered.complete(Unit)
                awaitCancellation()
            } finally {
                unwinding.complete(Unit)
                rolledBack.await(30, TimeUnit.SECONDS)
            }
        }
        val id = q.submit()
        entered.await()
        q.cancel(id)
        unwinding.await()
        q.jobs.first { it.single().cancelling }
        lock.assertHeld(1)
        rolledBack.countDown()
        q.await(id, JobStatus.CANCELLED)
        lock.assertReleased(1)
    }

    @Test fun aCancelledWorkerThatNeverReturnsReleasesAtItsDeadline() = test {
        val entered = CompletableDeferred<Unit>()
        val stuck = latch()
        val q = queue(unwindLimit = {}) { _, _ ->
            entered.complete(Unit)
            stuck.await(60, TimeUnit.SECONDS)
        }
        val id = q.submit()
        entered.await()
        lock.assertHeld(1)
        q.cancel(id)
        q.await(id, JobStatus.CANCELLED)
        assertEquals("The worker is still blocked", 1L, stuck.count)
        lock.assertReleased(1)
    }

    @Test fun oneJobEndingKeepsTheLockForTheOthers() = test {
        val gates = List(3) { CompletableDeferred<Unit>() }
        val q = queue { spec, _ -> gates[spec.getInt("n")].await() }
        val ids = List(3) { q.submit(it) }
        q.await(ids[0], JobStatus.RUNNING)
        q.await(ids[1], JobStatus.RUNNING)
        assertEquals(JobStatus.QUEUED, q.jobs.value.single { it.id == ids[2] }.status)
        lock.assertHeld(1)
        gates[0].complete(Unit)
        q.await(ids[0], JobStatus.COMPLETED)
        q.await(ids[2], JobStatus.RUNNING)
        lock.assertHeld(1)
        gates[1].complete(Unit)
        q.await(ids[1], JobStatus.COMPLETED)
        lock.assertHeld(1)
        gates[2].complete(Unit)
        q.await(ids[2], JobStatus.COMPLETED)
        lock.assertReleased(1)
    }

    /** Android's dataSync limit, then a Resume that Android refuses because the limit is used up. */
    @Test fun theTimeLimitPausesReleasesAndAllowsALaterResume() = test {
        val saved = CompletableDeferred<Unit>()
        val resumedWith = CompletableDeferred<Int>()
        val q = queue { _, ctx ->
            if (!ctx.recovered) {
                ctx.state.put("item", 7)
                ctx.saveState()
                saved.complete(Unit)
                awaitCancellation()
            }
            resumedWith.complete(ctx.state.getInt("item"))
        }
        val id = q.submit()
        saved.await()
        q.await(id, JobStatus.RUNNING)
        lock.assertHeld(1)
        val journalBusy = latch()
        owner.execute { journalBusy.await(30, TimeUnit.SECONDS) }
        onMain { adapter.timeout(Unit) }
        assertEquals("The service must stop without waiting for the journal", 1, teardowns.get())
        journalBusy.countDown()
        val limit = q.await(id, JobStatus.PAUSED).current!!
        assertTrue(limit, limit.startsWith("Android's background transfer limit was reached."))
        lock.assertReleased(1)
        val disk = JobRecord.decode(File(temp.root, "$id.json"))
        assertEquals(JobStatus.PAUSED, disk.snapshot.status)
        assertEquals(7, disk.state.getInt("item"))

        refuse = true
        q.resume(id)
        q.jobs.first { it.single().current == JobServiceAdapter.REFUSED }
        assertEquals(JobStatus.PAUSED, q.jobs.value.single().status)
        lock.assertReleased(1)

        refuse = false
        q.resume(id)
        q.await(id, JobStatus.COMPLETED)
        assertEquals(7, resumedWith.await())
        lock.assertReleased(2)
    }

    @Test fun aDestroyedServiceReleasesEvenIfTheWorkerDoesNotStop() = test {
        val entered = CompletableDeferred<Unit>()
        val stuck = latch()
        val q = queue { _, _ ->
            entered.complete(Unit)
            stuck.await(60, TimeUnit.SECONDS)
        }
        val id = q.submit()
        entered.await()
        q.await(id, JobStatus.RUNNING)
        lock.assertHeld(1)
        onMain { adapter.destroyed(Unit) }
        q.await(id, JobStatus.PAUSED)
        assertEquals("The worker is still blocked", 1L, stuck.count)
        lock.assertReleased(1)
    }

    @Test fun aSilentWorkerReleasesAndItsNextCheckpointAcquiresAgain() = test {
        val stuck = latch()
        val finish = CompletableDeferred<Unit>()
        val q = queue(stallMillis = 300) { _, ctx ->
            stuck.await(60, TimeUnit.SECONDS)
            while (!finish.isCompleted) {
                ctx.checkpoint()
                delay(5)
            }
        }
        val id = q.submit()
        q.await(id, JobStatus.RUNNING)
        assertEquals(1, lock.acquired)
        lock.held.first { !it }
        assertEquals(1, lock.released)
        assertEquals("Only the lock is given up", JobStatus.RUNNING, q.jobs.value.single().status)
        stuck.countDown()
        lock.held.first { it }
        finish.complete(Unit)
        q.await(id, JobStatus.COMPLETED)
        // A slow test host can add another silent period, but never an unbalanced one.
        assertTrue(lock.acquired >= 2)
        lock.assertReleased(lock.acquired)
    }

    @Test fun aWorkerThatReachesCheckpointsKeepsTheLockBeyondTheStallTime() = test {
        val finish = CompletableDeferred<Unit>()
        val q = queue(stallMillis = 2_000) { _, ctx ->
            while (!finish.isCompleted) {
                ctx.checkpoint()
                delay(5)
            }
        }
        val id = q.submit()
        q.await(id, JobStatus.RUNNING)
        lock.assertHeld(1)
        assertEquals("Android itself ends a forgotten lock", 2_000L, lock.timeout)
        lock.extended.first { it >= 15 } // one extension each 200 ms
        lock.assertHeld(1)
        finish.complete(Unit)
        q.await(id, JobStatus.COMPLETED)
        lock.assertReleased(1)
    }
}
