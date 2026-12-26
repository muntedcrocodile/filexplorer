// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.PublicationVerifier
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.remote.ConnectionStore
import dev.muntedcrocodile.filexplorer.remote.Remote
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

    init { FileSystems.register(TransferTestFs(root)) }

    @After fun cleanUp() { root.toFile().deleteRecursively() }

    private fun move(vararg names: String) = JSONObject()
        .put("sources", JSONArray(names.map { source.resolve(it).loc().toJson() }))
        .put("dest", dest.loc().toJson()).put("move", true).put("verify", true)

    private data class Snapshot(val state: JSONObject, val results: List<ItemResult> = emptyList())

    private fun interruptAfter(spec: JSONObject, ctx: JobContext, checkpoints: Int): Snapshot {
        lateinit var snapshot: Snapshot
        val interrupted = object : JobContext by ctx {
            var saves = 0
            private fun persist() {
                snapshot = Snapshot(JSONObject(state.toString()), previousResults.toList())
                if (++saves == checkpoints) throw CancellationException("Interrupted before source deletion")
            }
            override fun commit(result: ItemResult, vararg paths: List<String>) {
                ctx.commit(result)
                persist()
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

    /** The folder fails after the restart, so the unfinished file in it is never looked at again. */
    @Test fun anUnfinishedFileInAFailedFolderIsNamed() {
        class Killed : Error()
        FileSystems.register(object : TransferTestFs(root) {
            override fun capabilities(location: Location) = super.capabilities(location).copy(nativeMove = false)
            override fun publishNoReplace(staged: Location, newName: String): Location = throw Killed()
            override fun publishNoReplace(staged: Location, newName: String, onCreated: (Entry) -> Unit): Location = throw Killed()
        })
        Files.createDirectory(source.resolve("folder"))
        Files.writeString(source.resolve("folder/file"), "payload")
        val spec = move("folder")
        val first = FakeJobContext()
        assertThrows(Killed::class.java) { runBlocking { TransferJob.run(spec, first) } }
        val stage = dest.resolve("folder").toFile().list()!!.single()
        assertTrue(stage, stage.startsWith(".fx-stage-"))
        val next = FakeJobContext(recovered = true, state = JSONObject(first.state.toString()))
        runBlocking { TransferJob.runWithSync(spec, next) { _, _ -> throw FsException(FsError.IO, "Storage failed") } }
        assertTrue("${next.results}", next.results.any { it.name == "folder/file" && stage in it.message.orEmpty() })
        assertEquals("payload", Files.readString(source.resolve("folder/file")))
    }

    /**
     * The app ends while the server moves the original to its backup name. After the restart one lookup
     * fails, and the next ones don't show that move yet.
     */
    @Test fun aBackupThatAServerHasNotShownYetIsNamed() {
        class Killed : Error()
        Remote.init(ConnectionStore(root.resolve("profiles").toFile(), root.resolve("secrets").toFile(), null))
        var restarted = false
        var lost = false
        var looksAfter = 0
        val server = object : SftpLikeFs() {
            override fun replaceRecoverably(
                staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
                verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?,
                beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
            ): Location = throw Killed()
            override fun stat(location: Location): Entry {
                if (restarted && location.name.startsWith(".fx-")) {
                    if (lost) looksAfter++ else {
                        lost = true
                        throw FsException(FsError.DISCONNECTED, "Connection lost")
                    }
                    throw FsException(FsError.NOT_FOUND, "missing")
                }
                return super.stat(location)
            }
        }
        FileSystems.register(server)
        Files.writeString(source.resolve("file"), "payload")
        Files.writeString(dest.resolve("file"), "original")
        val spec = move("file").put("dest", server.at(dest).toJson()).put("move", false)
        val first = FakeJobContext()
        assertThrows(Killed::class.java) { runBlocking { TransferJob.run(spec, first) } }
        val receipt = first.state.getJSONObject("item0")
        assertEquals("publishing", receipt.getString("phase"))
        restarted = true
        val next = FakeJobContext(recovered = true, state = JSONObject(first.state.toString()))
        runBlocking { TransferJob.run(spec, next) }
        val message = next.results.single().message.orEmpty()
        for (key in listOf("stageName", "backup")) assertTrue(message, receipt.getString(key) in message)
        assertTrue(message, "may be left on the server" in message)
        assertEquals("looked again", 0, looksAfter)
    }

    /** The app ends before the backup is removed, and another program changes the new file. */
    @Test fun aChangedFileOnAServerDoesNotHideTheBackup() {
        class Killed : Error()
        Remote.init(ConnectionStore(root.resolve("profiles").toFile(), root.resolve("secrets").toFile(), null))
        val server = object : SftpLikeFs() {
            override fun replaceRecoverably(
                staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
                verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?,
                beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
            ): Location = try {
                super.replaceRecoverably(staged, expected, backupName, expectedStage, verifyOriginal, verifyPublished, beforeRollback) {
                    onCommitted!!(it)
                    error("Before the backup is removed")
                }
            } catch (_: FsException) {
                throw Killed()
            }
        }
        FileSystems.register(server)
        Files.writeString(source.resolve("file"), "payload")
        Files.writeString(dest.resolve("file"), "original")
        val spec = move("file").put("dest", server.at(dest).toJson()).put("move", false)
        val first = FakeJobContext()
        assertThrows(Killed::class.java) { runBlocking { TransferJob.run(spec, first) } }
        val receipt = first.state.getJSONObject("item0")
        assertTrue("$receipt", receipt.has("created"))
        Files.writeString(dest.resolve("file"), "from another program")
        val next = FakeJobContext(recovered = true, state = JSONObject(first.state.toString()))
        runBlocking { TransferJob.run(spec, next) }
        val message = next.results.single().message.orEmpty()
        assertTrue(message, message.startsWith("Destination changed during publication."))
        assertTrue(message, receipt.getString("backup") in message)
        assertEquals("original", Files.readString(dest.resolve(receipt.getString("backup"))))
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
        assertEquals("CHANGED", saved.state.getJSONObject("outcomes").getString("2"))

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
        assertEquals(listOf("folder" to ItemOutcome.SKIPPED, "file" to ItemOutcome.SKIPPED, "pending" to ItemOutcome.DONE),
            results.map { it.name to it.outcome })
        assertEquals("Source kept: FileXplorer could not verify the copy made before an app update.", results[1].message)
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
        // Walk order follows the platform's directory listing order, so compare as a set.
        assertEquals(setOf("Photos/old" to ItemOutcome.SKIPPED, "Photos/new" to ItemOutcome.DONE, "Photos" to ItemOutcome.DONE),
            results.map { it.name to it.outcome }.toSet())
        assertTrue(results.single { it.name == "Photos" }.message!!.startsWith("Source folder kept"))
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

    @Test fun failureAndOutcomeCommitTogetherAndAreNeverReplayed() {
        Files.writeString(source.resolve("failed"), "blocked")
        Files.createDirectory(dest.resolve("failed"))
        val spec = move("failed")
        val saved = interruptAfter(spec, FakeJobContext(), 1)
        assertEquals(ItemOutcome.FAILED, saved.results.single().outcome)
        assertEquals("FAILED", saved.state.getJSONObject("outcomes").getString("0"))

        Files.delete(dest.resolve("failed"))
        val results = resume(spec, saved)
        assertEquals(saved.results, results)
        assertTrue(Files.exists(source.resolve("failed")))
        assertFalse(Files.exists(dest.resolve("failed")))
    }

    @Test fun skipResultWithoutOutcomeKeepsSourceAndIsNotAskedAgain() {
        Files.writeString(source.resolve("skipped"), "original")
        Files.writeString(dest.resolve("skipped"), "keep")
        val spec = move("skipped")
        // Old workers could persist a result before writing the outcome.
        val saved = Snapshot(JSONObject().put("outcomes", JSONObject()),
            listOf(ItemResult("skipped", ItemOutcome.SKIPPED)))
        assertEquals(ItemOutcome.SKIPPED, saved.results.single().outcome)
        assertFalse(saved.state.getJSONObject("outcomes").has("skipped"))

        resume(spec, saved) // Fails the test if the conflict is asked again.
        assertEquals("original", Files.readString(source.resolve("skipped")))
        assertEquals("keep", Files.readString(dest.resolve("skipped")))
    }

    @Test fun skipWithoutOutcomeIsHonouredEvenWhenTheConflictDisappears() {
        Files.writeString(source.resolve("skipped"), "original")
        Files.writeString(dest.resolve("skipped"), "keep")
        val spec = move("skipped")
        val saved = Snapshot(JSONObject().put("outcomes", JSONObject()), listOf(ItemResult("skipped", ItemOutcome.SKIPPED)))
        assertFalse(saved.state.getJSONObject("outcomes").has("skipped"))
        Files.delete(dest.resolve("skipped"))

        resume(spec, saved)
        assertEquals("original", Files.readString(source.resolve("skipped")))
        assertFalse(Files.exists(dest.resolve("skipped")))
    }

    @Test fun invalidOutcomeValueStopsRecoveryBeforeAnyOtherSourceMoves() {
        Files.writeString(source.resolve("kept"), "first")
        Files.writeString(source.resolve("other"), "second")
        val damaged = JSONObject().put("outcomes", JSONObject().put("kept", JSONArray()))
        assertThrows(FsException::class.java) { resume(move("kept", "other"), Snapshot(damaged)) }
        val unknown = JSONObject().put("outcomes", JSONObject().put("kept", "MAYBE"))
        assertThrows(FsException::class.java) { resume(move("kept", "other"), Snapshot(unknown)) }
        assertEquals("first", Files.readString(source.resolve("kept")))
        assertEquals("second", Files.readString(source.resolve("other")))
        assertFalse(Files.exists(dest.resolve("kept")))
        assertFalse(Files.exists(dest.resolve("other")))
    }

    @Test fun emptyLegacyFolderKeptAtSourceIsReported() {
        Files.createDirectory(source.resolve("Empty"))
        Files.createDirectory(dest.resolve("Empty"))
        val legacy = JSONObject().put("done", JSONArray(listOf("Empty")))
        val results = resume(move("Empty"), Snapshot(legacy))
        assertEquals("Empty" to ItemOutcome.DONE, results.single().let { it.name to it.outcome })
        assertTrue(results.single().message!!.startsWith("Source folder kept"))
        assertTrue(Files.isDirectory(source.resolve("Empty")))
    }

    @Test fun resumedAncestorsOfARetainedChildAreNeverListedForDeletion() {
        val top = Files.createDirectories(root.resolve("partial-src/top"))
        val mid = Files.createDirectories(top.resolve("mid"))
        Files.writeString(mid.resolve("a"), "copied")
        Files.writeString(mid.resolve("b"), "skipped")
        Files.createDirectories(dest.resolve("top/mid"))
        Files.writeString(dest.resolve("top/mid/a"), "copied")
        Files.writeString(dest.resolve("top/mid/b"), "existing")
        val partialFs = PartialListing(root)
        FileSystems.register(partialFs)
        val saved = JSONObject().put("outcomes", JSONObject()
            .put("top", "DONE").put("top/mid", "DONE").put("top/mid/a", "DONE").put("top/mid/b", "SKIPPED"))
        val spec = JSONObject().put("sources", JSONArray(listOf(top.loc().toJson())))
            .put("dest", dest.loc().toJson()).put("move", true).put("verify", true)
        partialFs.listed.clear()
        resume(spec, Snapshot(saved, listOf(ItemResult("top/mid/b", ItemOutcome.SKIPPED))))
        // Only the planning walk lists each folder; the deletion pass never reaches them.
        assertEquals(1, partialFs.listed.count { it.endsWith("/partial-src/top") })
        assertEquals(1, partialFs.listed.count { it.endsWith("/partial-src/top/mid") })
        // A legacy DONE without a source observation cannot authorise deletion.
        assertEquals("copied", Files.readString(mid.resolve("a")))
        assertEquals("skipped", Files.readString(mid.resolve("b")))
    }

    @Test fun damagedOutcomesStopRecoveryAndKeepSources() {
        Files.writeString(source.resolve("file"), "original")
        val damaged = JSONObject().put("outcomes", JSONArray())
        val error = assertThrows(FsException::class.java) { resume(move("file"), Snapshot(damaged)) }
        assertEquals(FsError.INVALID, error.error)
        assertEquals("original", Files.readString(source.resolve("file")))
        assertFalse(Files.exists(dest.resolve("file")))
        val damagedLegacy = JSONObject().put("done", JSONObject())
        assertThrows(FsException::class.java) { resume(move("file"), Snapshot(damagedLegacy)) }
        assertEquals("original", Files.readString(source.resolve("file")))
    }

    @Test fun doneFolderWithRetainedChildIsKeptEvenWhenItsListingLooksEmpty() {
        val folder = Files.createDirectories(root.resolve("partial-src/folder"))
        Files.writeString(folder.resolve("a"), "copied")
        Files.writeString(folder.resolve("b"), "skip me")
        Files.createDirectory(dest.resolve("folder"))
        Files.writeString(dest.resolve("folder").resolve("b"), "existing")
        val partialFs = PartialListing(root)
        FileSystems.register(partialFs)
        val spec = JSONObject().put("sources", JSONArray(listOf(folder.loc().toJson())))
            .put("dest", dest.loc().toJson()).put("move", true).put("verify", true)
        val ctx = FakeJobContext { _, name -> ConflictDecision(if (name == "b") ConflictChoice.SKIP else ConflictChoice.REPLACE) }
        partialFs.partial = false
        val armed = object : JobContext by ctx {
            override fun commit(result: ItemResult, vararg paths: List<String>) {
                ctx.commit(result)
                if (result.name == "folder/b") partialFs.partial = true
            }
        }
        try { runBlocking { TransferJob.run(spec, armed) } } finally { partialFs.partial = false }
        assertEquals("skip me", Files.readString(folder.resolve("b")))
        assertTrue(Files.isDirectory(folder))
    }

    @Test fun incompleteEmptyListingNeverAuthorisesFolderDeletion() {
        val folder = Files.createDirectories(root.resolve("partial-src/folder"))
        Files.writeString(folder.resolve("a"), "copied")
        val partialFs = PartialListing(root)
        FileSystems.register(partialFs)
        val spec = JSONObject().put("sources", JSONArray(listOf(folder.loc().toJson())))
            .put("dest", dest.loc().toJson()).put("move", true).put("verify", true)
        val ctx = FakeJobContext()
        partialFs.partial = false
        val armed = object : JobContext by ctx {
            override fun commit(result: ItemResult, vararg paths: List<String>) {
                ctx.commit(result)
                if (result.name == "folder/a") { Files.writeString(folder.resolve("late"), "new"); partialFs.partial = true }
            }
        }
        try { runBlocking { TransferJob.run(spec, armed) } } finally { partialFs.partial = false }
        assertEquals("new", Files.readString(folder.resolve("late")))
        assertEquals("copied", Files.readString(dest.resolve("folder/a")))
        assertTrue(ctx.results.any { it.name == "folder" && it.outcome == ItemOutcome.FAILED })
    }

    /** A provider-like source whose listings can turn incomplete and whose folder delete is recursive (as SAF). */
    private class PartialListing(root: java.nio.file.Path) : TransferTestFs(root) {
        var partial = false
        val listed = mutableListOf<String>()
        override fun list(dir: Location): Listing {
            listed.add((dir as Location.Local).path)
            return if (partial) super.list(dir).copy(entries = emptyList(), complete = false) else super.list(dir)
        }
        override fun delete(location: Location) {
            val file = java.io.File((location as Location.Local).path)
            if (file.isDirectory) file.deleteRecursively() else super.delete(location)
        }
    }

    @Test fun failureWithoutOutcomeStillDecidesLegacyItem() {
        Files.writeString(source.resolve("failed"), "blocked")
        val results = listOf(ItemResult("failed", ItemOutcome.FAILED))
        val saved = Snapshot(JSONObject().put("outcomes", JSONObject()), results)
        assertEquals(results, resume(move("failed"), saved))
        assertEquals("blocked", Files.readString(source.resolve("failed")))
        assertFalse(Files.exists(dest.resolve("failed")))
    }

    @Test fun directoryAndOutcomeCommitBeforeRemoval() {
        Files.createDirectory(source.resolve("Photos"))
        val saved = interruptAfter(move("Photos"), FakeJobContext(), 1)
        assertEquals(ItemResult("Photos", ItemOutcome.DONE), saved.results.single())
        assertEquals("DONE", saved.state.getJSONObject("outcomes").getString("0"))
        assertTrue(Files.isDirectory(source.resolve("Photos")))
    }
}
