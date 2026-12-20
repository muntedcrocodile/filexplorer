// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.JobJournal
import dev.muntedcrocodile.filexplorer.jobs.JobRecord
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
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

class OperationJournalTest {
    private val root = TestEnv.init()
    private val journal = JobJournal(root.resolve("jobs").toFile())
    private val fs = TransferTestFs(root)
    private val source = Files.createDirectory(root.resolve("source"))
    private val file = Files.writeString(source.resolve("file"), "verified")
    private val dest = Files.createDirectory(root.resolve("dest"))
    init { FileSystems.register(fs) }

    @After fun cleanup() { root.toFile().deleteRecursively() }

    /** Exercise real scoped diffs and disk replay. A JSON snapshot of worker state can hide missing paths. */
    private fun interrupt(kind: String, spec: JSONObject, execute: suspend (JobContext) -> Unit): FakeJobContext {
        val record = JobRecord(JobSnapshot(UUID.randomUUID().toString(), kind, "Test", JobStatus.RUNNING), spec)
        journal.write(record)
        val first = object : JobContext by FakeJobContext() {
            override fun saveState() {
                record.stageState(state)
                journal.write(record)
            }
            override fun saveState(vararg paths: List<String>) {
                record.stageState(state, paths)
                journal.write(record)
            }
            override fun commit(result: ItemResult, vararg paths: List<String>) {
                record.stageState(state, paths)
                record.append(result)
                journal.write(record)
                throw CancellationException()
            }
        }
        assertThrows(CancellationException::class.java) { runBlocking { execute(first) } }
        val loaded = journal.load().single()
        assertEquals(JSONObject(first.state.toString()).toString(), loaded.state.toString())
        return FakeJobContext(recovered = true, state = loaded.state) { _, _ -> error("Repeated conflict") }
            .also { it.results.addAll(loaded.snapshot.results) }
    }

    @Test fun transferResumesAfterFileCommitWithDestinationAndPlanIntact() {
        val spec = JSONObject().put("sources", JSONArray().put(source.loc().toJson()))
            .put("dest", dest.loc().toJson()).put("move", true)
        val next = interrupt(TransferJob.kind, spec) { TransferJob.run(spec, it) }
        assertTrue(Files.exists(file))
        runBlocking { TransferJob.run(spec, next) }
        assertFalse(Files.exists(source))
        assertEquals("verified", Files.readString(dest.resolve("source/file")))
    }

    @Test fun deleteClearsPendingIntentAndKeepsRecreatedFile() {
        val spec = runBlocking { Operations.prepareDelete(listOf(fs.stat(source.loc()))) }
        val next = interrupt(DeleteJob.kind, spec) { DeleteJob.run(spec, it) }
        assertFalse(next.state.has("deleting"))
        Files.writeString(file, "new")
        runBlocking { DeleteJob.run(spec, next) }
        assertEquals("new", Files.readString(file))
    }
}
