// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobContext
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
import java.nio.file.attribute.FileTime

class TransferRecoveryTest {
    private val root = TestEnv.init()
    private val source = Files.createDirectory(root.resolve("source"))
    private val dest = Files.createDirectory(root.resolve("dest"))

    @After fun cleanUp() { root.toFile().deleteRecursively() }

    private fun move(vararg names: String) = JSONObject()
        .put("sources", JSONArray(names.map { source.resolve(it).loc().toJson() }))
        .put("dest", dest.loc().toJson()).put("move", true).put("verify", true)

    private data class Snapshot(val state: JSONObject, val results: List<ItemResult> = emptyList())

    private fun interruptAfter(spec: JSONObject, ctx: JobContext, checkpoints: Int, atResult: Boolean = false): Snapshot {
        lateinit var snapshot: Snapshot
        val interrupted = object : JobContext by ctx {
            var saves = 0
            private fun persist() {
                snapshot = Snapshot(JSONObject(state.toString()), previousResults.toList())
                if (++saves == checkpoints) throw CancellationException("Interrupted before source deletion")
            }
            override fun result(item: ItemResult) {
                ctx.result(item)
                if (atResult) persist()
            }
            override fun saveState() {
                if (!atResult) persist()
            }
        }
        assertThrows(CancellationException::class.java) { runBlocking { TransferJob.run(spec, interrupted) } }
        assertEquals(checkpoints, interrupted.saves)
        return snapshot
    }

    private fun resume(spec: JSONObject, snapshot: Snapshot) = runBlocking {
        val recovered = FakeJobContext(recovered = true, state = JSONObject(snapshot.state.toString())) { _, name ->
            error("Unexpected repeat conflict for $name")
        }
        recovered.results.addAll(snapshot.results)
        TransferJob.run(spec, recovered)
        recovered.results
    }

    @Test fun onlySuccessfulCopiesAreDeletedAfterInterruption() {
        Files.writeString(source.resolve("copied"), "payload")
        Files.writeString(source.resolve("skipped"), "original")
        Files.writeString(dest.resolve("skipped"), "keep")
        Files.writeString(source.resolve("failed"), "blocked")
        Files.createDirectory(dest.resolve("failed")) // Cannot replace a directory with a file.
        val spec = move("copied", "skipped", "failed")
        val first = FakeJobContext { _, name ->
            ConflictDecision(if (name == "skipped") ConflictChoice.SKIP else ConflictChoice.REPLACE)
        }
        val saved = interruptAfter(spec, first, 3)
        assertEquals(listOf(ItemOutcome.DONE, ItemOutcome.SKIPPED, ItemOutcome.FAILED), saved.results.map { it.outcome })
        assertTrue(Files.exists(source.resolve("copied")))

        resume(spec, saved)
        assertFalse(Files.exists(source.resolve("copied")))
        assertEquals("payload", Files.readString(dest.resolve("copied")))
        assertEquals("original", Files.readString(source.resolve("skipped")))
        assertEquals("keep", Files.readString(dest.resolve("skipped")))
        assertEquals("blocked", Files.readString(source.resolve("failed")))
        assertTrue(Files.isDirectory(dest.resolve("failed")))
    }

    @Test fun changedSourcesAndSkippedSubtreesStayUntouchedOnResume() {
        val changed = Files.writeString(source.resolve("changed"), "payload")
        Files.createDirectory(source.resolve("folder"))
        Files.writeString(source.resolve("folder/child"), "private")
        Files.createDirectory(dest.resolve("folder"))
        val spec = move("folder", "changed")
        val first = object : JobContext by FakeJobContext(onConflict = { _, _ -> ConflictDecision(ConflictChoice.SKIP) }) {
            override fun progress(bytesDone: Long, bytesTotal: Long?, itemsDone: Int, itemsTotal: Int?, current: String?) {
                if (current == "changed" && bytesDone > 0) Files.setLastModifiedTime(changed, FileTime.fromMillis(1000))
            }
        }
        val saved = interruptAfter(spec, first, 2)
        assertEquals("CHANGED", saved.state.getJSONObject("outcomes").getString("changed"))

        resume(spec, saved)
        assertEquals("payload", Files.readString(changed))
        assertEquals("private", Files.readString(source.resolve("folder/child")))
        assertFalse(Files.exists(dest.resolve("folder/child")))
    }

    @Test fun legacyCheckpointsPreserveBothSidesAndRespectSkippedFolders() {
        Files.writeString(source.resolve("file"), "original")
        Files.writeString(dest.resolve("file"), "keep")
        Files.createDirectory(source.resolve("folder"))
        Files.writeString(source.resolve("folder/child"), "private")
        Files.createDirectory(dest.resolve("folder"))
        Files.writeString(source.resolve("pending"), "remaining")
        val legacy = JSONObject().put("done", JSONArray(listOf("file", "folder")))

        val skipped = ItemResult("folder", ItemOutcome.SKIPPED)
        val results = resume(move("file", "folder", "pending"), Snapshot(legacy, listOf(skipped)))
        assertEquals(listOf(ItemOutcome.SKIPPED, ItemOutcome.DONE), results.map { it.outcome })
        assertEquals("original", Files.readString(source.resolve("file")))
        assertEquals("keep", Files.readString(dest.resolve("file")))
        assertEquals("private", Files.readString(source.resolve("folder/child")))
        assertFalse(Files.exists(dest.resolve("folder/child")))
        assertEquals("remaining", Files.readString(dest.resolve("pending")))
        assertFalse(Files.exists(source.resolve("pending")))
    }

    @Test fun legacyCopyRestoresFolderForPendingChildren() {
        Files.createDirectory(source.resolve("Photos"))
        Files.writeString(source.resolve("Photos/new"), "pending")
        Files.createDirectory(dest.resolve("Photos"))
        val legacy = JSONObject().put("done", JSONArray(listOf("Photos")))

        val results = resume(move("Photos").put("move", false), Snapshot(legacy))
        assertEquals(ItemOutcome.DONE, results.single().outcome)
        assertEquals("pending", Files.readString(dest.resolve("Photos/new")))
        assertEquals("pending", Files.readString(source.resolve("Photos/new")))
    }

    @Test fun legacyMoveRestoresRenamedFolderAndPreservesCompletedChildren() {
        Files.createDirectory(source.resolve("Photos"))
        Files.writeString(source.resolve("Photos/old"), "original")
        Files.writeString(source.resolve("Photos/new"), "pending")
        Files.createDirectory(dest.resolve("Photos"))
        Files.createDirectory(dest.resolve("Photos (1)"))
        Files.writeString(dest.resolve("Photos (1)/old"), "keep")
        val legacy = JSONObject().put("done", JSONArray(listOf("Photos", "Photos/old")))
            .put("renamed", JSONObject().put("Photos", "Photos (1)"))

        val results = resume(move("Photos"), Snapshot(legacy))
        assertEquals(ItemOutcome.DONE, results.single().outcome)
        assertEquals("pending", Files.readString(dest.resolve("Photos (1)/new")))
        assertFalse(Files.exists(dest.resolve("Photos/new")))
        assertFalse(Files.exists(source.resolve("Photos/new")))
        assertEquals("original", Files.readString(source.resolve("Photos/old")))
        assertEquals("keep", Files.readString(dest.resolve("Photos (1)/old")))
    }

    @Test fun missingLegacyDestinationReportsOneFailureAndKeepsSubtree() {
        Files.createDirectory(source.resolve("Photos"))
        Files.writeString(source.resolve("Photos/new"), "pending")
        Files.createDirectory(dest.resolve("Photos"))
        val legacy = JSONObject().put("done", JSONArray(listOf("Photos")))
            .put("renamed", JSONObject().put("Photos", "Photos (1)"))

        val results = resume(move("Photos"), Snapshot(legacy))
        assertEquals("Photos", results.single().name)
        assertEquals(ItemOutcome.FAILED, results.single().outcome)
        Files.createDirectory(dest.resolve("Photos (1)"))
        assertEquals(results, resume(move("Photos"), Snapshot(legacy, results)))
        assertEquals("pending", Files.readString(source.resolve("Photos/new")))
        assertFalse(Files.exists(dest.resolve("Photos/new")))
        assertFalse(Files.exists(dest.resolve("Photos (1)/new")))
    }

    @Test fun failureResultIsPersistedBeforeOutcome() {
        Files.writeString(source.resolve("failed"), "blocked")
        Files.createDirectory(dest.resolve("failed"))
        val spec = move("failed")
        val saved = interruptAfter(spec, FakeJobContext(), 1, atResult = true)
        assertEquals(ItemOutcome.FAILED, saved.results.single().outcome)
        assertFalse(saved.state.getJSONObject("outcomes").has("failed"))

        Files.delete(dest.resolve("failed"))
        val results = resume(spec, saved)
        assertEquals(listOf(ItemOutcome.FAILED, ItemOutcome.DONE), results.map { it.outcome })
        assertEquals("blocked", Files.readString(dest.resolve("failed")))
    }

    @Test fun directoryResultIsPersistedBeforeOutcome() {
        Files.createDirectory(source.resolve("Photos"))
        val saved = interruptAfter(move("Photos"), FakeJobContext(), 1, atResult = true)
        assertEquals(ItemResult("Photos", ItemOutcome.DONE), saved.results.single())
        assertFalse(saved.state.getJSONObject("outcomes").has("Photos"))
        assertTrue(Files.isDirectory(source.resolve("Photos")))
    }
}
