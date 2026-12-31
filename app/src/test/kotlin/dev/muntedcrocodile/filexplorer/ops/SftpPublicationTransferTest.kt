// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.Leftovers
import dev.muntedcrocodile.filexplorer.remote.RemoteNotes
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
import java.nio.file.Path

/** Transfers to SFTP servers that publish by hard link, or that cannot guarantee a free name. */
class SftpPublicationTransferTest {
    private val root = TestEnv.init()
    private val from = Files.createDirectory(root.resolve("from"))
    private val to = Files.createDirectory(root.resolve("to"))
    private val source = Files.writeString(from.resolve("a.txt"), "contents")
    private val target = to.resolve("a.txt")
    private val unsure = "Source kept, because FileXplorer could not confirm that the server refuses to replace a file"

    @After fun cleanup() { root.toFile().deleteRecursively() }

    private class Unsure : SftpLikeFs() {
        override fun capabilities(location: Location) = super.capabilities(location).copy(mayOverwrite = true)
    }

    /** Loses the connection or dies after linking the stage to its public name. */
    private class Linking(private val fail: () -> Exception) : SftpLikeFs() {
        var published = 0
        override fun publishNoReplace(staged: Location, newName: String, onCreated: (Entry) -> Unit): Location {
            published++
            val stage = Path.of((staged as Location.Remote).path)
            Files.createLink(stage.resolveSibling(newName), stage)
            throw fail()
        }
    }

    private fun spec(source: Location, dest: Location) = JSONObject()
        .put("sources", JSONArray().put(source.toJson())).put("dest", dest.toJson()).put("move", true)

    private fun names(dir: Path) = Files.list(dir).use { it.toList() }.map { it.fileName.toString() }.sorted()

    /** Refuses every new file, as an SFTP session does where nothing protects an existing one. */
    private class Unprotected : SftpLikeFs() {
        val refusal = "No file was changed. This server can't protect existing files from being overwritten"
        override fun checkNewFile(target: Location) = throw FsException(FsError.UNSUPPORTED, refusal)
        override fun createFile(dir: Location, name: String) = throw FsException(FsError.UNSUPPORTED, refusal)
    }

    /** Creates no stage, but the check before it leaves a file whose name only the error tells. */
    private class Untidy : SftpLikeFs() {
        override fun createFile(dir: Location, name: String) =
            throw FsException(FsError.DISCONNECTED, "The connection was lost. Test files may remain: /d/.fx-probe-1")
    }

    @Test fun aRefusedCopySaysThatNothingChangedAndNamesNoStage() {
        FileSystems.register(TransferTestFs(root))
        val fs = Unprotected().also(FileSystems::register)
        val job = FakeJobContext()
        runBlocking { TransferJob.run(spec(source.loc(), fs.at(to)), job) }
        val result = job.results.last()
        assertEquals(ItemOutcome.FAILED, result.outcome)
        assertEquals(fs.refusal, result.message)
        assertEquals(emptyList<String>(), names(to))
        assertEquals("contents", Files.readString(source))
    }

    @Test fun cancelDuringTheCheckLeavesNoStageToLookFor() {
        FileSystems.register(TransferTestFs(root))
        var cancelled = false
        val fs = object : SftpLikeFs() {
            override fun checkNewFile(target: Location) { cancelled = true }
        }.also(FileSystems::register)
        val state = JSONObject()
        val job = object : JobContext by FakeJobContext(state = state) {
            override suspend fun checkpoint() { if (cancelled) throw CancellationException("Cancellation requested") }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking { TransferJob.run(spec(source.loc(), fs.at(to)), job) }
        }
        assertTrue(cancelled)
        assertFalse("$state", ".fx-stage-" in state.toString())
        assertEquals(emptyList<String>(), names(to))
    }

    @Test fun aCopyNamesFilesThatTheCheckCouldNotRemove() {
        FileSystems.register(TransferTestFs(root))
        val note = "Test files may remain: /d/.fx-probe-1"
        val fs = object : SftpLikeFs() {
            override fun checkNewFile(target: Location) = RemoteNotes.tell(note)
        }.also(FileSystems::register)
        val job = FakeJobContext()
        runBlocking { TransferJob.run(spec(source.loc(), fs.at(to)), job) }
        val result = job.results.first { note in it.message.orEmpty() }
        assertEquals(ItemOutcome.DONE, result.outcome)
        assertEquals("contents", Files.readString(target))
    }

    @Test fun cancelDuringTheCheckStillNamesFilesThatRemain() {
        FileSystems.register(TransferTestFs(root))
        var cancelled = false
        val note = "Test files may remain: /d/.fx-probe-1"
        val fs = object : SftpLikeFs() {
            override fun checkNewFile(target: Location) { RemoteNotes.tell(note); cancelled = true }
        }.also(FileSystems::register)
        val results = FakeJobContext()
        val job = object : JobContext by results {
            override suspend fun checkpoint() { if (cancelled) throw CancellationException("Cancellation requested") }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking { TransferJob.run(spec(source.loc(), fs.at(to)), job) }
        }
        assertTrue("${results.results}", results.results.any { note in it.message.orEmpty() })
        assertEquals(emptyList<String>(), names(to))
    }

    @Test fun aFailedStageKeepsTheReasonInItsResult() {
        FileSystems.register(TransferTestFs(root))
        val fs = Untidy().also(FileSystems::register)
        val job = FakeJobContext()
        runBlocking { TransferJob.run(spec(source.loc(), fs.at(to)), job) }
        val result = job.results.last()
        assertEquals(ItemOutcome.FAILED, result.outcome)
        assertTrue("${result.message}", "/d/.fx-probe-1" in result.message.orEmpty())
        assertTrue("${result.message}", ".fx-stage-" in result.message.orEmpty())
    }

    @Test fun aMoveBetweenServersKeepsItsSourceWithoutTheServersGuarantee() {
        val fs = Unsure().also(FileSystems::register)
        val job = FakeJobContext()
        runBlocking { TransferJob.run(spec(fs.at(source), fs.at(to)), job) }
        assertEquals("contents", Files.readString(source))
        assertEquals("contents", Files.readString(target))
        val result = job.results.last()
        assertEquals(ItemOutcome.DONE, result.outcome)
        assertTrue("${result.message}", result.message.orEmpty().contains(unsure))
    }

    @Test fun aKeptFileKeepsItsFolderToo() {
        val fs = Unsure().also(FileSystems::register)
        val job = FakeJobContext()
        runBlocking { TransferJob.run(spec(fs.at(from), fs.at(to)), job) }
        assertEquals("contents", Files.readString(source))
        assertEquals("contents", Files.readString(to.resolve("from/a.txt")))
        assertTrue("${job.results}", job.results.last { it.name == "from" }.message.orEmpty().contains("Source folder kept"))
        assertTrue("${job.results}", job.results.none { it.outcome == ItemOutcome.FAILED })
    }

    @Test fun otherMovesStillRemoveTheirSource() {
        FileSystems.register(TransferTestFs(root))
        val sure = SftpLikeFs().also(FileSystems::register)
        val unsure = Unsure().also(FileSystems::register)
        for ((source, dest) in listOf(sure.at(source) to sure.at(to), source.loc() to unsure.at(to))) {
            Files.writeString(this.source, "contents")
            Files.deleteIfExists(target)
            val job = FakeJobContext()
            runBlocking { TransferJob.run(spec(source, dest), job) }
            assertFalse("${job.results}", Files.exists(this.source))
            assertEquals("contents", Files.readString(target))
        }
    }

    @Test fun aConnectionLostBetweenLinkAndRemovalStillFinishesTheMove() {
        FileSystems.register(TransferTestFs(root))
        val fs = Linking { FsException(FsError.DISCONNECTED, "The connection was lost") }.also(FileSystems::register)
        val job = FakeJobContext()
        runBlocking { TransferJob.run(spec(source.loc(), fs.at(to)), job) }
        assertEquals("${job.results}", ItemOutcome.DONE, job.results.last().outcome)
        assertEquals(listOf("a.txt"), names(to))
        assertEquals("contents", Files.readString(target))
        assertFalse(Files.exists(source))
        assertEquals(1, fs.published)
    }

    private fun dieAfterLinking(fs: SftpLikeFs): Pair<JSONObject, FakeJobContext> {
        FileSystems.register(TransferTestFs(root))
        FileSystems.register(fs)
        val spec = spec(source.loc(), fs.at(to))
        val job = FakeJobContext()
        assertThrows(CancellationException::class.java) { runBlocking { TransferJob.run(spec, job) } }
        assertEquals(2, names(to).size)
        return spec to FakeJobContext(recovered = true, state = JSONObject(job.state.toString()))
    }

    @Test fun cancellationAfterClaimingANameReportsTheEmptyFileAndTheStage() {
        val fs = object : SftpLikeFs() {
            override fun publishNoReplace(staged: Location, newName: String, onCreated: (Entry) -> Unit): Location {
                Files.createFile(to.resolve(newName))
                throw CancellationException("Stopped before rename")
            }
        }
        val (spec, next) = dieAfterLinking(fs)
        for (lookup in listOf(Leftovers.UNKNOWN, Leftovers.STORAGE)) {
            val message = Leftovers.find(spec, next.state, emptyList(), lookup).single().message.orEmpty()
            assertTrue(message, "a.txt" in message && ".fx-stage-" in message)
        }
        assertEquals(0L, Files.size(target))
        assertEquals("contents", Files.readString(source))
    }

    @Test fun recoveryAcceptsAStageAndItsPublishedNameAsOneFile() {
        val fs = Linking { CancellationException("died") }
        val (spec, next) = dieAfterLinking(fs)
        runBlocking { TransferJob.run(spec, next) }
        assertEquals("${next.results}", ItemOutcome.DONE, next.results.last().outcome)
        assertEquals(listOf("a.txt"), names(to))
        assertEquals("contents", Files.readString(target))
        assertFalse(Files.exists(source))
        assertEquals(1, fs.published)
    }

    @Test fun recoveryKeepsAFileThatOnlyLooksLikeThePublishedOne() {
        val (spec, next) = dieAfterLinking(Linking { CancellationException("died") })
        // Another program replaced the published name with a file of the same size and time.
        val time = Files.getLastModifiedTime(target)
        Files.delete(target)
        Files.writeString(target, "CONTENTS")
        Files.setLastModifiedTime(target, time)
        runBlocking { TransferJob.run(spec, next) }
        assertEquals(ItemOutcome.FAILED, next.results.last().outcome)
        assertEquals("CONTENTS", Files.readString(target))
        assertEquals("contents", Files.readString(source))
        assertEquals(2, names(to).size)
    }
}
