// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.ops.TransferJob
import dev.muntedcrocodile.filexplorer.ops.TransferTestFs
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The progress a job shows, and the answer "for all conflicts in this job" after the app was restarted. */
class JobAnswerForAllTest {
    @get:Rule val temp = TemporaryFolder()
    private val owner = Executors.newSingleThreadExecutor()
    private val started = mutableListOf<Pair<JobQueue, CompletableDeferred<Unit>>>()

    @After fun stop() {
        runBlocking { withTimeout(30000) {
            for ((queue, ended) in started) {
                for (job in queue.jobs.value) queue.cancel(job.id).first { it != CancelStatus.CANCELLING }
                ended.complete(Unit)
            }
        } }
        owner.shutdown()
        assertTrue(owner.awaitTermination(30, TimeUnit.SECONDS))
    }

    private fun queue(folder: File = temp.root, journal: JobJournal = JobJournal(folder), run: suspend (JobContext, CompletableDeferred<Unit>) -> Unit): JobQueue {
        val ended = CompletableDeferred<Unit>()
        return queue(object : JobKind {
            override val kind = "test"
            override suspend fun run(spec: JSONObject, ctx: JobContext) = run(ctx, ended)
        }, folder, journal, ended)
    }

    private fun queue(kind: JobKind, folder: File = temp.root, journal: JobJournal = JobJournal(folder), ended: CompletableDeferred<Unit> = CompletableDeferred()): JobQueue {
        val foreground = object : JobForeground {
            override fun start(session: ForegroundSession) = session.promoted()
            override fun stop(session: ForegroundSession) = Unit
        }
        return JobQueue({ journal }, mapOf(kind.kind to kind), foreground, { error("No Android context") }, owner).also {
            it.start()
            started += it to ended
        }
    }

    private suspend fun JobQueue.submit() = submit("test", "Job", JSONObject())
    private suspend fun JobQueue.state(id: String, test: (JobSnapshot) -> Boolean) =
        jobs.first { list -> list.any { it.id == id && test(it) } }.single { it.id == id }
    /** The job after it has asked, ended or paused. */
    private suspend fun JobQueue.settled(id: String) =
        state(id) { it.status.finished || it.status == JobStatus.WAITING || it.status == JobStatus.PAUSED }
    private suspend fun JobContext.ask(name: String) =
        resolveConflict(Entry(Location.Local("/to/$name"), name, EntryType.FILE), name, null)
    private fun timed(block: suspend () -> Unit) = runBlocking { withTimeout(30000) { block() } }

    /** What the disk holds at this moment, as after a kill. */
    private fun killed(id: String): File =
        temp.newFolder().also { File(temp.root, "$id.json").copyTo(File(it, "$id.json")) }

    @Test fun progressKeepsUpWithTheResults() = timed {
        val worked = CompletableDeferred<Unit>()
        val q = queue { ctx, ended ->
            for (i in 0 until 3) {
                ctx.progress(i * 10L, 300, i, 300, "file$i")
                ctx.progress(i * 10L + 10, 300, i + 1, 300, "file$i")
                Thread.sleep(250)
                ctx.result(ItemResult("file$i", ItemOutcome.DONE))
            }
            worked.complete(Unit)
            ended.await()
        }
        val id = q.submit()
        worked.await()
        val shown = q.state(id) { it.results.size == 3 }
        assertEquals(3, shown.itemsDone)
        assertEquals(30L, shown.bytesDone)
        assertEquals(3, JobRecord.decode(File(temp.root, "$id.json")).snapshot.itemsDone)
    }

    @Test fun stateSavedForAnItemCarriesItsCount() = timed {
        val worked = CompletableDeferred<Unit>()
        val q = queue { ctx, ended ->
            ctx.progress(0, 30, 0, 3, "a")
            ctx.progress(10, 30, 1, 3, "a")
            ctx.saveState()
            worked.complete(Unit)
            ended.await()
        }
        val id = q.submit()
        worked.await()
        assertEquals(1, JobRecord.decode(File(temp.root, "$id.json")).snapshot.itemsDone)
    }

    @Test fun pauseCancelAndFailureKeepTheCount() = timed {
        for (end in listOf("pause", "cancel", "fail")) {
            val worked = CompletableDeferred<Unit>()
            val go = CompletableDeferred<Unit>()
            val q = queue { ctx, _ ->
                ctx.progress(0, 30, 0, 3, "a")
                ctx.progress(10, 30, 1, 3, "a")
                worked.complete(Unit)
                go.await()
                if (end == "fail") throw IOException("broken")
                ctx.checkpoint()
                go.await()
            }
            val id = q.submit()
            worked.await()
            if (end == "pause") q.pause(id)
            if (end == "cancel") q.cancel(id)
            if (end != "fail") q.state(id) { it.status == JobStatus.PAUSED || it.cancelling || it.status.finished }
            go.complete(Unit)
            val job = q.state(id) { it.itemsDone == 1 && (it.status == JobStatus.PAUSED || it.status.finished) }
            assertEquals(end, 1, JobRecord.decode(File(temp.root, "$id.json")).snapshot.itemsDone)
            assertEquals(end, 3, job.itemsTotal)
        }
    }

    @Test fun progressIsRightWhileAQuestionIsOpen() = timed {
        val q = queue { ctx, _ ->
            ctx.progress(0, 300, 0, 300, "file0")
            ctx.progress(50, 300, 5, 300, "file5")
            ctx.ask("file5")
        }
        val shown = q.settled(q.submit())
        assertEquals(JobStatus.WAITING, shown.status)
        assertEquals(5, shown.itemsDone)
        assertEquals("file5", shown.current)
    }

    /** Asks once, gets [answer] and waits, so that the test can look at the disk. */
    private suspend fun answered(answer: ConflictDecision): String {
        val worked = CompletableDeferred<Unit>()
        val q = queue { ctx, ended ->
            assertEquals(answer.choice, ctx.ask("first").choice)
            worked.complete(Unit)
            ended.await()
        }
        val id = q.submit()
        q.settled(id).question!!.answer.complete(answer)
        worked.await()
        return id
    }

    private fun asking(folder: File, answers: MutableList<ConflictChoice>) = queue(folder) { ctx, _ ->
        answers += ctx.ask("second").choice
        answers += ctx.ask("third").choice
    }

    @Test fun answerForAllHoldsAfterARestart() = timed {
        for (choice in listOf(ConflictChoice.REPLACE, ConflictChoice.SKIP, ConflictChoice.KEEP_BOTH)) {
            val id = answered(ConflictDecision(choice, applyToAll = true))
            val answers = Collections.synchronizedList(mutableListOf<ConflictChoice>())
            val restarted = asking(killed(id), answers)
            assertEquals(JobStatus.COMPLETED, restarted.settled(id).status)
            assertEquals(listOf(choice, choice), answers)
        }
    }

    @Test fun answerForAllHoldsOnlyForItsJob() = timed {
        val id = answered(ConflictDecision(ConflictChoice.REPLACE, applyToAll = true))
        val restarted = asking(killed(id), mutableListOf())
        assertEquals(JobStatus.WAITING, restarted.settled(restarted.submit()).status)
    }

    @Test fun answerForOneItemAsksAgainAfterARestart() = timed {
        val id = answered(ConflictDecision(ConflictChoice.REPLACE))
        assertEquals(JobStatus.WAITING, asking(killed(id), mutableListOf()).settled(id).status)
    }

    @Test fun killBeforeTheAnswerIsSavedAsksAgain() = timed {
        // Every length of the file from the open question to just before the answer is complete.
        val sizes = mutableListOf<Long>()
        val journal = object : JobJournal(temp.root) {
            override fun write(record: JobRecord) {
                super.write(record)
                sizes += File(temp.root, "${record.snapshot.id}.json").length()
            }
        }
        val worked = CompletableDeferred<Unit>()
        val q = queue(journal = journal) { ctx, ended -> ctx.ask("first"); worked.complete(Unit); ended.await() }
        val id = q.submit()
        val question = q.settled(id).question!!
        val asked = owner.submit<Long> { sizes.last() }.get()
        question.answer.complete(ConflictDecision(ConflictChoice.REPLACE, applyToAll = true))
        worked.await()
        val saved = owner.submit<Long> { sizes.first { it > asked } }.get()
        for (length in listOf(asked, asked + 1, (asked + saved) / 2, saved - 1)) {
            val folder = killed(id)
            java.io.RandomAccessFile(File(folder, "$id.json"), "rw").use { it.setLength(length) }
            val restarted = asking(folder, mutableListOf())
            var job = restarted.settled(id)
            if (length > asked) {
                // A torn record still needs the user's Resume, as before.
                assertEquals(JobStatus.PAUSED, job.status)
                restarted.resume(id)
                job = restarted.state(id) { it.status == JobStatus.WAITING || it.status.finished }
            }
            assertEquals("$length of $saved", JobStatus.WAITING, job.status)
        }
    }

    @Test fun answerThatCannotBeSavedIsNeverUsed() = timed {
        var refuse = false
        val journal = object : JobJournal(temp.root) {
            override fun write(record: JobRecord) {
                if (refuse) throw IOException("No space left")
                super.write(record)
            }
            override fun retire(id: String) { if (refuse) throw IOException("No space left") else super.retire(id) }
        }
        val answers = Collections.synchronizedList(mutableListOf<ConflictChoice>())
        val q = queue(journal = journal) { ctx, _ -> answers += ctx.ask("first").choice }
        val id = q.submit()
        val question = q.settled(id).question!!
        owner.submit { refuse = true }.get()
        question.answer.complete(ConflictDecision(ConflictChoice.REPLACE, applyToAll = true))
        assertEquals(JobStatus.FAILED, q.state(id) { it.status.finished }.status)
        assertEquals(emptyList<ConflictChoice>(), answers)
        assertEquals(JobStatus.WAITING, asking(killed(id), mutableListOf()).settled(id).status)
    }

    /** 1.0.1 has no such field. A value that can not be used counts as none, so the job asks. */
    @Test fun recordWithAnUnknownOrUnusableChoiceLoads() {
        for (value in listOf<Any>("REPLACE", "CANCEL", "LATER", 7)) {
            val id = java.util.UUID.randomUUID().toString()
            val file = File(temp.newFolder(), "$id.json")
            file.writeText(JobRecord(JobSnapshot(id, "test", "Job", JobStatus.WAITING, itemsDone = 4)).encode()
                .put("conflictChoice", value).toString())
            val job = JobRecord.decode(file).snapshot
            assertEquals(JobStatus.WAITING, job.status)
            assertEquals(4, job.itemsDone)
            assertNull(job.error)
            assertEquals(if (value == "REPLACE") ConflictChoice.REPLACE else null, job.conflictChoice)
        }
    }
    private fun path(name: String) = File(temp.root, name).toPath()

    /**
     * Copies three files over existing ones with the real job. The first question is answered while the job
     * is paused, then [between] runs, and the job goes on from what was saved. Returns it with its id.
     */
    private suspend fun restartedCopy(choice: ConflictDecision, between: (String) -> Unit): Pair<JobQueue, String> {
        FileSystems.register(TransferTestFs(temp.root.toPath()))
        for (name in listOf("a", "b", "c")) {
            path("from").toFile().mkdirs()
            path("to").toFile().mkdirs()
            path("from/$name").toFile().writeText("new $name")
            path("to/$name").toFile().writeText("old $name")
        }
        val spec = JSONObject().put("dest", Location.Local("${path("to")}").toJson()).put("move", false)
            .put("sources", JSONArray(listOf("a", "b", "c").map { Location.Local("${path("from/$it")}").toJson() }))
        val q = queue(TransferJob)
        val id = q.submit(TransferJob.kind, "Copy", spec)
        val question = q.settled(id).question!!
        q.pause(id)
        q.state(id) { it.status == JobStatus.PAUSED }
        question.answer.complete(choice)
        q.state(id) { it.question == null }
        val folder = killed(id)
        between(File(folder, "$id.json").path)
        val restarted = queue(TransferJob, folder)
        assertEquals(JobStatus.PAUSED, restarted.settled(id).status)
        restarted.resume(id)
        restarted.state(id) { it.status == JobStatus.WAITING || it.status.finished }
        return restarted to id
    }

    private fun contents() = listOf("a", "b", "c").map { path("to/$it").toFile().readText() }
    private val replaceAll = ConflictDecision(ConflictChoice.REPLACE, applyToAll = true)

    @Test fun fileChangedBeforeTheRestartIsAskedAboutAgain() = timed {
        val (q, id) = restartedCopy(replaceAll) { path("to/a").toFile().writeText("changed by another program") }
        val asked = q.state(id) { it.status == JobStatus.WAITING || it.status.finished }
        assertEquals(JobStatus.WAITING, asked.status)
        assertEquals("a", asked.question!!.existing.name)
        assertEquals(listOf("changed by another program", "old b", "old c"), contents())
        // An answer for this file alone. The rest keeps the one for all.
        asked.question!!.answer.complete(ConflictDecision(ConflictChoice.SKIP))
        assertEquals(JobStatus.COMPLETED, q.state(id) { it.status.finished || it.question.let { q -> q != null && q !== asked.question } }.status)
        assertEquals(listOf("changed by another program", "new b", "new c"), contents())
    }

    @Test fun unchangedFileIsNotAskedAboutAgain() = timed {
        val (q, id) = restartedCopy(replaceAll) {}
        assertEquals(JobStatus.COMPLETED, q.settled(id).status)
        assertEquals(listOf("new a", "new b", "new c"), contents())
    }

    @Test fun onlyTheFileOfTheQuestionIsCompared() = timed {
        val (q, id) = restartedCopy(replaceAll) { path("to/b").toFile().writeText("changed by another program") }
        assertEquals(JobStatus.COMPLETED, q.settled(id).status)
        assertEquals(listOf("new a", "new b", "new c"), contents())
    }

    /** As this branch first wrote it. The CRC of a frame would not match, so the record is one plain object. */
    @Test fun choiceWithoutTheVersionShownIsUsedAndADamagedOneIsNot() {
        val id = java.util.UUID.randomUUID().toString()
        for ((seen, choice) in listOf(null to ConflictChoice.REPLACE, "x" to null, 7 to null)) {
            val file = File(temp.newFolder(), "$id.json")
            file.writeText(JobRecord(JobSnapshot(id, "test", "Job", JobStatus.QUEUED)).encode()
                .put("conflictChoice", "REPLACE").put("conflictSeen", seen).toString())
            assertEquals(choice, JobRecord.decode(file).snapshot.conflictChoice)
        }
    }

    @Test fun whatIsSavedAboutTheFileHasAFixedLength() {
        val long = "x".repeat(100_000)
        fun seen(etag: String?, label: String = "server") = ConflictSeen.of(
            Entry(Location.Remote("id", "/$long", label), long, EntryType.FILE, 1, etag = etag), long,
            Entry(Location.Remote("id", "/from/$long", label), long, EntryType.FILE))
        assertEquals(65, seen(long).toString().length)
        assertEquals(seen(long), ConflictSeen.parse(seen(long).toString()))
        assertEquals(seen("a"), seen("a", label = "renamed"))
        assertEquals(seen("a").item, seen("b").item)
        assertTrue(seen("a").version != seen("b").version && seen(null).version != seen("").version)
    }
}
