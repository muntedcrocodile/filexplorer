// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.ops.PathAddressedFs
import dev.muntedcrocodile.filexplorer.ops.TransferJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** One Resume confirms every folder that a server can't confirm, but only if the user was shown them all. */
class FolderConfirmationTest {
    private val root = TestEnv.init()
    private val owner = Executors.newSingleThreadExecutor()
    private val foreground = object : JobForeground {
        override fun start(session: ForegroundSession) = session.promoted()
        override fun stop(session: ForegroundSession) {}
    }

    @After fun stop() {
        owner.shutdown()
        assertTrue(owner.awaitTermination(30, TimeUnit.SECONDS))
    }

    private fun queue(work: suspend (JobContext) -> Unit): JobQueue {
        val kind = object : JobKind {
            override val kind = "test"
            override suspend fun run(spec: JSONObject, ctx: JobContext) = work(ctx)
        }
        return JobQueue({ JobJournal(root.resolve("jobs").toFile()) }, mapOf(kind.kind to kind), foreground,
            { error("No Android context") }, owner).also { it.start() }
    }

    private suspend fun JobQueue.await(id: String, status: JobStatus, text: String? = null): JobSnapshot =
        jobs.first { list -> list.any { it.id == id && it.status == status && it.current == text } }.single { it.id == id }

    private fun given(state: JSONObject): List<String> =
        state.optJSONObject(RESUME_CONFIRMATION)?.optJSONArray("given")?.let { array -> List(array.length()) { array.getString(it) } }.orEmpty()

    @Test fun onlyAResumeThatShowedEveryFolderConfirmsThem() = runBlocking {
        withTimeout(30_000) {
            val keys = List(8) { "$it" }
            val names = keys.map { "folder $it" }
            val seen = Channel<List<String>>(Channel.UNLIMITED)
            val work = needing(keys, seen)
            val first = queue(work)
            val id = first.submit("test", "Job", JSONObject())
            assertEquals(emptyList<String>(), seen.receive())
            assertEquals(names, first.await(id, JobStatus.PAUSED, "run 1").foldersToCheck)
            // The list is still there after a restart.
            val q = queue(work)
            assertEquals(names, q.await(id, JobStatus.PAUSED, "run 1").foldersToCheck)
            // Without the list, or with another one, nothing is confirmed.
            for ((i, shown) in listOf(emptyList(), names.take(5), names.reversed()).withIndex()) {
                q.resume(id, shown)
                assertEquals("$shown", emptyList<String>(), seen.receive())
                assertEquals(names, q.await(id, JobStatus.PAUSED, "run ${i + 2}").foldersToCheck)
            }
            q.resume(id, names)
            assertEquals(keys, seen.receive())
            assertEquals(emptyList<String>(), q.await(id, JobStatus.COMPLETED).foldersToCheck)
        }
    }

    private var runs = 0

    /** Pauses until every folder in [keys] is confirmed. Sends what each run was given to [seen]. */
    private fun needing(keys: List<String>, seen: Channel<List<String>>): suspend (JobContext) -> Unit = { ctx ->
        val confirmed = given(ctx.state)
        runs++
        seen.send(confirmed)
        if (confirmed != keys) throw FsException(FsError.INVALID, "run $runs",
            ConfirmableCheckpoint("run $runs", requested = keys, given = confirmed, names = keys.map { "folder $it" }))
        ctx.state.remove(RESUME_CONFIRMATION)
        ctx.saveState(listOf(RESUME_CONFIRMATION))
    }

    private fun paused(edit: (JSONObject) -> Unit = {}): String {
        val request = JSONObject().put("requested", JSONArray(listOf("0"))).put("given", JSONArray())
            .put("names", JSONArray(listOf("folder 0"))).also(edit)
        val record = JobRecord(JobSnapshot(UUID.randomUUID().toString(), "test", "Job", JobStatus.PAUSED, current = "check"), JSONObject(),
            JSONObject().put(RESUME_CONFIRMATION, request))
        JobJournal(root.resolve("jobs").toFile()).write(record)
        return record.snapshot.id
    }

    @Test fun aSingleFolderIsNotConfirmedWithoutTheListEither() = runBlocking {
        withTimeout(30_000) {
            val seen = Channel<List<String>>(Channel.UNLIMITED)
            val id = paused()
            val q = queue(needing(listOf("0"), seen))
            q.resume(id)
            assertEquals(emptyList<String>(), seen.receive())
            assertEquals(listOf("folder 0"), q.await(id, JobStatus.PAUSED, "run 1").foldersToCheck)
            q.resume(id, listOf("folder 0"))
            assertEquals(listOf("0"), seen.receive())
            q.await(id, JobStatus.COMPLETED)
            Unit
        }
    }

    @Test fun aRequestWithoutNamesPausesOnceMoreAndThenHasTheList() = runBlocking {
        withTimeout(30_000) {
            val seen = Channel<List<String>>(Channel.UNLIMITED)
            val id = paused { it.remove("names") }
            val q = queue(needing(listOf("0"), seen))
            assertEquals(emptyList<String>(), q.await(id, JobStatus.PAUSED, "check").foldersToCheck)
            q.resume(id)
            assertEquals(emptyList<String>(), seen.receive())
            assertEquals(listOf("folder 0"), q.await(id, JobStatus.PAUSED, "run 1").foldersToCheck)
            Unit
        }
    }

    @Test fun theListIsThereWhenTheJobSaysSomethingElseAfterARestart() = runBlocking {
        withTimeout(30_000) {
            val seen = Channel<List<String>>(Channel.UNLIMITED)
            val id = paused()
            root.resolve("jobs/$id.json").toFile().appendText("torn")
            val q = queue(needing(listOf("0"), seen))
            val job = q.jobs.first { it.isNotEmpty() }.single()
            assertTrue(job.current, job.current!!.startsWith("Recovery uncertain."))
            assertEquals(listOf("folder 0"), job.foldersToCheck)
            q.resume(id)
            assertEquals(emptyList<String>(), seen.receive())
            assertEquals(listOf("folder 0"), q.await(id, JobStatus.PAUSED, "run 1").foldersToCheck)
        }
    }

    @Test fun aCopyWithManyFoldersListsThemAllAndGoesOnAfterOneConfirmation() {
        val dav = PathAddressedFs().also { FileSystems.register(it) }
        val source = Files.createDirectory(root.resolve("source"))
        val dest = Files.createDirectory(root.resolve("dest"))
        for (i in 1..9) Files.writeString(Files.createDirectory(source.resolve("sub$i")).resolve("file"), "text $i")
        val spec = JSONObject().put("sources", JSONArray().put(source.loc().toJson()))
            .put("dest", dav.at(dest).toJson()).put("move", false)
        // The app stops when seven files are there. Their folders still wait for the end of the job.
        val worker = FakeJobContext()
        val stopped = object : JobContext by worker {
            override fun commit(result: ItemResult, vararg paths: List<String>) {
                worker.result(result)
                if (worker.results.count { it.name.endsWith("file") } == 7) throw CancellationException()
            }
        }
        assertThrows(CancellationException::class.java) { runBlocking { TransferJob.run(spec, stopped) } }
        val next = FakeJobContext(recovered = true, state = JSONObject(worker.state.toString())) { _, _ -> error("Repeated conflict") }
        next.results.addAll(worker.results)

        val failure = assertThrows(FsException::class.java) { runBlocking { TransferJob.run(spec, next) } }
        val pause = failure.cause as ConfirmableCheckpoint
        assertTrue("${pause.names}", pause.names.size > 5)
        assertEquals(pause.requested.size, pause.names.size)
        assertEquals("${pause.names.size} folders can't be confirmed on this server. Resume first shows them all.", pause.prompt)
        // Each name is the path of the folder that its key stands for.
        val plan = next.state.getJSONArray("plan")
        for ((key, name) in pause.requested.zip(pause.names))
            assertEquals(name.substringAfterLast('/'), plan.getJSONObject(key.toInt()).getString("name"))

        next.state.put(RESUME_CONFIRMATION, JSONObject().put("given", JSONArray(pause.requested)))
        runBlocking { TransferJob.run(spec, next) }
        assertFalse(next.state.has(RESUME_CONFIRMATION))
        for (i in 1..9) assertEquals("text $i", Files.readString(dest.resolve("source/sub$i/file")))
        assertTrue(next.results.none { it.outcome == ItemOutcome.FAILED })
    }
}
