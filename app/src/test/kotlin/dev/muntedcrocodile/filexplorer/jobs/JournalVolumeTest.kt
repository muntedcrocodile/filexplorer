// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.joinPath
import dev.muntedcrocodile.filexplorer.ops.TransferJob
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/** Counts what a transfer of many small files writes and keeps. Counts, not times, so the host does not matter. */
class JournalVolumeTest {
    @get:Rule val temp = TemporaryFolder()

    /** Local-like storage in memory, with a stable identity for each entry. */
    private class MemoryFs(private val root: String) : FileSystem {
        private val entries = LinkedHashMap<String, Entry>()
        private val contents = HashMap<String, ByteArray>()
        private var nextInode = 100_000L

        init { add(root, EntryType.DIRECTORY) }

        private fun path(location: Location) = (location as Location.Local).path

        fun add(path: String, type: EntryType, data: ByteArray = ByteArray(0)): Location {
            if (path in entries) throw FsException(FsError.EXISTS, "Exists: $path")
            val location = Location.Local(path)
            entries[path] = Entry(location, location.name, type, size = data.size.toLong(), modified = 1_700_000_000_000,
                mode = 420, links = 1, uid = 10_123, gid = 9_997, inode = nextInode++, device = 65_024,
                changed = 1_700_000_000_000)
            if (type == EntryType.FILE) contents[path] = data
            return location
        }

        override fun handles(location: Location) =
            location is Location.Local && (location.path == root || location.path.startsWith("$root/"))
        override fun list(dir: Location): Listing {
            val prefix = path(dir) + "/"
            return Listing(entries.values.filter {
                val path = path(it.location)
                path.startsWith(prefix) && path.indexOf('/', prefix.length) < 0
            })
        }
        override fun stat(location: Location) =
            entries[path(location)] ?: throw FsException(FsError.NOT_FOUND, "Missing: ${path(location)}")
        override fun parent(location: Location) =
            if (path(location) == root) null else Location.Local(path(location).substringBeforeLast('/'))
        override fun child(dir: Location, name: String) = Location.Local(joinPath(path(dir), name))
        override fun capabilities(location: Location) = Capabilities(write = true, rename = true, chmod = true,
            setModified = true, emptyOnlyDelete = true, publishNoReplace = true)
        override fun openInput(location: Location, offset: Long): InputStream =
            contents.getValue(path(location)).inputStream().also { it.skip(offset) }
        override fun openOutput(location: Location): OutputStream = object : ByteArrayOutputStream() {
            override fun close() {
                val data = toByteArray()
                contents[path(location)] = data
                entries[path(location)] = stat(location).copy(size = data.size.toLong())
            }
        }
        override fun createDirectory(dir: Location, name: String) = add(joinPath(path(dir), name), EntryType.DIRECTORY)
        override fun createFile(dir: Location, name: String) = add(joinPath(path(dir), name), EntryType.FILE)
        override fun delete(location: Location) {
            entries.remove(path(location))
            contents.remove(path(location))
        }
        override fun rename(location: Location, newName: String): Location {
            val target = child(Location.Local(path(location).substringBeforeLast('/')), newName)
            if (target.path in entries) throw FsException(FsError.EXISTS, "Exists: $newName")
            entries[target.path] = stat(location).copy(location = target, name = newName)
            contents.remove(path(location))?.let { contents[target.path] = it }
            entries.remove(path(location))
            return target
        }
        override fun publishNoReplace(staged: Location, newName: String) = rename(staged, newName)
        override fun setModified(location: Location, millis: Long): Boolean {
            entries[path(location)] = stat(location).copy(modified = millis)
            return true
        }
        override fun setMode(location: Location, mode: Int) {
            entries[path(location)] = stat(location).copy(mode = mode)
        }
    }

    /** The queue's own journal steps for each checkpoint, without the disk. */
    private class Volume(val record: JobRecord, private val memory: FakeJobContext = FakeJobContext()) : JobContext by memory {
        var writes = 0
        var bytes = 0L
        private fun write() {
            // A low threshold keeps snapshots in proportion at every size, as in a large job.
            val full = record.needsSnapshot(16 * 1024)
            val size = record.entry(full).size
            if (full) {
                record.replaced(size)
                record.replacementSynced()
            } else record.advance(size)
            writes++
            bytes += size
        }
        override fun saveState() {
            record.stage(state)
            write()
        }
        override fun saveState(vararg paths: List<String>) {
            record.stage(state, paths)
            write()
        }
        override fun commit(result: ItemResult, vararg paths: List<String>) {
            memory.results.add(result)
            record.stage(state, paths, result)
            write()
        }
    }

    private fun running(spec: JSONObject = JSONObject()) =
        JobRecord(JobSnapshot(UUID.randomUUID().toString(), "test", "Job", JobStatus.RUNNING), spec)

    /** Transfers one folder of [n] small files. */
    private fun transfer(n: Int, move: Boolean): Volume {
        val fs = MemoryFs("/journal-volume").also(FileSystems::register)
        val source = fs.add("/journal-volume/source", EntryType.DIRECTORY)
        val dest = fs.add("/journal-volume/dest", EntryType.DIRECTORY)
        for (i in 0 until n) fs.add("/journal-volume/source/f${i.toString().padStart(5, '0')}.txt", EntryType.FILE, byteArrayOf(1))
        val spec = JSONObject().put("sources", JSONArray().put(source.toJson())).put("dest", dest.toJson()).put("move", move)
        val job = Volume(running(spec))
        runBlocking { TransferJob.runWithSync(spec, job) { _, _ -> } }
        val results = job.record.snapshot.results
        assertEquals(n + 1, results.count { it.outcome == ItemOutcome.DONE })
        assertEquals(n + 1, results.size)
        return job
    }

    /** Mean characters per file receipt. Item 0 is the folder. */
    private fun receiptChars(job: Volume, n: Int) =
        (1..n).sumOf { job.record.state.getJSONObject("item$it").toString().length } / n

    @Test fun finishedFilesKeepOnlyWhatIsReadAgain() {
        val copy = receiptChars(transfer(1_000, move = false), 1_000)
        assertTrue("$copy characters per copied file", copy <= 60)
        val move = receiptChars(transfer(1_000, move = true), 1_000)
        assertTrue("$move characters per moved file", move <= 400)
    }

    @Test fun eachFileIsSavedOncePerPhaseThatRan() {
        // The plan, then the folder: creating, published, done.
        val folder = 4
        // Per file: writing, copied, publishing, published, done.
        assertEquals(folder + 5 * 1_000, transfer(1_000, move = false).writes)
        // A move also verifies and deletes: verified, deleting, deleted.
        assertEquals(folder + 2 + 8 * 1_000, transfer(1_000, move = true).writes)
    }

    @Test fun bytesWrittenPerFileDoNotGrowWithTheJob() {
        val small = transfer(1_000, move = false).bytes / 1_000.0
        val large = transfer(10_000, move = false).bytes / 10_000.0
        assertTrue("$small bytes per file, then $large", large <= 1.5 * small)
    }

    /** Stands in for a state value and counts how often it is turned into text. */
    private class Probe {
        var encoded = 0
        override fun toString() = "probe".also { encoded++ }
    }

    @Test fun snapshotThatCannotFitIsNeverEncoded() {
        val journal = JobJournal(temp.root, minLogBytes = 256)
        val job = running()
        journal.write(job)
        val file = File(temp.root, "${job.snapshot.id}.json")
        val probe = Probe()
        job.state.put("probe", probe)
        val text = "x".repeat(1024 * 1024) // shared, so the state itself stays small
        for (i in 0 until 32) job.state.put("text$i", text)
        while (!job.needsSnapshot(256)) journal.write(job)
        val before = job.offset
        journal.write(job)
        assertEquals("The change is still appended", file.length(), job.offset)
        assertTrue(job.offset > before)
        assertFalse("Another attempt waits for more log", job.needsSnapshot(256))
        assertEquals(0, probe.encoded)

        // Once the state is small enough, compaction works again.
        for (i in 16 until 32) job.state.remove("text$i")
        while (!job.needsSnapshot(256)) journal.write(job)
        journal.write(job)
        assertEquals(1, probe.encoded)
        assertEquals(file.length(), job.offset)
        assertTrue(job.offset > 16 * text.length)
    }

    @Test fun snapshotEstimateNeverExceedsTheRealSize() {
        val job = running(JSONObject().put("sources", JSONArray().put("/a\"b\\c").put("é漢😀").put("\n\u0001")))
        job.state.put("numbers", JSONArray().put(0).put(-1).put(10).put(Int.MIN_VALUE).put(Long.MIN_VALUE)
                .put(Long.MAX_VALUE).put(1.5))
            .put("other", JSONArray().put(true).put(false).put(JSONObject.NULL).put(JSONObject()).put(JSONArray()))
        job.stage(item = ItemResult("é", ItemOutcome.SKIPPED, "Already \"there\""))
        job.stage(item = ItemResult("plain", ItemOutcome.DONE))
        assertTrue(job.leastSnapshotBytes() <= job.entry(full = true).size)

        val moved = transfer(100, move = true).record
        val real = moved.entry(full = true).size
        assertTrue(moved.leastSnapshotBytes() <= real)
        assertTrue("${moved.leastSnapshotBytes()} of $real", moved.leastSnapshotBytes() > real * 0.95)
    }
}
