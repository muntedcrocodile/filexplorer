// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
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

    private fun interruptAfter(spec: JSONObject, ctx: JobContext, checkpoints: Int) {
        val interrupted = object : JobContext by ctx {
            var saves = 0
            override fun saveState() {
                if (++saves == checkpoints) throw CancellationException("Interrupted before source deletion")
            }
        }
        assertThrows(CancellationException::class.java) { runBlocking { TransferJob.run(spec, interrupted) } }
        assertEquals(checkpoints, interrupted.saves)
    }

    private fun resume(spec: JSONObject, state: JSONObject) = runBlocking {
        val recovered = FakeJobContext(recovered = true, state = JSONObject(state.toString())) { _, name ->
            error("Unexpected repeat conflict for $name")
        }
        TransferJob.run(spec, recovered)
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
        interruptAfter(spec, first, 3)
        assertEquals(listOf(ItemOutcome.DONE, ItemOutcome.SKIPPED, ItemOutcome.FAILED), first.results.map { it.outcome })
        assertTrue(Files.exists(source.resolve("copied")))

        resume(spec, first.state)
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
        interruptAfter(spec, first, 2)
        assertEquals("CHANGED", first.state.getJSONObject("outcomes").getString("changed"))

        resume(spec, first.state)
        assertEquals("payload", Files.readString(changed))
        assertEquals("private", Files.readString(source.resolve("folder/child")))
        assertFalse(Files.exists(dest.resolve("folder/child")))
    }

    @Test fun legacyCheckpointsPreserveBothSidesAndDoNotEnterAmbiguousFolders() {
        Files.writeString(source.resolve("file"), "original")
        Files.writeString(dest.resolve("file"), "keep")
        Files.createDirectory(source.resolve("folder"))
        Files.writeString(source.resolve("folder/child"), "private")
        Files.createDirectory(dest.resolve("folder"))
        Files.writeString(source.resolve("pending"), "remaining")
        val legacy = JSONObject().put("done", JSONArray(listOf("file", "folder")))

        resume(move("file", "folder", "pending"), legacy)
        assertEquals("original", Files.readString(source.resolve("file")))
        assertEquals("keep", Files.readString(dest.resolve("file")))
        assertEquals("private", Files.readString(source.resolve("folder/child")))
        assertFalse(Files.exists(dest.resolve("folder/child")))
        assertEquals("remaining", Files.readString(dest.resolve("pending")))
        assertFalse(Files.exists(source.resolve("pending")))
    }
}
