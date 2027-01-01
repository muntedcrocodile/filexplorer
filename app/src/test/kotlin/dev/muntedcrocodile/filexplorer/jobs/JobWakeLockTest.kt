// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
import dev.muntedcrocodile.filexplorer.archive.ArchiveBudget
import dev.muntedcrocodile.filexplorer.archive.ArchiveFormat
import dev.muntedcrocodile.filexplorer.archive.CreateJob
import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.Failure
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.LocalMoveOps
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.Reservation
import dev.muntedcrocodile.filexplorer.fs.RollbackMetadata
import dev.muntedcrocodile.filexplorer.fs.installExclusive
import dev.muntedcrocodile.filexplorer.fs.publishDocument
import dev.muntedcrocodile.filexplorer.ops.TransferTestFs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.schmizz.sshj.transport.TransportException
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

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

    private fun failsWith(text: String, failure: Throwable) = test {
        val q = queue { _, _ -> throw failure }
        val id = q.submit()
        q.await(id, JobStatus.FAILED)
        assertEquals(text, q.jobs.value.single { it.id == id }.error)
    }

    @Test fun aJobThatLosesItsServerFailsInPlainWords() = failsWith(
        "The connection to the server was lost. Check your network, then start again.",
        TransportException("Broken transport; encountered EOF"))
    /** A failed job has no Retry, so it doesn't say "Retry" as the text elsewhere does. */
    @Test fun aJobWhoseServerIsSilentSaysToStartAgain() = failsWith(
        "The server did not answer in time. Check that it is running, then start again.",
        FsException(Failure.TIMEOUT, "nas", null, "nas"))
    @Test fun aJobKeepsTheTextOfAnotherFailure() = failsWith("Read failed", FsException(FsError.IO, "Read failed"))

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

    /** A job that waits for a server keeps neither the lock nor a slot, but the service stays. */
    @Test fun aRestingJobReleasesAndLetsOthersRun() = test {
        val rested = CompletableDeferred<Unit>()
        val q = queue { spec, ctx ->
            if (spec.getInt("n") > 0) return@queue
            ctx.rest(1_000)
            rested.complete(Unit)
        }
        val waiting = List(2) { q.submit() } // as many as there are slots
        waiting.forEach { q.await(it, JobStatus.RUNNING) }
        lock.held.first { !it }
        q.await(q.submit(1), JobStatus.COMPLETED)
        assertFalse("The other job did not wait for them", rested.isCompleted)
        assertEquals("The service stopped", 0, teardowns.get())
        waiting.forEach { q.await(it, JobStatus.COMPLETED) }
        lock.held.first { !it }
        assertEquals(lock.acquired, lock.released)
    }

    @Test fun cancelEndsARestAtOnceAndNothingRunsAfterIt() = test {
        var after = false
        val q = queue { _, ctx ->
            ctx.rest(50_000)
            after = true
        }
        val id = q.submit()
        q.await(id, JobStatus.RUNNING)
        lock.held.first { !it }
        q.cancel(id)
        q.await(id, JobStatus.CANCELLED).also { assertFalse(after) }
        lock.held.first { !it }
        delay(50)
        assertFalse(after)
        assertEquals(lock.acquired, lock.released)
    }

    @Test fun aJobPausedWhileItRestsWaitsForResume() = test {
        var after = false
        val q = queue { _, ctx ->
            ctx.rest(200)
            after = true
        }
        val id = q.submit()
        q.await(id, JobStatus.RUNNING)
        lock.held.first { !it }
        q.pause(id)
        q.await(id, JobStatus.PAUSED)
        delay(500)
        assertFalse(after)
        assertFalse(lock.held.value)
        q.resume(id)
        q.await(id, JobStatus.COMPLETED)
        assertTrue(after)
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
        lock.held.first { !it }
        assertEquals("The worker is still blocked", 1L, stuck.count)
        assertTrue(q.jobs.value.single().cancelling)
        lock.assertReleased(1)
    }

    @Test fun oneJobEndingKeepsTheLockForTheOthers() = test {
        val gates = List(3) { CompletableDeferred<Unit>() }
        val q = queue { spec, _ -> gates[spec.getInt("n")].await() }
        val ids = List(3) { q.submit(it) }
        q.await(ids[0], JobStatus.RUNNING)
        q.await(ids[1], JobStatus.RUNNING)
        q.await(ids[2], JobStatus.QUEUED) // It shows up just after submit returns.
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
        val q = queue(stallMillis = STALL) { _, ctx ->
            while (!finish.isCompleted) {
                ctx.checkpoint()
                delay(5)
            }
        }
        val id = q.submit()
        q.await(id, JobStatus.RUNNING)
        lock.assertHeld(1)
        assertEquals("Android itself ends a forgotten lock", STALL, lock.timeout)
        outlastStall()
        finish.complete(Unit)
        q.await(id, JobStatus.COMPLETED)
        lock.assertReleased(1)
    }

    /** Waits until the lock is lost or was extended for longer than [STALL]. */
    private suspend fun outlastStall() {
        val from = lock.extended.value
        combine(lock.held, lock.extended) { held, now -> !held || now >= from + 13 }.first { it }
        lock.assertHeld(1)
    }

    /** Part of a step that reads a stream byte by byte until the test has seen enough. */
    private inner class SlowPart {
        val reached = CompletableDeferred<Unit>()
        val hurry = latch()
        fun slow(input: InputStream): InputStream = object : FilterInputStream(input) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                reached.complete(Unit)
                val slow = hurry.count > 0
                if (slow) Thread.sleep(5)
                return super.read(b, off, if (slow) minOf(len, 1) else len)
            }
        }
    }

    private val content = Random(1).nextBytes(100_000)

    /** Runs [step] as a job. It reaches no checkpoint while its [parts] each outlast [STALL]. */
    private fun keepsTheLock(vararg parts: SlowPart, step: suspend (JobContext) -> Unit) = test {
        val q = queue(stallMillis = STALL) { _, ctx -> step(ctx) }
        val id = q.submit()
        for (part in parts) {
            part.reached.await()
            outlastStall()
            part.hurry.countDown()
        }
        q.await(id, JobStatus.COMPLETED)
        lock.assertReleased(1)
    }

    /** Shared storage refuses an exclusive rename and links, so publishing copies the file again (ADR-0013). */
    @Test fun aLongLocalPublishKeepsTheLock() {
        val dir = temp.newFolder().toPath()
        val stage = Files.write(dir.resolve(".fx-stage-1"), content)
        val target = dir.resolve("movie.mkv")
        val copy = SlowPart()
        val readBack = SlowPart()
        val ops = object : LocalMoveOps {
            override fun stat(name: String) = JavaIoFileSystem.stat(Location.Local(name))
            override fun noReplace(from: String, to: String) = 38 // ENOSYS
            override fun link(from: String, to: String) = 1 // EPERM
            override fun names(dir: String): Set<String> = error("Unexpected listing")
            override fun ignoresCase(dir: String) = false
            override fun fail(path: String, code: Int): Nothing = throw FsException(FsError.IO, "$path: $code")
            override fun reserve(name: String, directory: Boolean): Reservation = error("Unexpected reservation")
            override fun writeExclusive(name: String, restore: RollbackMetadata?, write: (Reservation, OutputStream) -> Unit) {
                val created = stat(Files.createFile(Path.of(name)).toString())
                Files.newOutputStream(Path.of(name)).use { write(Reservation(created.device!!, created.inode!!, false), it) }
            }
            override fun open(name: String, expected: Entry?): InputStream =
                (if (name == stage.toString()) copy else readBack).slow(Files.newInputStream(Path.of(name)))
            override fun rename(from: String, to: String): Unit = error("Unexpected rename")
            override fun unlink(name: String, directory: Boolean) = Files.delete(Path.of(name))
        }
        keepsTheLock(copy, readBack) { ops.installExclusive(ops.stat(stage.toString()), target.toString()) }
        assertTrue(content.contentEquals(Files.readAllBytes(target)))
        assertFalse(Files.exists(stage))
    }

    /** As an archive publishes to a picked folder, with the default check that looks only for Cancel. */
    @Test fun aLongDocumentPublishKeepsTheLock() {
        val folder = Location.Document("content://test/tree/wake", "folder")
        val stage = folder.copy(documentId = "folder/.fxpart-1")
        val target = folder.copy(documentId = "folder/photos.zip")
        val documents = mutableMapOf<Location, ByteArray>(stage to content)
        val copy = SlowPart()
        val readBack = SlowPart()
        val fs = object : FileSystem by JavaIoFileSystem {
            override fun stat(location: Location): Entry =
                documents[location]?.let {
                    Entry(location, location.name, EntryType.FILE, it.size.toLong(), synthetic = setOf("deletable"))
                } ?: throw FsException(FsError.NOT_FOUND, "missing")
            override fun child(dir: Location, name: String): Location = folder.copy(documentId = "folder/$name").also { stat(it) }
            override fun capabilities(location: Location) = Capabilities(write = true, publishNoReplace = true, publishByCopy = true)
            override fun createFile(dir: Location, name: String): Location =
                folder.copy(documentId = "folder/$name").also { documents[it] = byteArrayOf() }
            override fun openInput(location: Location, offset: Long): InputStream =
                (if (location == stage) copy else readBack).slow(documents.getValue(location).inputStream())
            override fun openOutput(location: Location): OutputStream = object : ByteArrayOutputStream() {
                override fun close() { documents[location] = toByteArray() }
            }
            override fun delete(location: Location) { documents.remove(location) }
        }
        keepsTheLock(copy, readBack) { fs.publishDocument(folder, stage, "photos.zip") }
        assertEquals(setOf<Location>(target), documents.keys.toSet())
        assertTrue(content.contentEquals(documents.getValue(target)))
    }

    @Test fun aLongArchiveReadBackKeepsTheLock() {
        val root = temp.newFolder().toPath()
        val source = Files.write(root.resolve("photo.raw"), content)
        val out = Files.createDirectory(root.resolve("out"))
        val readBack = SlowPart()
        FileSystems.register(object : TransferTestFs(root) {
            // The final name is read only after the archive was published there.
            override fun openInput(location: Location, offset: Long): InputStream {
                val input = super.openInput(location, offset)
                return if (location.name == "photos.zip") readBack.slow(input) else input
            }
        })
        val spec = CreateJob.spec(listOf(source.loc()), out.loc(), "photos.zip", ArchiveFormat.ZIP, null)
        keepsTheLock(readBack) { ctx -> CreateJob.run(spec, ctx) }
        assertTrue(Files.exists(out.resolve("photos.zip")))
    }

    /** Skipping or indexing a large member decodes all of it before the job sees the next one. */
    @Test fun aLongArchiveSkipKeepsTheLock() {
        val member = SlowPart()
        keepsTheLock(member) {
            val decoded = ArchiveBudget().stream(member.slow(content.inputStream()))
            val buffer = ByteArray(8192)
            while (decoded.read(buffer) >= 0) { }
        }
    }

    private companion object {
        const val STALL = 3_000L
    }
}
