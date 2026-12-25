// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.InvalidCheckpoint
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.JobJournal
import dev.muntedcrocodile.filexplorer.jobs.JobRecord
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import dev.muntedcrocodile.filexplorer.jobs.Transfer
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
import java.security.MessageDigest
import java.util.UUID

/** Restarts from a real journal file whose finished receipts are trimmed, or were written in full by an earlier version. */
class TrimmedReceiptTest {
    private val root = TestEnv.init()
    private val journal = JobJournal(root.resolve("jobs").toFile())
    private val source = Files.createDirectory(root.resolve("source"))
    private val dest = Files.createDirectory(root.resolve("dest"))
    private val fs = MortalFs(root).also(FileSystems::register)
    private val names = listOf("a", "b", "c")
    private val sourceKept = "Source kept, because it may be the same file under another address"

    @After fun cleanup() { root.toFile().deleteRecursively() }

    /** A dead process removes nothing, so its stage is still there for the next one. */
    private class MortalFs(root: Path) : TransferTestFs(root) {
        var dead = false
        override fun delete(location: Location) {
            if (dead) throw FsException(FsError.IO, "Process died")
            super.delete(location)
        }
    }

    /** Writes real scoped changes to the journal and dies once [stop] accepts a durable write. */
    private inner class Worker(
        private val record: JobRecord, private val stop: (Int) -> Boolean, private val memory: FakeJobContext,
    ) : JobContext by memory {
        private var writes = 0
        private fun write() {
            journal.write(record)
            if (stop(++writes)) {
                fs.dead = true
                throw CancellationException("Process died")
            }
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

    private fun submit(sources: List<Location>, to: Location, move: Boolean): JobRecord {
        val spec = JSONObject().put("sources", JSONArray(sources.map { it.toJson() }))
            .put("dest", to.toJson()).put("move", move)
        return JobRecord(JobSnapshot(UUID.randomUUID().toString(), TransferJob.kind, "Test", JobStatus.RUNNING), spec)
            .also(journal::write)
    }

    /** Runs the job from what its record holds. False when it died first. */
    private fun run(record: JobRecord, stop: (Int) -> Boolean = { false }): Boolean {
        val memory = FakeJobContext(recovered = record.state.length() != 0, state = JSONObject(record.state.toString())) { _, _ ->
            ConflictDecision(ConflictChoice.REPLACE)
        }
        memory.results.addAll(record.snapshot.results)
        return try {
            runBlocking { TransferJob.run(record.spec, Worker(record, stop, memory)) }
            true
        } catch (_: CancellationException) {
            false
        } finally {
            fs.dead = false
        }
    }

    private fun saved() = journal.load().single()
    private fun list(dir: Path) = dir.toFile().list()!!.sorted()
    private fun JSONObject.fields() = keys().asSequence().toSet()
    private fun JobRecord.receipt(i: Int) = state.getJSONObject("item$i")

    private fun write(name: String) = Files.writeString(source.resolve(name), "contents of $name")

    private fun reset(record: JobRecord) {
        journal.remove(record.snapshot.id)
        for (dir in listOf(source, dest)) dir.toFile().listFiles()!!.forEach { it.deleteRecursively() }
    }

    /** Returns how many sources were kept because the process died around their deletion. */
    private fun restartAfterEveryWrite(move: Boolean): Int {
        val fields = if (move) setOf("name", "phase", "final", "hash") else setOf("name", "phase")
        var interruptedDeletions = 0
        var cut = 0
        do {
            cut++
            val files = names.map(::write)
            val finished = run(submit(files.map { it.loc() }, dest.loc(), move)) { it == cut }
            val state = saved().state
            val outcomes = state.optJSONObject("outcomes") ?: JSONObject()
            for (key in outcomes.keys()) {
                assertEquals("cut $cut", "DONE", outcomes.getString(key))
                assertEquals("cut $cut", fields, state.getJSONObject("item$key").fields())
            }
            // Every restart checks all receipts again before it touches anything.
            repeat(2) { assertTrue("cut $cut", run(saved())) }
            val results = saved().snapshot.results
            for ((name, file) in names.zip(files)) {
                assertEquals("cut $cut", "contents of $name", Files.readString(dest.resolve(name)))
                val last = results.last { it.name == name }
                if (last.outcome == ItemOutcome.FAILED) {
                    assertTrue("cut $cut: ${last.message}", last.message!!.contains("Interrupted deletion"))
                    assertTrue("cut $cut", Files.exists(file))
                    interruptedDeletions++
                } else assertEquals("cut $cut", !move, Files.exists(file))
            }
            assertEquals("cut $cut", names, list(dest))
            reset(saved())
        } while (!finished)
        assertTrue("Only $cut writes", cut > 15)
        return interruptedDeletions
    }

    @Test fun copyRestartsAfterEveryWrite() = assertEquals(0, restartAfterEveryWrite(move = false))
    @Test fun moveRestartsAfterEveryWrite() = assertEquals(names.size, restartAfterEveryWrite(move = true))

    @Test fun replacedFileKeepsTheProofItsSourceRemovalNeeds() {
        val file = write("a")
        Files.writeString(dest.resolve("a"), "old")
        val record = submit(listOf(file.loc()), dest.loc(), move = true)
        assertFalse(run(record) { record.state.optJSONObject("outcomes")?.has("0") == true })
        assertTrue(Files.exists(file))
        val receipt = saved().receipt(0)
        assertEquals("published", receipt.getString("phase"))
        assertEquals(setOf("name", "phase", "final", "hash", "replace"), receipt.fields())
        assertEquals(setOf("location", "name", "type"), receipt.getJSONObject("replace").fields())
        assertTrue(run(saved()))
        assertFalse(Files.exists(file))
        assertEquals("contents of a", Files.readString(dest.resolve("a")))
        assertEquals(listOf("a"), list(dest))
        assertEquals(ItemOutcome.DONE, saved().snapshot.results.single().outcome)
    }

    /** Such a receipt is finished although its source stays, so a restart must neither refuse it nor remove the source. */
    @Test fun trimmedReceiptOfAKeptSourceSurvivesRestarts() {
        val remote = SftpLikeFs().also(FileSystems::register)
        val files = names.map(::write)
        Files.writeString(dest.resolve("a"), "old")
        val record = submit(files.map(remote::at), remote.at(dest), move = true)
        assertFalse(run(record) { record.state.optJSONObject("outcomes")?.has("0") == true })
        val receipt = saved().receipt(0)
        assertEquals("retained", receipt.getString("phase"))
        assertEquals(setOf("name", "phase", "final", "hash", "replace"), receipt.fields())
        for (key in listOf("name", "final", "hash", "replace")) refuses(saved()) { it.remove(key) }
        repeat(2) { assertTrue(run(saved())) }
        assertEquals(listOf("a"), list(source))
        assertEquals(names, list(dest))
        for (name in names) assertEquals("contents of $name", Files.readString(dest.resolve(name)))
        assertEquals("retained", saved().receipt(0).getString("phase"))
        val results = saved().snapshot.results
        assertTrue(results.all { it.outcome == ItemOutcome.DONE })
        assertTrue(results.last { it.name == "a" }.message!!.contains(sourceKept))
    }

    /** The source stays for another reason, so nothing was replaced. */
    @Test fun trimmedReceiptOfACopyWithAnUnsureNameSurvivesRestarts() {
        val remote = object : SftpLikeFs() {
            override fun capabilities(location: Location) = super.capabilities(location).copy(mayOverwrite = true)
        }.also(FileSystems::register)
        val files = names.map(::write)
        val record = submit(files.map(remote::at), remote.at(dest), move = true)
        assertFalse(run(record) { record.state.optJSONObject("outcomes")?.has("0") == true })
        val receipt = saved().receipt(0)
        assertEquals("retained", receipt.getString("phase"))
        assertEquals(setOf("name", "phase", "final", "hash", "nameUnsure"), receipt.fields())
        for (key in listOf("name", "final", "hash", "nameUnsure")) refuses(saved()) { it.remove(key) }
        refuses(saved()) { it.put("nameUnsure", false) }
        refuses(saved()) { it.put("phase", "published") }
        repeat(2) { assertTrue(run(saved())) }
        assertEquals(names, list(source))
        assertEquals(names, list(dest))
        for (name in names) assertEquals("contents of $name", Files.readString(dest.resolve(name)))
        assertTrue(saved().snapshot.results.all { it.outcome == ItemOutcome.DONE })
    }

    @Test fun trimmedReceiptStillStopsASourceOrCopyThatChanged() {
        for (changed in listOf(source, dest)) {
            val file = write("a")
            val record = submit(listOf(file.loc()), dest.loc(), move = true)
            assertFalse(run(record) { record.state.optJSONObject("outcomes")?.has("0") == true })
            Files.writeString(changed.resolve("a"), "edited while the app was closed")
            assertTrue(run(saved()))
            assertTrue(Files.exists(file))
            assertEquals(ItemOutcome.FAILED, saved().snapshot.results.last().outcome)
            reset(saved())
        }
    }

    /** An [Entry] exactly as earlier versions wrote it. */
    private fun full(e: Entry) = JSONObject().put("location", e.location.toJson()).put("name", e.name)
        .put("type", e.type.name).put("size", e.size).put("modified", e.modified).put("mode", e.mode)
        .put("smbWriteTime", e.smbWriteTime).put("smbChangeTime", e.smbChangeTime)
        .put("device", e.device).put("inode", e.inode).put("changed", e.changed).put("etag", e.etag)
        .put("target", e.linkTarget).put("links", e.links).put("uid", e.uid).put("gid", e.gid)

    private fun oldReceipt(name: String, replaced: Boolean): JSONObject {
        val final = fs.stat(dest.resolve(name).loc())
        val stageName = ".fx-stage-${UUID.randomUUID()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(dest.resolve(name)))
        val receipt = JSONObject().put("name", name).put("phase", "published").put("stageName", stageName)
            .put("stage", full(final.copy(location = dest.resolve(stageName).loc(), name = stageName)))
            .put("hash", Transfer.hex(digest)).put("final", full(final))
        if (replaced) receipt.put("replace", full(final.copy(inode = 1L, size = 3L)))
            .put("backup", ".fx-backup-${UUID.randomUUID()}").put("created", full(final)).put("distinct", true)
        return receipt
    }

    /** Two files finished by an earlier version, the second as a replacement, and one still to do. */
    private fun oldJob(move: Boolean, sources: FileSystem = fs, at: (Path) -> Location = { it.loc() }): JobRecord {
        val files = names.map { at(write(it)) }
        for (name in names.take(2)) Files.copy(source.resolve(name), dest.resolve(name))
        val spec = JSONObject().put("sources", JSONArray(files.map { it.toJson() }))
            .put("dest", dest.loc().toJson()).put("move", move)
        val state = JSONObject()
            .put("plan", JSONArray(files.map { full(sources.stat(it)).put("parent", -1) }))
            .put("destination", full(fs.stat(dest.loc())))
            .put("outcomes", JSONObject().put("0", "DONE").put("1", "DONE"))
            .put("item0", oldReceipt("a", replaced = false)).put("item1", oldReceipt("b", replaced = true))
        val snapshot = JobSnapshot(UUID.randomUUID().toString(), TransferJob.kind, "Test", JobStatus.RUNNING,
            results = names.take(2).map { ItemResult(it, ItemOutcome.DONE) })
        return JobRecord(snapshot, spec, state).also(journal::write)
    }

    @Test fun jobsFromAnEarlierVersionFinish() {
        for (move in listOf(true, false)) {
            oldJob(move)
            repeat(2) { assertTrue(run(saved())) }
            for (name in names) {
                assertEquals("contents of $name", Files.readString(dest.resolve(name)))
                assertEquals(!move, Files.exists(source.resolve(name)))
            }
            assertEquals(names, list(dest))
            assertTrue(saved().snapshot.results.all { it.outcome == ItemOutcome.DONE })
            // Full receipts stay as they were. Only files finished by this version are trimmed.
            assertTrue(saved().receipt(0).has("stage") && saved().receipt(1).has("created"))
            assertFalse(saved().receipt(2).has("stage"))
            reset(saved())
        }
    }

    /** An earlier version marked the receipt "distinct", which no longer authorises a removal. */
    @Test fun replacementFromAServerFinishedByAnEarlierVersionKeepsItsSource() {
        val remote = SftpLikeFs().also(FileSystems::register)
        oldJob(move = true, remote, remote::at)
        assertTrue(saved().receipt(1).getBoolean("distinct"))
        repeat(2) { assertTrue(run(saved())) }
        assertEquals(listOf("b"), list(source))
        assertEquals(names, list(dest))
        assertEquals("retained", saved().receipt(1).getString("phase"))
        val results = saved().snapshot.results
        assertTrue(results.all { it.outcome == ItemOutcome.DONE })
        assertTrue(results.last { it.name == "b" }.message!!.contains(sourceKept))
    }

    private fun refuses(record: JobRecord, damage: (JSONObject) -> Unit) {
        val state = JSONObject(record.state.toString()).also { damage(it.getJSONObject("item0")) }
        val next = FakeJobContext(recovered = true, state = state)
        next.results.addAll(record.snapshot.results)
        val failure = assertThrows(FsException::class.java) { runBlocking { TransferJob.run(record.spec, next) } }
        assertTrue(failure.cause is InvalidCheckpoint)
        assertEquals(names, list(source))
    }

    @Test fun partlyMissingReceiptsAreStillDamaged() {
        val old = oldJob(move = true)
        for (key in listOf("stage", "stageName", "hash", "final")) refuses(old) { it.remove(key) }
        refuses(old) { it.getJSONObject("stage").put("inode", 1) }
        reset(old)

        val files = names.map(::write)
        val record = submit(files.map { it.loc() }, dest.loc(), move = true)
        assertFalse(run(record) { record.state.optJSONObject("outcomes")?.length() == names.size })
        for (key in listOf("hash", "final", "name")) refuses(saved()) { it.remove(key) }
        refuses(saved()) { it.getJSONObject("final").put("location", dest.resolve("b").loc().toJson()) }
        refuses(saved()) { it.put("phase", "publishing") }
    }
}
