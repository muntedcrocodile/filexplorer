// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.fs.Entry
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
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/** One folder reached under two names, on storage that reports no identity. */
class AliasedTransferTest {
    private val root = TestEnv.init()
    private val home = Files.createDirectories(root.resolve("real/home"))
    private val photos = Files.createDirectory(home.resolve("photos"))
    private val file = write(photos.resolve("a.jpg"), "the only copy")
    /** link/home is home. The link itself is never the chosen destination. */
    private val alias = Files.createSymbolicLink(root.resolve("link"), Path.of("real")).resolve("home")
    private val sameItem = "Source and destination refer to the same item. Choose a different folder."

    @After fun cleanup() { root.toFile().deleteRecursively() }

    private fun write(path: Path, text: String): Path {
        Files.writeString(path, text)
        return Files.setLastModifiedTime(path, FileTime.fromMillis(1_600_000_000_000))
    }

    private fun spec(source: Location, dest: Location, move: Boolean = true) = JSONObject()
        .put("sources", JSONArray().put(source.toJson())).put("dest", dest.toJson()).put("move", move)

    private fun answer(choice: ConflictChoice) = FakeJobContext { _, _ -> ConflictDecision(choice, applyToAll = true) }

    private fun transfer(source: Location, dest: Location, move: Boolean = true, job: FakeJobContext = answer(ConflictChoice.REPLACE)) =
        job.also { runBlocking { TransferJob.run(spec(source, dest, move), it) } }

    private fun names(dir: Path) = Files.list(dir).use { it.toList() }.map { it.fileName.toString() }.sorted()

    private fun FakeJobContext.last(name: String) = results.last { it.name == name }

    @Test fun replacingAFileWithItselfKeepsItAndFails() {
        for (move in listOf(true, false)) for (times in listOf(true, false)) {
            val fs = SftpLikeFs(times).also(FileSystems::register)
            val inode = Files.getAttribute(file, "unix:ino")
            val job = transfer(fs.at(file), fs.at(alias.resolve("photos")), move)
            assertEquals("the only copy", Files.readString(file))
            assertEquals(inode, Files.getAttribute(file, "unix:ino"))
            assertEquals(listOf("a.jpg"), names(photos))
            assertEquals(ItemResult("a.jpg", ItemOutcome.FAILED, sameItem), job.results.single())
        }
    }

    @Test fun twoProfilesOrProtocolsForOneFolderCannotReplaceAFileWithItself() {
        Remote.init(ConnectionStore(root.resolve("profiles").toFile(), root.resolve("secrets").toFile(), null))
        val from = SftpLikeFs().also(FileSystems::register)
        val to = SftpLikeFs().also(FileSystems::register)
        val job = transfer(from.at(file), to.at(photos))
        assertEquals("the only copy", Files.readString(file))
        assertEquals(listOf("a.jpg"), names(photos))
        assertEquals(ItemResult("a.jpg", ItemOutcome.FAILED, sameItem), job.results.single())
    }

    @Test fun anUnreadableSourceAlsoPutsTheOriginalBack() {
        val source = write(root.resolve("a.jpg"), "new")
        val fs = object : SftpLikeFs() {
            override fun stat(location: Location): Entry {
                if (location == at(source) && !Files.exists(file)) throw FsException(FsError.IO, "Connection lost")
                return super.stat(location)
            }
        }
        FileSystems.register(fs)
        val job = transfer(fs.at(source), fs.at(photos))
        assertEquals("the only copy", Files.readString(file))
        assertEquals("new", Files.readString(source))
        assertEquals(listOf("a.jpg"), names(photos))
        assertEquals(ItemResult("a.jpg", ItemOutcome.FAILED, "Connection lost"), job.results.single())
    }

    @Test fun anOrdinaryReplaceStillMovesTheFile() {
        val source = write(root.resolve("a.jpg"), "new")
        val fs = SftpLikeFs().also(FileSystems::register)
        val job = transfer(fs.at(source), fs.at(photos))
        assertEquals("new", Files.readString(file))
        assertFalse(Files.exists(source))
        assertEquals(listOf("a.jpg"), names(photos))
        assertEquals(ItemOutcome.DONE, job.results.single().outcome)
    }

    @Test fun keepBothInTheSameFolderKeepsTheContents() {
        val fs = SftpLikeFs().also(FileSystems::register)
        transfer(fs.at(file), fs.at(alias.resolve("photos")), job = answer(ConflictChoice.KEEP_BOTH))
        assertEquals(listOf("a (1).jpg"), names(photos))
        assertEquals("the only copy", Files.readString(photos.resolve("a (1).jpg")))
    }

    @Test fun mergingAFolderIntoItselfKeepsEverything() {
        for (times in listOf(true, false)) {
            write(photos.resolve("b.jpg"), "second")
            Files.createDirectories(photos.resolve("empty/nested"))
            val fs = SftpLikeFs(times).also(FileSystems::register)
            val job = transfer(fs.at(photos), fs.at(alias))
            assertEquals(listOf("a.jpg", "b.jpg", "empty"), names(photos))
            assertEquals("the only copy", Files.readString(file))
            assertEquals("second", Files.readString(photos.resolve("b.jpg")))
            assertTrue(Files.isDirectory(photos.resolve("empty/nested")))
            assertEquals(ItemOutcome.FAILED, job.last("photos/a.jpg").outcome)
            assertEquals(ItemOutcome.FAILED, job.last("photos/b.jpg").outcome)
            assertTrue(job.last("photos/empty/nested").message!!.startsWith("Source folder kept"))
            assertTrue(job.last("photos/empty").message!!.startsWith("Source folder kept"))
        }
    }

    @Test fun replacingEveryFileOfAFolderWithItselfKeepsTheirContents() {
        val files = mapOf("a.jpg" to "the only copy", "b.jpg" to "second", "c.jpg" to "third ".repeat(20_000))
        for ((name, text) in files) write(photos.resolve(name), text)
        fun contents() = names(photos).associateWith { Files.readString(photos.resolve(it)) }
        fun inodes() = names(photos).associateWith { Files.getAttribute(photos.resolve(it), "unix:ino") }
        val before = inodes()
        for (move in listOf(true, false)) for (times in listOf(true, false)) {
            val fs = SftpLikeFs(times).also(FileSystems::register)
            val job = transfer(fs.at(photos), fs.at(alias), move)
            assertEquals(files, contents())
            assertEquals(before, inodes())
            for (name in files.keys) assertEquals(ItemResult("photos/$name", ItemOutcome.FAILED, sameItem),
                job.results.single { it.name == "photos/$name" })
        }
    }

    @Test fun mergingAnEmptyFolderIntoItselfKeepsIt() {
        Files.delete(file)
        val fs = SftpLikeFs().also(FileSystems::register)
        val job = transfer(fs.at(photos), fs.at(alias))
        assertTrue(Files.isDirectory(photos))
        assertEquals("Source folder kept. It and the destination folder are both empty and may be the same folder.",
            job.results.single().message)
    }

    @Test fun anOrdinaryMergeStillRemovesItsSourceFolders() {
        write(Files.createDirectory(photos.resolve("sub")).resolve("c.jpg"), "third")
        Files.createDirectory(photos.resolve("new"))
        val other = Files.createDirectories(root.resolve("other/photos/sub"))
        val fs = SftpLikeFs().also(FileSystems::register)
        val job = transfer(fs.at(photos), fs.at(root.resolve("other")))
        assertFalse(Files.exists(photos))
        assertEquals("third", Files.readString(other.resolve("c.jpg")))
        assertEquals("the only copy", Files.readString(other.resolveSibling("a.jpg")))
        assertTrue(Files.isDirectory(other.resolveSibling("new")))
        assertTrue(job.results.none { it.outcome == ItemOutcome.FAILED })
    }

    @Test fun anUnlistableDestinationNeverAuthorisesFolderRemoval() {
        Files.delete(file)
        val fs = object : SftpLikeFs() {
            override fun list(dir: Location) = super.list(dir).copy(complete = dir != at(alias.resolve("photos")))
        }
        FileSystems.register(fs)
        val job = transfer(fs.at(photos), fs.at(alias))
        assertTrue(Files.isDirectory(photos))
        assertEquals(ItemOutcome.FAILED, job.results.last().outcome)
    }

    /** Stops at the [cut]th durable write, keeping exactly what was written. Null if the job ended first. */
    private fun interrupt(spec: JSONObject, cut: Int, worker: FakeJobContext = answer(ConflictChoice.REPLACE)): FakeJobContext? {
        var writes = 0
        var saved: FakeJobContext? = null
        val job = object : JobContext by worker {
            private fun persisted() {
                if (saved != null) throw CancellationException()
                if (++writes < cut) return
                saved = FakeJobContext(recovered = true, state = JSONObject(state.toString())) { _, _ -> error("Asked again") }
                    .also { it.results.addAll(worker.results) }
                throw CancellationException()
            }
            override fun saveState() = persisted()
            override fun saveState(vararg paths: List<String>) = persisted()
            override fun commit(result: ItemResult) { worker.commit(result); persisted() }
            override fun commit(result: ItemResult, vararg paths: List<String>) { worker.commit(result, *paths); persisted() }
        }
        try { runBlocking { TransferJob.run(spec, job) } } catch (_: CancellationException) { }
        return saved
    }

    @Test fun resumingAfterAnyInterruptionNeverLosesTheOnlyCopy() {
        var cut = 1
        while (true) {
            val fs = SftpLikeFs().also(FileSystems::register)
            val spec = spec(fs.at(file), fs.at(alias.resolve("photos")))
            val next = interrupt(spec, cut)
            if (next != null) runCatching { runBlocking { TransferJob.run(spec, next) } }
            val kept = Files.list(photos).use { it.toList() }.filter { !it.fileName.toString().startsWith(".fx-stage-") }
            assertEquals("cut $cut", 1, kept.size)
            assertEquals("cut $cut", "the only copy", Files.readString(kept.single()))
            if (kept.single() != file) {
                // A rollback that may still be in flight is reported, never repeated.
                assertTrue("cut $cut", next!!.results.last().message!!.contains(kept.single().fileName.toString()))
            }
            photos.toFile().listFiles()!!.forEach { it.delete() }
            write(file, "the only copy")
            if (next == null) break
            cut++
        }
        assertTrue("Only $cut steps", cut > 5)
    }

    /** Behaves as versions that did not look at the source while the original was away. */
    private class Unchecked : SftpLikeFs() {
        var dieAfterBackup = false
        override fun replaceRecoverably(
            staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
            verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?,
            beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
        ): Location {
            if (dieAfterBackup) {
                rename(expected.location, backupName)
                throw CancellationException()
            }
            return super.replaceRecoverably(staged, expected, backupName, expectedStage, null, verifyPublished, beforeRollback, onCommitted)
        }
    }

    @Test fun aReceiptFromAnEarlierVersionNeverAuthorisesRemoval() {
        val fs = Unchecked().also(FileSystems::register)
        val spec = spec(fs.at(file), fs.at(alias.resolve("photos")))
        var published = 0
        var cut = 1
        while (true) {
            val next = interrupt(spec, cut++) ?: break
            val receipt = next.state.optJSONObject("item0")
            if (receipt?.optString("phase") == "published") {
                published++
                assertFalse(receipt.has("distinct"))
                runBlocking { TransferJob.run(spec, next) }
                assertEquals("the only copy", Files.readString(file))
                assertEquals(ItemOutcome.FAILED, next.results.last().outcome)
                assertTrue(next.results.last().message!!.contains("may be the same file"))
            }
            photos.toFile().listFiles()!!.forEach { it.delete() }
            write(file, "the only copy")
        }
        assertTrue(published > 0)
        assertEquals("the only copy", Files.readString(file))
    }

    @Test fun deathWhileTheOriginalIsAwayRestoresItOnResume() {
        val fs = Unchecked().also(FileSystems::register)
        fs.dieAfterBackup = true
        val spec = spec(fs.at(file), fs.at(alias.resolve("photos")))
        val job = answer(ConflictChoice.REPLACE)
        assertThrows(CancellationException::class.java) { runBlocking { TransferJob.run(spec, job) } }
        assertFalse(Files.exists(file))
        val next = FakeJobContext(recovered = true, state = JSONObject(job.state.toString()))
        runBlocking { TransferJob.run(spec, next) }
        assertEquals("the only copy", Files.readString(file))
        assertEquals(ItemOutcome.FAILED, next.results.single().outcome)
    }
}
