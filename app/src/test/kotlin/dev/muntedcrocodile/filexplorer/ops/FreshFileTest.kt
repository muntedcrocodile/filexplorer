// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.Location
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest

/**
 * Android's shared storage shows a change time that is a little too early until the system drops the
 * file from memory. Such a file was not changed, but one that was must still be refused.
 */
class FreshFileTest {
    private val root = TestEnv.init()
    private val from = Files.createDirectory(root.resolve("from"))
    private val to = Files.createDirectory(root.resolve("to"))
    private val storage = SharedStorage().also(FileSystems::register)

    @After fun cleanUp() { root.toFile().deleteRecursively() }

    /** The change times of the files in [from] are what the test says. */
    private inner class SharedStorage : TransferTestFs(root) {
        /** As saved by the storage, and as the system shows them while it keeps the file in memory. */
        val saved = HashMap<Path, Long>()
        val shown = HashMap<Path, Long>()
        var onRead: (Path) -> Unit = {}
        /** Runs after the contents of a source were read. */
        var afterRead: (Path) -> Unit = {}

        private fun path(l: Location) = Path.of((l as Location.Local).path)
        override fun capabilities(location: Location) = super.capabilities(location).copy(nativeMove = false)
        override fun move(location: Location, newParent: Location, newName: String): Location? = null
        override fun stat(location: Location): Entry {
            val path = path(location)
            val entry = super.stat(location)
            val links = Files.getAttribute(path, "unix:nlink", java.nio.file.LinkOption.NOFOLLOW_LINKS) as Int
            return entry.copy(changed = shown[path] ?: saved[path], links = links.toLong())
        }
        override fun openInput(location: Location, offset: Long): InputStream {
            val path = path(location)
            if (path !in saved) return super.openInput(location, offset)
            onRead(path)
            return object : FilterInputStream(super.openInput(location, offset)) {
                override fun read(b: ByteArray, off: Int, len: Int) = `in`.read(b, off, len)
                override fun close() { super.close(); afterRead(path) }
            }
        }
        fun forget() = shown.clear()
    }

    private open class Job(
        val base: FakeJobContext, override val created: Long? = CREATED, var clock: Long = CREATED + 100,
    ) : JobContext by base {
        var elapsed = 0L
        override fun nanoTime() = elapsed * 1_000_000
        override fun elapsedMillis() = elapsed
        override fun currentTimeMillis() = clock
        fun pass(millis: Long) { elapsed += millis; clock += millis }
    }

    private class Stop : CancellationException("Stopped")

    private fun file(name: String, early: Long, at: Long = WRITTEN): Path {
        val file = Files.writeString(from.resolve(name), "contents of $name")
        Files.setLastModifiedTime(file, FileTime.fromMillis(MODIFIED))
        storage.saved[file] = at
        if (early != 0L) storage.shown[file] = at - early
        return file
    }

    /** Same size, and the modification time is put back. Only the change time tells. */
    private fun edit(file: Path, at: Long) {
        Files.writeString(file, Files.readString(file).uppercase())
        Files.setLastModifiedTime(file, FileTime.fromMillis(MODIFIED))
        storage.saved[file] = at
        storage.shown.remove(file)
    }

    private fun sum(file: Path) = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)).joinToString("") { "%02x".format(it) }

    private fun spec(files: List<Path>, move: Boolean) = JSONObject()
        .put("sources", JSONArray(files.map { it.loc().toJson() })).put("dest", to.loc().toJson()).put("move", move)

    private fun run(spec: JSONObject, job: Job) = runBlocking { TransferJob.run(spec, job) }

    /** Runs until the save number [saves] of the job, and returns what a restart would find. Null if it ended before. */
    private fun stopAt(spec: JSONObject, saves: Int, from: FakeJobContext = FakeJobContext()): FakeJobContext? {
        var state = JSONObject(from.state.toString())
        var results = from.results.toList()
        var left = saves
        val job = object : Job(from) {
            private fun saved() {
                state = JSONObject(base.state.toString())
                results = base.results.toList()
                if (--left == 0) throw Stop()
            }
            override fun saveState() = saved()
            override fun saveState(vararg paths: List<String>) = saved()
            override fun commit(result: ItemResult) { base.result(result); saved() }
            override fun commit(result: ItemResult, vararg paths: List<String>) { base.result(result); saved() }
        }
        try { run(spec, job) } catch (_: Stop) { return resumed(state, results) }
        return null
    }

    private fun resumed(state: JSONObject, results: List<ItemResult>) =
        FakeJobContext(recovered = true, state = state).also { it.results.addAll(results) }

    private fun planned(spec: JSONObject) = requireNotNull(stopAt(spec, 1)).also { assertTrue(it.state.has("plan")) }

    private fun Job.refused(message: String) {
        assertEquals("${base.results}", listOf(ItemOutcome.FAILED), base.results.map { it.outcome }.distinct())
        assertTrue("${base.results}", base.results.last().message!!.contains(message))
    }

    @Test fun aResumedCopyTakesFilesWhoseChangeTimeWasCorrected() {
        // A tick of the system clock, and a file closed some time after its last write.
        for (early in listOf(10L, 320L, 60_000L)) for (move in listOf(false, true)) {
            val files = (0 until 300).map { file("$early-$move-$it", if (it % 27 == 4) early else 0) }
            val sums = files.map(::sum)
            val spec = spec(files, move)
            val job = Job(planned(spec))
            storage.forget()
            run(spec, job)
            assertEquals(emptyList<ItemResult>(), job.base.results.filter { it.outcome != ItemOutcome.DONE })
            assertEquals(sums, files.map { sum(to.resolve(it.fileName)) })
            assertEquals(!move, files.any { Files.exists(it) })
        }
    }

    /** Stops a move as soon as its copy is recorded, before the source is removed. */
    private fun copied(spec: JSONObject): FakeJobContext {
        var saves = 0
        while (true) {
            to.toFile().listFiles()!!.forEach { it.delete() }
            val saved = requireNotNull(stopAt(spec, ++saves))
            if (saved.results.isNotEmpty()) return saved
        }
    }

    @Test fun aMoveTakesACorrectionBetweenTheCopyAndTheRemoval() {
        val file = file("file", early = 10)
        val sum = sum(file)
        val spec = spec(listOf(file), move = true)
        val job = Job(copied(spec))
        assertEquals(sum, sum(file))
        storage.forget()
        run(spec, job)
        assertFalse("${job.base.results}", Files.exists(file))
        assertEquals(sum, sum(to.resolve("file")))
    }

    @Test fun anEditAfterTheJobWasCreatedIsRefused() = refusesEdit(CREATED + 1)

    /** Storage can round a time down, so this could be an edit after the plan. */
    @Test fun anEditInTheThreeSecondsBeforeTheJobIsRefused() {
        for (before in listOf(0L, 1L, 2_999L, 3_000L)) refusesEdit(CREATED - before)
    }

    private fun refusesEdit(at: Long) {
        for (move in listOf(false, true)) {
            val file = file("$at-$move", early = 10)
            val spec = spec(listOf(file), move)
            val job = Job(planned(spec))
            edit(file, at)
            val sum = sum(file)
            run(spec, job)
            job.refused("Source changed before copying")
            assertEquals(sum, sum(file))
            assertFalse(Files.exists(to.resolve(file.fileName)))
        }
    }

    @Test fun anEditWhileOrAfterReadingIsRefused() {
        for (move in listOf(false, true)) for (during in listOf(true, false)) {
            val file = file("$move-$during", early = 10)
            val spec = spec(listOf(file), move)
            val job = Job(planned(spec))
            storage.forget()
            // Even a time that would have been old enough. The job already expects another one.
            val hook = { path: Path -> if (path == file) edit(file, WRITTEN + 5_000) }
            if (during) storage.onRead = hook else storage.afterRead = hook
            run(spec, job)
            storage.onRead = {}
            storage.afterRead = {}
            job.refused("Source changed while copying")
            assertEquals("contents of ${file.fileName}".uppercase(), Files.readString(file))
            assertFalse(Files.exists(to.resolve(file.fileName)))
        }
    }

    @Test fun anEditAfterTheLastComparisonKeepsTheSourceOfAMove() {
        for (at in listOf(CREATED + 1, WRITTEN + 5_000)) {
            val file = file("file$at", early = 10)
            val spec = spec(listOf(file), move = true)
            val job = Job(planned(spec))
            storage.forget()
            var reads = 0
            storage.afterRead = { if (it == file && ++reads == 2) edit(file, at) }
            run(spec, job)
            assertEquals(2, reads)
            assertEquals(ItemOutcome.FAILED, job.base.results.last().outcome)
            assertEquals("CONTENTS OF FILE$at", Files.readString(file))
            assertEquals("contents of file$at", Files.readString(to.resolve(file.fileName)))
        }
    }

    /** The clock is wrong in a way the job can't see, so only the contents tell. */
    @Test fun aMoveNeverRemovesContentsThatItDidNotCopy() {
        val file = file("file", early = 10)
        val spec = spec(listOf(file), move = true)
        val saved = copied(spec)
        edit(file, WRITTEN + 5_000)
        val job = Job(saved)
        run(spec, job)
        assertEquals(ItemOutcome.FAILED, job.base.results.last().outcome)
        assertEquals("CONTENTS OF FILE", Files.readString(file))
        assertEquals("contents of file", Files.readString(to.resolve("file")))
    }

    @Test fun aClockThatWasSetBackProvesNothing() {
        fun refuses(name: String, prepare: Job.() -> Unit, later: Job.() -> Unit = {}) {
            val file = file(name, early = 10)
            val spec = spec(listOf(file), move = false)
            val job = object : Job(planned(spec)) {
                var first = true
                // The first checkpoint of the run comes after it has looked at the clock.
                override suspend fun checkpoint() { if (first) { first = false; later() } }
            }
            job.prepare()
            storage.forget()
            run(spec, job)
            job.refused("Source changed before copying")
            assertTrue(name, job.state.getBoolean("clockSetBack"))
            // The clock is right again, but the job remembers.
            val next = Job(resumed(JSONObject(job.state.toString()).put("outcomes", JSONObject()).apply { remove("item0") }, emptyList()))
            run(spec, next)
            next.refused("Source changed before copying")
        }
        refuses("before the job was created", { clock = CREATED - 1 })
        refuses("while it runs", { clock = CREATED + 7_200_000 }, { pass(60_000); clock -= 3_600_000 })
    }

    @Test fun aPlanMadeWhileTheClockIsBehindRemembersIt() {
        val file = file("file", early = 10)
        val spec = spec(listOf(file), move = false)
        val job = object : Job(FakeJobContext(), clock = CREATED - 60_000) {
            override fun saveState() = throw Stop()
        }
        try { run(spec, job) } catch (_: Stop) {}
        assertTrue(job.state.getBoolean("clockSetBack"))
        storage.forget()
        val next = Job(resumed(JSONObject(job.state.toString()), emptyList()))
        run(spec, next)
        next.refused("Source changed before copying")
    }

    @Test fun aJobWithoutACreationTimeAndADeletionStayStrict() {
        val file = file("file", early = 10)
        val spec = spec(listOf(file), move = false)
        val job = Job(planned(spec), created = null)
        storage.forget()
        run(spec, job)
        job.refused("Source changed before copying")

        val other = file("other", early = 10)
        val confirmed = runBlocking { Operations.prepareDelete(listOf(storage.stat(other.loc()))) }
        storage.forget()
        val delete = Job(FakeJobContext())
        runBlocking { DeleteJob.run(confirmed, delete) }
        assertEquals(ItemOutcome.FAILED, delete.base.results.single().outcome)
        assertTrue(Files.exists(other))
    }

    /** Wherever the app dies, the contents exist under the source's or the final name, and a resume ends well or keeps both. */
    @Test fun aJobStoppedAnywhereLosesNothing() {
        for (move in listOf(false, true)) {
            var saves = 1
            var ended = false
            while (!ended) {
                val file = file("$move-$saves", early = 10)
                val sum = sum(file)
                val spec = spec(listOf(file), move)
                val plan = planned(spec)
                storage.forget() // the first time after the plan is the corrected one
                val copy = to.resolve(file.fileName)
                val saved = stopAt(spec, saves, plan)
                assertTrue("$move, $saves", listOf(file, copy).any { Files.exists(it) && sum(it) == sum })
                if (saved == null) ended = true else {
                    val job = Job(saved)
                    run(spec, job)
                    val results = "$move, $saves, ${job.base.results}"
                    // A stop before the stage was recorded can't be continued. That was so before.
                    if (job.base.results.last().outcome == ItemOutcome.DONE) assertEquals(results, sum, sum(copy))
                    else assertEquals(results, sum, sum(file))
                    assertFalse(results, job.base.results.any { it.message.orEmpty().contains("Source changed") })
                    if (!move) assertEquals(results, sum, sum(file))
                }
                saves++
            }
            assertTrue("$move, $saves", saves > 5)
        }
    }

    @Test fun onlyAnOlderChangeTimeOfTheSameFileCounts() {
        val plan = Entry(Location.Local("/x/file"), "file", EntryType.FILE, size = 5, modified = MODIFIED, mode = 432,
            links = 1, uid = 1, gid = 2, device = 3, inode = 4, changed = WRITTEN)
        val now = plan.copy(changed = WRITTEN + 10)
        assertEquals(WRITTEN + 10, plan.olderChange(now, CREATED))
        assertNotNull(plan.olderChange(plan.copy(changed = CREATED - 3_001), CREATED))
        for (other in listOf(
            now.copy(size = 6), now.copy(modified = MODIFIED + 1), now.copy(mode = 1), now.copy(links = 2), now.copy(links = null),
            now.copy(uid = 9), now.copy(gid = 9), now.copy(device = 9), now.copy(inode = 9), now.copy(type = EntryType.SYMLINK),
            now.copy(name = "other"), now.copy(location = Location.Local("/y/file")), now.copy(changed = null),
            now.copy(changed = WRITTEN), now.copy(changed = WRITTEN - 10), now.copy(changed = CREATED - 3_000), now.copy(changed = CREATED + 1),
        )) assertNull("$other", plan.olderChange(other, CREATED))
        for (same in listOf<Entry.() -> Entry>({ copy(links = 2) }, { copy(inode = null) }, { copy(device = null) },
            { copy(type = EntryType.DIRECTORY) }, { copy(location = Location.Remote("id", "/x/file")) }))
            assertNull(same(plan).olderChange(same(now), CREATED))
        assertNull(plan.copy(changed = null).olderChange(now, CREATED))
    }

    private companion object {
        const val CREATED = 1_700_000_000_000L
        const val WRITTEN = CREATED - 270_000
        const val MODIFIED = 1_600_000_000_000L
    }
}
