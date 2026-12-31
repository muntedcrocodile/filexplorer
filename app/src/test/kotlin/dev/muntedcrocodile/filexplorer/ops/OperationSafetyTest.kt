// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.PublicationVerifier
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
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

class OperationSafetyTest {
    private val root = TestEnv.init()
    private val source = Files.createDirectory(root.resolve("source"))
    private val dest = Files.createDirectory(root.resolve("dest"))
    private val file = Files.writeString(source.resolve("file"), "source")
    private val fs = TransferTestFs(root)
    private val job = FakeJobContext()
    init { FileSystems.register(fs) }

    @After fun cleanup() { root.toFile().deleteRecursively() }

    private fun transfer(vararg inputs: Path, move: Boolean = true, dir: Path = dest) = JSONObject()
        .put("dest", dir.loc().toJson()).put("sources", JSONArray(inputs.map { it.loc().toJson() })).put("move", move)

    private fun recovered(ctx: FakeJobContext = job) = FakeJobContext(recovered = true,
        state = JSONObject(ctx.state.toString())) { _, name -> error("Repeated conflict for $name") }
        .also { it.results.addAll(ctx.results) }

    private fun stopAfterCommit(ctx: FakeJobContext = job) = object : JobContext by ctx {
        override fun commit(result: ItemResult, vararg paths: List<String>) {
            ctx.commit(result)
            throw CancellationException()
        }
    }

    @Test fun aFailedOrSkippedFolderAccountsForItsChildrenAfterARestart() {
        val nested = Files.createDirectory(source.resolve("nested"))
        Files.writeString(nested.resolve("other"), "other")
        for (skip in listOf(false, true)) {
            if (skip) Files.createDirectory(dest.resolve("source"))
            FileSystems.register(object : TransferTestFs(root) {
                override fun createDirectory(dir: Location, name: String): Location =
                    throw FsException(FsError.ACCESS_DENIED, "Cannot create folder")
            })
            val spec = transfer(source, move = false)
            val first = FakeJobContext { _, _ -> ConflictDecision(ConflictChoice.SKIP) }
            assertThrows(CancellationException::class.java) {
                runBlocking { TransferJob.run(spec, stopAfterCommit(first)) }
            }
            val next = recovered(first)
            runBlocking { TransferJob.run(spec, next) }
            assertEquals(ItemResult("source", if (skip) ItemOutcome.SKIPPED else ItemOutcome.FAILED,
                (if (skip) "Already exists at destination" else "Cannot create folder") + ". 3 items in it were left out too."),
                next.results.single())
            val replay = recovered(next)
            runBlocking { TransferJob.run(spec, replay) }
            assertEquals(next.results, replay.results)
            assertEquals("other", Files.readString(nested.resolve("other")))
        }
    }

    @Test fun aLargeFolderThatIsLeftOutIsSavedOnceAndCountedInFull() {
        val files = 3_000
        repeat(files - 1) { Files.createFile(source.resolve("f$it")) }
        for (skip in listOf(true, false)) {
            if (skip) Files.createDirectory(dest.resolve("source")) else Files.delete(dest.resolve("source"))
            FileSystems.register(object : TransferTestFs(root) {
                override fun createDirectory(dir: Location, name: String): Location =
                    throw FsException(FsError.ACCESS_DENIED, "Cannot create folder")
            })
            val spec = transfer(source, move = false)
            var saves = 0
            var counted = 0 to 0
            var stopAt = files / 2
            fun counting(ctx: FakeJobContext) = object : JobContext by ctx {
                override fun commit(result: ItemResult, vararg paths: List<String>) { saves++; ctx.commit(result) }
                override fun saveState(vararg paths: List<String>) { saves++ }
                override fun progress(bytesDone: Long, bytesTotal: Long?, itemsDone: Int, itemsTotal: Int?, current: String?) {
                    if (itemsTotal == null) return
                    counted = itemsDone to itemsTotal
                }
                override suspend fun checkpoint() { if (counted.first == stopAt) throw CancellationException() }
            }
            val first = FakeJobContext { _, _ -> ConflictDecision(ConflictChoice.SKIP) }
            assertThrows(CancellationException::class.java) { runBlocking { TransferJob.run(spec, counting(first)) } }
            assertEquals(files / 2 to files + 1, counted)
            stopAt = -1
            val next = recovered(first)
            runBlocking { TransferJob.run(spec, counting(next)) }
            assertEquals(files + 1 to files + 1, counted)
            assertTrue("$saves saves", saves < 10)
            val result = next.results.single()
            assertEquals(if (skip) ItemOutcome.SKIPPED else ItemOutcome.FAILED, result.outcome)
            assertTrue(result.message, result.message!!.endsWith(". 3000 items in it were left out too."))
        }
    }

    @Test fun aliasesAreRejectedBeforeResolvingAConflict() {
        Files.createLink(dest.resolve("file"), file)
        assertThrows(FsException::class.java) { runBlocking { TransferJob.run(transfer(file), job) } }
        val alias = Files.createSymbolicLink(root.resolve("alias"), source)
        assertThrows(FsException::class.java) { runBlocking { Operations.checkDestination(listOf(fs.stat(file.loc())), alias.loc()) } }
        assertTrue(job.conflicts.isEmpty())
        assertEquals("source", Files.readString(file))
    }

    @Test fun specialFilesAreNotCountedAsAChosenSkip() {
        val pipe = Files.createFile(source.resolve("pipe"))
        FileSystems.register(object : TransferTestFs(root) {
            override fun stat(location: Location) = super.stat(location).let {
                if (location == pipe.loc()) it.copy(type = EntryType.OTHER) else it
            }
        })
        runBlocking { TransferJob.run(transfer(source, move = false), job) }
        assertEquals(ItemOutcome.FAILED, job.results.single { it.name == "source/pipe" }.outcome)
        assertEquals("source", Files.readString(dest.resolve("source/file")))
        assertTrue(Files.exists(pipe))
    }

    @Test fun failedNestedDirectorySyncKeepsEveryDescendantSource() {
        val nested = Files.createDirectories(source.resolve("nested"))
        val deep = Files.createDirectory(nested.resolve("deep"))
        val first = Files.writeString(nested.resolve("first"), "a")
        val second = Files.writeString(deep.resolve("second"), "b")
        val synced = mutableListOf<Location>()
        runBlocking {
            TransferJob.runWithSync(transfer(source), job) { target, parent ->
                if (target.isDirectory) synced.add(parent)
                if (target.name == "nested") throw FsException(FsError.IO, "directory sync failed")
            }
        }
        assertEquals(listOf(dest.loc(), dest.resolve("source").loc()), synced)
        assertEquals("a", Files.readString(first))
        assertEquals("b", Files.readString(second))
        assertTrue(job.results.any { it.name == "source/nested" && it.outcome == ItemOutcome.FAILED })
    }

    @Test fun destinationLinkSwapAtFinalReceiptKeepsTheSource() {
        val link = Files.createSymbolicLink(source.resolve("link"), Path.of("file"))
        val published = dest.resolve("link")
        var reads = 0
        FileSystems.register(object : TransferTestFs(root) {
            override fun stat(location: Location): Entry {
                if (location == published.loc() && job.state.optJSONObject("item0")?.optString("phase") == "published" &&
                    ++reads == 2) {
                    Files.move(published, dest.resolve("verified"))
                    Files.createSymbolicLink(published, Path.of("other"))
                }
                return super.stat(location)
            }
        })
        runBlocking { TransferJob.run(transfer(link), job) }
        assertEquals(Path.of("other"), Files.readSymbolicLink(published))
        assertEquals(Path.of("file"), Files.readSymbolicLink(link))
        assertEquals(ItemOutcome.FAILED, job.results.single().outcome)
    }

    @Test fun aLinkWithAnUnreadableTargetExplainsWhyItWasLeftOut() {
        val link = Files.createSymbolicLink(source.resolve("link"), Path.of("file"))
        FileSystems.register(object : TransferTestFs(root) {
            override fun stat(location: Location) = super.stat(location).copy(linkTarget = null)
        })
        runBlocking { TransferJob.run(transfer(link, move = false), job) }
        assertEquals(ItemResult("link", ItemOutcome.FAILED, "The link target could not be read"), job.results.single())
        assertTrue(Files.isSymbolicLink(link))
    }

    @Test fun sourceEditedAfterCopyWithSameSizeAndMtimeIsKept() {
        val spec = transfer(file)
        val original = Files.getLastModifiedTime(file)
        assertThrows(CancellationException::class.java) { runBlocking { TransferJob.run(spec, stopAfterCommit()) } }
        Files.writeString(file, "edited")
        Files.setLastModifiedTime(file, original)
        val next = recovered()
        runBlocking { TransferJob.run(spec, next) }
        assertEquals("edited", Files.readString(file))
        assertEquals("source", Files.readString(dest.resolve("file")))
        assertEquals(ItemOutcome.FAILED, next.results.last().outcome)
    }

    @Test fun partialListingsBlockBothPlanningAndFinalRemoval() {
        var partial = true
        FileSystems.register(object : TransferTestFs(root) {
            override fun list(dir: Location) = super.list(dir).let {
                if (partial) it.copy(entries = emptyList(), complete = false) else it
            }
        })
        val selected = listOf(fs.stat(source.loc()))
        assertThrows(FsException::class.java) { runBlocking { Operations.prepareDelete(selected) } }
        assertThrows(FsException::class.java) { runBlocking { TransferJob.run(transfer(source), job) } }
        partial = false
        val spec = runBlocking { Operations.prepareDelete(selected) }
        partial = true
        runBlocking { DeleteJob.run(spec, job) }
        assertTrue(Files.exists(source))
        assertEquals(ItemOutcome.FAILED, job.results.last().outcome)
    }

    @Test fun deleteResumeDoesNotWalkOrDeleteNewAndRestoredFiles() {
        val spec = runBlocking { Operations.prepareDelete(listOf(fs.stat(source.loc()))) }
        assertThrows(CancellationException::class.java) { runBlocking { DeleteJob.run(spec, stopAfterCommit()) } }
        assertFalse(Files.exists(file))
        Files.writeString(file, "restored")
        val added = Files.writeString(source.resolve("new"), "new")
        runBlocking { DeleteJob.run(spec, recovered()) }
        assertEquals("restored", Files.readString(file))
        assertTrue(Files.exists(added))
    }

    @Test fun interruptedUnacknowledgedDeleteNeverRetriesAgainstAReusedPath() {
        val spec = runBlocking { Operations.prepareDelete(listOf(fs.stat(file.loc()))) }
        FileSystems.register(object : TransferTestFs(root) {
            override fun delete(location: Location) {
                super.delete(location)
                Files.writeString(file, "new")
                throw CancellationException()
            }
        })
        assertThrows(CancellationException::class.java) { runBlocking { DeleteJob.run(spec, job) } }
        val next = recovered()
        runBlocking { DeleteJob.run(spec, next) }
        assertEquals("new", Files.readString(file))
        assertEquals(ItemOutcome.FAILED, next.results.single().outcome)
    }

    /** The app dies after it records a deletion and before it deletes, then the card is taken out. */
    private fun interruptedDeleteOnARemovedCard(card: Path, execute: suspend (JobContext) -> Unit) {
        val away = root.resolve("taken out")
        val first = object : JobContext by job {
            override fun saveState(vararg paths: List<String>) {
                if (state.has("deleting") || state.optJSONObject("item0")?.optString("phase") == "deleting")
                    throw CancellationException()
            }
        }
        assertThrows(CancellationException::class.java) { runBlocking { execute(first) } }
        Files.move(card, away)
        val next = recovered()
        val failure = assertThrows(FsException::class.java) { runBlocking { execute(next) } }
        assertEquals("Storage unavailable. Connect it again and choose Resume. If the folder is gone for good, " +
            "choose Cancel. It is not known whether file was deleted.",
            (failure.cause as dev.muntedcrocodile.filexplorer.jobs.InvalidCheckpoint).prompt)
        assertEquals(job.results, next.results)

        // With the card back, the job can tell that the file is still there and keeps it.
        Files.move(away, card)
        val last = recovered(next)
        runBlocking { execute(last) }
        assertEquals(ItemOutcome.FAILED, last.results.last().outcome)
        assertEquals("source", Files.readString(file))
    }

    @Test fun anInterruptedDeleteOnARemovedCardPausesInsteadOfReportingItDeleted() {
        val spec = runBlocking { Operations.prepareDelete(listOf(fs.stat(file.loc()))) }
        interruptedDeleteOnARemovedCard(source) { DeleteJob.run(spec, it) }
    }

    @Test fun anInterruptedMoveFromARemovedCardPausesInsteadOfReportingItMoved() =
        interruptedDeleteOnARemovedCard(source) { TransferJob.run(transfer(file), it) }

    @Test fun anInterruptedDeleteIsConfirmedWhenItsFolderIsStillThere() {
        val spec = runBlocking { Operations.prepareDelete(listOf(fs.stat(file.loc()))) }
        job.state.put("deleting", "0")
        Files.delete(file)
        val next = recovered()
        runBlocking { DeleteJob.run(spec, next) }
        assertEquals(ItemOutcome.DONE, next.results.single().outcome)
    }

    @Test fun moveChecksPublishedBytesEvenWhenBackendIsSharedAndVerifyIsOff() {
        FileSystems.register(object : TransferTestFs(root) {
            override fun openInput(location: Location, offset: Long): InputStream =
                if (location == dest.resolve("file").loc()) "broken".byteInputStream() else super.openInput(location, offset)
        })
        runBlocking { TransferJob.run(transfer(file), job) }
        assertEquals(ItemOutcome.FAILED, job.results.single().outcome)
        assertTrue(Files.exists(file))
    }

    @Test fun failedWriteCannotCleanUpAnotherFileAtTheStageName() {
        FileSystems.register(object : TransferTestFs(root) {
            override fun writeWithReceipt(location: Location, write: (OutputStream) -> Unit): String? {
                val path = Path.of((location as Location.Local).path)
                assertEquals(path.fileName.toString(), job.state.getJSONObject("item0").getString("stageName"))
                Files.move(path, root.resolve("original-stage"))
                Files.writeString(path, "someone else's data")
                throw IOException("lost stage")
            }
        })
        runBlocking { TransferJob.run(transfer(file), job) }
        val stage = dest.resolve(job.state.getJSONObject("item0").getString("stageName"))
        assertEquals("someone else's data", Files.readString(stage))
        assertTrue(Files.exists(file))
    }

    @Test fun failedStagedWritePreservesApprovedReplacement() {
        val original = Files.writeString(dest.resolve("file"), "previous")
        FileSystems.register(object : TransferTestFs(root) {
            override fun openOutput(location: Location) = object : OutputStream() {
                override fun write(b: Int) { throw IOException("full") }
            }
        })
        runBlocking { TransferJob.run(transfer(file), job) }
        assertEquals(ItemOutcome.FAILED, job.results.single().outcome)
        assertEquals("previous", Files.readString(original))
        assertEquals(1, dest.toFile().list()!!.size)
        assertTrue(Files.exists(file))
    }

    @Test fun directoryReplacedByLinkAfterPlanningIsNotEntered() {
        val outside = Files.createDirectory(root.resolve("outside"))
        val hidden = Files.writeString(outside.resolve("file"), "private")
        val spec = runBlocking { Operations.prepareDelete(listOf(fs.stat(source.loc()))) }
        Files.move(source, root.resolve("moved"))
        Files.createSymbolicLink(source, outside)
        runBlocking { DeleteJob.run(spec, job) }
        assertEquals("private", Files.readString(hidden))
        assertTrue(Files.isSymbolicLink(source))
    }

    @Test fun planningChecksCancellationInsideOneFolder() {
        repeat(30) { Files.writeString(source.resolve("file$it"), "x") }
        var checks = 0
        val interrupted = object : JobContext by job {
            override suspend fun checkpoint() { if (++checks == 12) throw CancellationException() }
        }
        assertThrows(CancellationException::class.java) { runBlocking { TransferJob.run(transfer(source), interrupted) } }
        assertFalse(job.state.has("plan"))
        assertEquals(0, dest.toFile().list()!!.size)
    }

    @Test fun cancellationAtEofPreventsPublicationAndCleansStage() {
        var cancelled = false
        FileSystems.register(object : TransferTestFs(root) {
            override fun openInput(location: Location, offset: Long) = object : java.io.FilterInputStream(super.openInput(location, offset)) {
                override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, len).also { if (it < 0) cancelled = true }
            }
        })
        val interrupted = object : JobContext by job {
            override suspend fun checkpoint() { if (cancelled) throw CancellationException() }
        }
        assertThrows(CancellationException::class.java) { runBlocking { TransferJob.run(transfer(file), interrupted) } }
        assertTrue(Files.exists(file))
        assertEquals(0, dest.toFile().list()!!.size)
    }

    @Test fun conflictLookupUsesPointQueriesAndDirectoryMetadataIsAppliedLast() {
        repeat(20) { Files.writeString(source.resolve("file$it"), "x") }
        val time = FileTime.fromMillis(100000000)
        Files.setLastModifiedTime(source, time)
        val target = dest.resolve("source")
        var lookups = 0
        var metadata = 0
        FileSystems.register(object : TransferTestFs(root) {
            override fun list(dir: Location) = super.list(dir).also { assertEquals(source.loc(), dir) }
            override fun child(dir: Location, name: String): Location {
                lookups++
                return super.child(dir, name)
            }
            override fun setMode(location: Location, mode: Int) {
                if (location == target.loc()) {
                    metadata++
                    assertEquals(21, target.toFile().list()!!.size)
                }
                super.setMode(location, mode)
            }
        })
        runBlocking { TransferJob.run(transfer(source, move = false), job) }
        assertEquals(1, metadata)
        assertEquals(time, Files.getLastModifiedTime(target))
        assertTrue(lookups in 21..100)
    }

    @Test fun replacementReadBackFailureKeepsTheBackupAndSource() {
        val target = Files.writeString(dest.resolve("file"), "original")
        FileSystems.register(object : TransferTestFs(root) {
            override fun openInput(location: Location, offset: Long): InputStream =
                if (location == target.loc()) "broken".byteInputStream() else super.openInput(location, offset)
        })
        runBlocking { TransferJob.run(transfer(file), job) }
        val backup = job.state.getJSONObject("item0").getString("backup")
        assertEquals("original", Files.readString(dest.resolve(backup)))
        assertEquals("source", Files.readString(file))
        assertEquals(ItemOutcome.FAILED, job.results.single().outcome)
        assertTrue(job.results.single().message!!.contains(backup))
    }

    @Test fun committedPublicationIsReconciledWithoutRepeatingConflict() {
        Files.writeString(dest.resolve("file"), "old")
        FileSystems.register(object : TransferTestFs(root) {
            override fun replaceRecoverably(
                staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
                verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?,
                beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
            ): Location {
                assertEquals(backupName, job.state.getJSONObject("item0").getString("backup"))
                super.replaceRecoverably(staged, expected, backupName, expectedStage, verifyOriginal, verifyPublished, beforeRollback, onCommitted)
                throw CancellationException()
            }
        })
        val spec = transfer(file)
        assertThrows(CancellationException::class.java) { runBlocking { TransferJob.run(spec, job) } }
        runBlocking { TransferJob.run(spec, recovered()) }
        assertFalse(Files.exists(file))
        assertEquals("source", Files.readString(dest.resolve("file")))
    }

    @Test fun checkingAFileKeepsTheByteTotalOfTheJob() {
        val second = Files.writeString(source.resolve("second"), "abc")
        Files.writeString(dest.resolve("file"), "much longer than the source")
        Files.writeString(dest.resolve("second"), "old")
        val shown = mutableListOf<Triple<Long, Long?, String?>>()
        val replacing = FakeJobContext { _, _ -> ConflictDecision(ConflictChoice.REPLACE, applyToAll = true) }
        val context = object : JobContext by replacing {
            override fun progress(bytesDone: Long, bytesTotal: Long?, itemsDone: Int, itemsTotal: Int?, current: String?) {
                shown += Triple(bytesDone, bytesTotal, current)
            }
        }
        runBlocking { TransferJob.run(transfer(file, second), context) }
        assertTrue("${replacing.results}", replacing.results.all { it.outcome == ItemOutcome.DONE })
        assertTrue("$shown", shown.any { it.third == "Checking file" } && shown.any { it.third == "Checking second" })
        assertEquals("$shown", setOf<Long?>(9), shown.map { it.second }.toSet())
        assertTrue("$shown", shown.filter { it.third == "Checking second" }.all { it.first in 6..9 } && shown.all { it.first <= 9 })
    }

    @Test fun theByteTotalNeverFallsDuringAMove() {
        val folder = Files.createDirectory(source.resolve("folder"))
        val inputs = listOf(file, Files.writeString(source.resolve("second"), "abc"), folder)
        Files.writeString(folder.resolve("a"), "a".repeat(300_000))
        Files.writeString(folder.resolve("b"), "b".repeat(200_000))
        Files.writeString(dest.resolve("second"), "old")
        val shown = mutableListOf<Pair<Long, String?>>()
        val context = object : JobContext by job {
            override fun progress(bytesDone: Long, bytesTotal: Long?, itemsDone: Int, itemsTotal: Int?, current: String?) {
                shown += bytesDone to current
            }
        }
        FileSystems.register(fs)
        runBlocking { TransferJob.run(transfer(*inputs.toTypedArray()), context) }
        assertTrue("${job.results}", job.results.all { it.outcome == ItemOutcome.DONE } && !Files.exists(folder))
        assertTrue("$shown", shown.any { it.second == "Checking folder/a" })
        assertEquals("$shown", shown.map { it.first }.sorted(), shown.map { it.first })
        assertEquals("$shown", 500_009L, shown.last().first)
    }

    @Test fun aCopyWhoseSourceCouldNotBeRemovedStaysInTheByteTotalAfterARestart() {
        val second = Files.writeString(source.resolve("second"), "abc")
        FileSystems.register(object : TransferTestFs(root) {
            override fun deleteObserved(expected: Entry) {
                if (expected.name == "second") throw FsException(FsError.IO, "No answer")
                super.deleteObserved(expected)
            }
        })
        val spec = transfer(file, second)
        val stopped = object : JobContext by job {
            override fun commit(result: ItemResult, vararg paths: List<String>) {
                job.commit(result)
                if (result.outcome == ItemOutcome.FAILED) throw CancellationException()
            }
        }
        assertThrows(CancellationException::class.java) { runBlocking { TransferJob.run(spec, stopped) } }
        assertEquals("abc", Files.readString(dest.resolve("second")))
        val shown = mutableListOf<Long>()
        val next = object : JobContext by recovered() {
            override fun progress(bytesDone: Long, bytesTotal: Long?, itemsDone: Int, itemsTotal: Int?, current: String?) {
                shown += bytesDone
            }
        }
        runBlocking { TransferJob.run(spec, next) }
        assertEquals("$shown", setOf(9L), shown.toSet())
    }

    @Test fun checksumRestoresCapturedLengthsAndCountsSkippedAndFailedInputs() {
        val second = Files.writeString(root.resolve("next"), "abc")
        val targets = listOf(file, second, source, root.resolve("missing"))
        val spec = JSONObject().put("targets", JSONArray(targets.map { it.loc().toJson() })).put("algorithm", "SHA-256")
        assertThrows(CancellationException::class.java) { runBlocking { ChecksumJob.run(spec, stopAfterCommit()) } }
        Files.delete(file)
        var last = ""
        val next = object : JobContext by recovered() {
            override fun progress(bytesDone: Long, bytesTotal: Long?, itemsDone: Int, itemsTotal: Int?, current: String?) {
                last = "$bytesDone/$bytesTotal $itemsDone/$itemsTotal"
            }
        }
        runBlocking { ChecksumJob.run(spec, next) }
        assertEquals("9/9 4/4", last)
    }
    @Test fun nativeRenameBeforeCommitIsReconciledAndRemainingRootsContinue() {
        val second = Files.writeString(source.resolve("second"), "two")
        var first = true
        FileSystems.register(object : TransferTestFs(root) {
            override fun capabilities(location: Location) = super.capabilities(location).copy(nativeMove = true)
            override fun move(location: Location, newParent: Location, newName: String): Location {
                val moved = Files.move(Path.of((location as Location.Local).path), dest.resolve(newName))
                if (first) {
                    first = false
                    throw CancellationException()
                }
                return moved.loc()
            }
        })
        val spec = transfer(file, second)
        assertThrows(CancellationException::class.java) { runBlocking { TransferJob.run(spec, job) } }
        assertFalse(Files.exists(file))
        assertTrue(Files.exists(second))
        val next = recovered()
        runBlocking { TransferJob.run(spec, next) }
        assertEquals(listOf(ItemOutcome.DONE, ItemOutcome.DONE), next.results.map { it.outcome })
        assertEquals("two", Files.readString(dest.resolve("second")))
    }

    private fun linkedPair(): List<Path> {
        val other = Files.createLink(source.resolve("other"), file)
        Thread.sleep(20) // creating a link changes ctime too, so leave the frozen value behind
        return listOf(file, other)
    }

    @Test fun deletingAFolderRemovesBothHardLinksToOneFile() {
        FileSystems.register(LinkTimesFs(root))
        linkedPair()
        val spec = runBlocking { Operations.prepareDelete(listOf(FileSystems.of(source.loc()).stat(source.loc()))) }
        Thread.sleep(20)
        runBlocking { DeleteJob.run(spec, job) }
        assertEquals(job.results.toString(), List(3) { ItemOutcome.DONE }, job.results.map { it.outcome })
        assertFalse(Files.exists(source))
    }

    @Test fun resumedDeleteStillKnowsItRemovedTheOtherHardLink() {
        FileSystems.register(LinkTimesFs(root))
        linkedPair()
        val spec = runBlocking { Operations.prepareDelete(listOf(FileSystems.of(source.loc()).stat(source.loc()))) }
        Thread.sleep(20)
        assertThrows(CancellationException::class.java) { runBlocking { DeleteJob.run(spec, stopAfterCommit()) } }
        val next = recovered()
        runBlocking { DeleteJob.run(spec, next) }
        assertEquals(next.results.toString(), List(3) { ItemOutcome.DONE }, next.results.map { it.outcome })
        assertFalse(Files.exists(source))
    }

    @Test fun movingAFolderRemovesBothHardLinksToOneFile() {
        FileSystems.register(LinkTimesFs(root))
        linkedPair()
        runBlocking { TransferJob.run(transfer(source), job) }
        assertEquals(job.results.toString(), List(3) { ItemOutcome.DONE }, job.results.map { it.outcome })
        assertFalse(Files.exists(source))
        for (name in listOf("file", "other")) assertEquals("source", Files.readString(dest.resolve("source/$name")))
    }

    @Test fun resumedMoveStillKnowsItRemovedTheOtherHardLink() {
        FileSystems.register(LinkTimesFs(root))
        linkedPair()
        val spec = transfer(source)
        val stopped = object : JobContext by job {
            override fun saveState(vararg paths: List<String>) {
                if (state.keys().asSequence().any { it.startsWith("item") && state.getJSONObject(it).optString("phase") == "deleted" })
                    throw CancellationException()
            }
        }
        assertThrows(CancellationException::class.java) { runBlocking { TransferJob.run(spec, stopped) } }
        assertEquals(1, Files.list(source).use { it.count() })
        val next = recovered()
        runBlocking { TransferJob.run(spec, next) }
        assertTrue(next.results.toString(), next.results.all { it.outcome == ItemOutcome.DONE })
        assertFalse(Files.exists(source))
        for (name in listOf("file", "other")) assertEquals("source", Files.readString(dest.resolve("source/$name")))
    }

    @Test fun aHardLinkEditedAfterTheOtherWasDeletedIsKept() {
        val pair = linkedPair()
        FileSystems.register(object : LinkTimesFs(root) {
            override fun delete(location: Location) {
                super.delete(location)
                pair.singleOrNull { Files.exists(it) }?.let { Files.writeString(it, "edited since") }
            }
        })
        val spec = runBlocking { Operations.prepareDelete(listOf(FileSystems.of(source.loc()).stat(source.loc()))) }
        runBlocking { DeleteJob.run(spec, job) }
        assertEquals(listOf(ItemOutcome.DONE, ItemOutcome.FAILED, ItemOutcome.SKIPPED), job.results.map { it.outcome })
        assertEquals("edited since", Files.readString(pair.single { Files.exists(it) }))
    }

    /** The rest of a folder delete goes wrong for the second link in the way [fs] or [ctx] says. */
    private fun deleteOfTheSecondLinkIsRefused(fs: FileSystem, ctx: JobContext = job) {
        FileSystems.register(fs)
        val pair = linkedPair()
        val spec = runBlocking { Operations.prepareDelete(listOf(FileSystems.of(source.loc()).stat(source.loc()))) }
        Thread.sleep(20)
        runBlocking { DeleteJob.run(spec, ctx) }
        assertEquals(listOf(ItemOutcome.DONE, ItemOutcome.FAILED, ItemOutcome.SKIPPED), job.results.map { it.outcome })
        assertEquals(1, pair.count { Files.exists(it) })
    }

    @Test fun aHardLinkEditedWithTheSameLengthAndTimeIsKept() {
        val edited = object : JobContext by job {
            override fun commit(result: ItemResult, vararg paths: List<String>) {
                job.commit(result, *paths)
                if (job.results.size == 1) editKeepingLengthAndTime(Files.list(source).use { it.toList() }.single())
            }
        }
        deleteOfTheSecondLinkIsRefused(LinkTimesFs(root), edited)
        assertEquals("edited", Files.readString(Files.list(source).use { it.toList() }.single()))
    }

    private fun editKeepingLengthAndTime(path: Path) {
        val time = Files.getLastModifiedTime(path)
        Thread.sleep(20)
        assertEquals(6, Files.size(path))
        Files.writeString(path, "edited")
        Files.setLastModifiedTime(path, time)
    }

    @Test fun aHardLinkIsKeptWhenTheLookAfterTheRemovalFails() {
        var removed = false
        deleteOfTheSecondLinkIsRefused(object : LinkTimesFs(root) {
            override fun delete(location: Location) = super.delete(location).also { removed = true }
            override fun stat(location: Location): Entry {
                if (removed) {
                    removed = false
                    throw FsException(FsError.IO, "No answer")
                }
                return super.stat(location)
            }
        })
    }

    @Test fun aHardLinkWithANewOwnerIsKept() {
        var owner = 1
        deleteOfTheSecondLinkIsRefused(object : LinkTimesFs(root) {
            override fun delete(location: Location) = super.delete(location).also { owner = 2 }
            override fun stat(location: Location) = super.stat(location).copy(uid = owner)
        })
    }

    @Test fun aHardLinkRemovedOutsideTheJobStillCountsAsAChange() {
        FileSystems.register(LinkTimesFs(root))
        val (_, other) = linkedPair()
        val spec = runBlocking { Operations.prepareDelete(listOf(FileSystems.of(file.loc()).stat(file.loc()))) }
        Thread.sleep(20)
        Files.delete(other)
        runBlocking { DeleteJob.run(spec, job) }
        assertEquals(ItemOutcome.FAILED, job.results.single().outcome)
        assertTrue(Files.exists(file))
    }

    @Test fun deleteRefusesChangedTargetBetweenConfirmationAndAdmission() {
        val spec = runBlocking { Operations.prepareDelete(listOf(fs.stat(file.loc()))) }
        Files.writeString(file, "a different document")
        runBlocking { DeleteJob.run(spec, job) }
        assertEquals(ItemOutcome.FAILED, job.results.single().outcome)
        assertTrue(Files.exists(file))
    }

    @Test fun cancellationBeforePublicationDoesNotReplaceTheDestination() {
        val target = Files.writeString(dest.resolve("file"), "previous")
        val interrupted = object : JobContext by job {
            override suspend fun checkpoint() {
                if (state.optJSONObject("item0")?.optString("phase") == "verified") throw CancellationException()
            }
        }
        assertThrows(CancellationException::class.java) { runBlocking { TransferJob.run(transfer(file), interrupted) } }
        assertEquals("verified", job.state.getJSONObject("item0").getString("phase"))
        assertEquals("previous", Files.readString(target))
        assertEquals(1, dest.toFile().list()!!.size)
        assertTrue(Files.exists(file))
    }

    @Test fun replacementCapabilityIsRequiredAndTimeLossIsReported() {
        val target = Files.writeString(dest.resolve("file"), "previous")
        FileSystems.register(object : TransferTestFs(root) {
            override fun capabilities(location: Location) =
                super.capabilities(location).copy(recoverableReplace = false, setModified = false)
        })
        runBlocking { TransferJob.run(transfer(file), job) }
        assertEquals(ItemOutcome.FAILED, job.results.single().outcome)
        assertEquals("previous", Files.readString(target))
        val copy = FakeJobContext { _, _ -> ConflictDecision(ConflictChoice.KEEP_BOTH) }
        runBlocking { TransferJob.run(transfer(file, move = false), copy) }
        assertTrue(copy.results.single().message!!.contains("time not preserved"))
    }

    @Test fun failedDirectorySyncDoesNotAuthorizeSourceRemoval() {
        val calls = mutableListOf<Boolean>()
        runBlocking {
            TransferJob.runWithSync(transfer(file), job) { target, parent ->
                syncLocalDestination(target, parent) { _, directory ->
                    calls += directory
                    if (directory) throw FsException(FsError.IO, "sync failed")
                }
            }
        }
        assertEquals(listOf(false, true), calls)
        assertEquals(ItemOutcome.FAILED, job.results.last().outcome)
        assertTrue(Files.exists(file))
        assertEquals("source", Files.readString(dest.resolve("file")))
    }

    @Test fun nativeDirectoryRenameReportsTheWholeSubtreeAsItems() {
        FileSystems.register(object : TransferTestFs(root) {
            override fun capabilities(location: Location) = super.capabilities(location).copy(nativeMove = true)
            override fun move(location: Location, newParent: Location, newName: String) =
                Files.move(source, dest.resolve(newName)).loc()
        })
        var last = ""
        val context = object : JobContext by job {
            override fun progress(bytesDone: Long, bytesTotal: Long?, itemsDone: Int, itemsTotal: Int?, current: String?) {
                last = "$bytesTotal $itemsDone/$itemsTotal"
            }
        }
        runBlocking { TransferJob.run(transfer(source), context) }
        assertEquals("null 2/2", last)
        assertTrue(Files.exists(dest.resolve("source/file")))
    }
}
