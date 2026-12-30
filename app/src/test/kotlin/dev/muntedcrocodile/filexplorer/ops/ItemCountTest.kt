// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.ArchiveFormat
import dev.muntedcrocodile.filexplorer.archive.CreateJob
import dev.muntedcrocodile.filexplorer.archive.ExtractJob
import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.JobKind
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The count a job reports equals its finished items at each save, at each question and after a restart. */
class ItemCountTest {
    private val root: Path = TestEnv.init()
    private var made = 0

    @After fun cleanup() { root.toFile().deleteRecursively() }

    /** Notes the count at each save and question, and can stop at one save as a kill would. */
    private class Counting(val base: FakeJobContext, val stopAt: Int = Int.MAX_VALUE) : JobContext by base {
        val shown = ArrayList<Int>()
        val questions = ArrayList<Int>()
        val results = ArrayList<Int>()
        var saves = 0
        var stopped: JSONObject? = null

        override fun progress(bytesDone: Long, bytesTotal: Long?, itemsDone: Int, itemsTotal: Int?, current: String?) { shown += itemsDone }
        private fun saved() {
            if (stopped != null) throw CancellationException()
            if (++saves == stopAt) {
                stopped = JSONObject(state.toString())
                throw CancellationException()
            }
        }
        override fun result(item: ItemResult) { base.result(item); results += shown.lastOrNull() ?: 0; saved() }
        override fun commit(result: ItemResult) = result(result)
        override fun commit(result: ItemResult, vararg paths: List<String>) = result(result)
        override fun saveState() = saved()
        override fun saveState(vararg paths: List<String>) = saved()
        override suspend fun resolveConflict(existing: Entry, incomingName: String, incoming: Entry?): ConflictDecision {
            questions += shown.lastOrNull() ?: 0
            return base.resolveConflict(existing, incomingName, incoming)
        }
    }

    private fun folders(): Pair<Path, Path> {
        val base = Files.createDirectory(root.resolve("case${made++}"))
        val from = Files.createDirectory(base.resolve("from"))
        val to = Files.createDirectory(base.resolve("to"))
        for (name in listOf("a", "b", "c")) {
            Files.writeString(from.resolve(name), "new $name")
            Files.writeString(to.resolve(name), "old")
        }
        return from to to
    }

    private fun Path.inputs() = listOf("a", "b", "c").map { resolve(it).loc() }

    private fun run(kind: JobKind, spec: JSONObject, choice: ConflictChoice, stopAt: Int = Int.MAX_VALUE, after: Counting? = null) =
        Counting(FakeJobContext(recovered = after != null, state = JSONObject(after?.stopped?.toString() ?: "{}")) { _, _ -> ConflictDecision(choice) }
            .also { next -> after?.let { next.results.addAll(it.base.results) } }, stopAt).also { counting ->
            val failure = runCatching { runBlocking { kind.run(spec, counting) } }.exceptionOrNull()
            // A stopped job may refuse to go on by itself. The count it showed until then still has to be right.
            if (stopAt == Int.MAX_VALUE && after == null) failure?.let { throw it }
        }

    /** Stops at every save in turn. The restarted job begins with the count that was saved. */
    private fun restarts(kind: JobKind, choice: ConflictChoice, spec: () -> JSONObject) {
        val saves = run(kind, spec(), choice).saves
        assertTrue("$saves", saves > 3)
        var checked = 0
        for (stop in 1..saves) {
            val job = spec()
            val first = run(kind, job, choice, stop)
            if (first.stopped == null) continue
            val next = run(kind, job, choice, after = first)
            val begin = next.shown.firstOrNull() ?: continue
            // Extract stopped while it published a file. The restart finds that file finished before it reports anything.
            val confirmed = if (first.stopped!!.has("pending") && begin > (first.shown.lastOrNull() ?: 0)) 1 else 0
            assertEquals("save $stop of $saves: ${first.shown} then ${next.shown}", (first.shown.lastOrNull() ?: 0) + confirmed, begin)
            checked++
        }
        assertTrue("$checked of $saves", checked > 2)
    }

    private fun transfer(vararg from: Path, to: Path, move: Boolean) = JSONObject().put("dest", to.loc().toJson())
        .put("sources", JSONArray(from.map { it.loc().toJson() })).put("move", move)

    private fun each(kind: JobKind, spec: JSONObject, choice: ConflictChoice, asks: Boolean = true): Counting {
        val job = run(kind, spec, choice)
        if (asks) assertEquals(listOf(0, 1, 2), job.questions)
        assertEquals(3, job.shown.last())
        return job
    }

    @Test fun copyAndMove() {
        FileSystems.register(TransferTestFs(root))
        for (move in listOf(false, true)) for (choice in listOf(ConflictChoice.REPLACE, ConflictChoice.SKIP, ConflictChoice.KEEP_BOTH)) {
            fun spec() = folders().let { (from, to) -> transfer(*listOf("a", "b", "c").map(from::resolve).toTypedArray(), to = to, move = move) }
            assertEquals(listOf(1, 2, 3), each(TransferJob, spec(), choice).results)
            restarts(TransferJob, choice, ::spec)
        }
    }

    @Test fun copyAndMoveOfAFolder() {
        FileSystems.register(TransferTestFs(root))
        for (move in listOf(false, true)) restarts(TransferJob, ConflictChoice.REPLACE) {
            folders().let { (from, to) ->
                Files.createDirectory(from.resolve("inner"))
                Files.writeString(from.resolve("inner/d"), "d")
                transfer(from, to = to, move = move)
            }
        }
    }

    @Test fun deletion() {
        FileSystems.register(TransferTestFs(root))
        fun spec() = folders().let { (from, _) ->
            runBlocking { Operations.prepareDelete(from.inputs().map { JavaIoFileSystem.stat(it) }) }
        }
        assertEquals(listOf(1, 2, 3), each(DeleteJob, spec(), ConflictChoice.SKIP, asks = false).results)
        restarts(DeleteJob, ConflictChoice.SKIP, ::spec)
    }

    @Test fun checksums() {
        fun spec() = folders().let { (from, _) ->
            JSONObject().put("algorithm", "SHA-256").put("targets", JSONArray(from.inputs().map { it.toJson() }))
        }
        assertEquals(listOf(1, 2, 3), each(ChecksumJob, spec(), ConflictChoice.SKIP, asks = false).results)
    }

    @Test fun extraction() {
        fun spec() = folders().let { (from, to) ->
            runBlocking { CreateJob.run(CreateJob.spec(from.inputs(), from.loc(), "all.zip", ArchiveFormat.ZIP, null), FakeJobContext()) }
            ExtractJob.spec(from.resolve("all.zip").loc(), null, to.loc(), null, null)
        }
        for (choice in listOf(ConflictChoice.REPLACE, ConflictChoice.SKIP, ConflictChoice.KEEP_BOTH)) {
            val job = each(ExtractJob, spec(), choice)
            if (choice == ConflictChoice.SKIP) assertEquals(listOf(1, 2, 3, 3), job.results)
            restarts(ExtractJob, choice, ::spec)
        }
    }

    @Test fun compressionAsksBeforeItCountsAnything() {
        val (from, to) = folders()
        val job = run(CreateJob, CreateJob.spec(from.inputs(), to.loc(), "a", ArchiveFormat.ZIP, null), ConflictChoice.REPLACE)
        assertEquals(listOf(0), job.questions)
        assertEquals(3, job.shown.last())
    }
}
