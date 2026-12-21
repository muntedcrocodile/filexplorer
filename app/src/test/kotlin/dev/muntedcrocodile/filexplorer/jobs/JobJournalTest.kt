// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID

class JobJournalTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun quarantineInvalidRecordsAndKeepLegacyJobs() {
        val dir = temp.newFolder()
        val journal = JobJournal(dir)
        fun record() = JobRecord(JobSnapshot(UUID.randomUUID().toString(), "test", "Job", JobStatus.QUEUED))
        val good = record()
        val legacy = good.encode().apply { remove("version") }
        File(dir, "${good.snapshot.id}.json").writeText(legacy.toString())
        val damage = listOf<(JSONObject) -> Unit>(
            { it.remove("status") }, { it.put("status", "UNKNOWN") }, { it.put("itemsTotal", "two") },
            { it.getJSONArray("results").put(JSONObject()) }, { it.put("version", 2) },
            { it.put("id", "../other") }, { it.put("state", 1) }, { it.remove("spec") },
        )
        for (change in damage) {
            val bad = record()
            File(dir, "${bad.snapshot.id}.json").writeText(bad.encode().also(change).toString())
        }
        File(dir, "syntax.json").writeText("{")
        repeat(2) {
            val loaded = journal.load()
            assertEquals(good.snapshot, loaded.single { it.snapshot.status == JobStatus.QUEUED }.snapshot)
            assertEquals(damage.size + 1, loaded.count { it.snapshot.status == JobStatus.FAILED })
            assertEquals(damage.size + 1, dir.listFiles()!!.count { it.extension == "bad" })
            assertTrue(dir.listFiles()!!.none { it.extension == "tmp" })
        }
    }

    @Test fun ioFailureLeavesEntryAloneForNextLoad() {
        val dir = temp.newFolder()
        val journal = JobJournal(dir)
        val record = JobRecord(JobSnapshot(UUID.randomUUID().toString(), "test", "Job", JobStatus.PAUSED))
        val unreadable = File(dir, "${record.snapshot.id}.json")
        // Reading a directory as a file fails even when the test process is privileged.
        assertTrue(unreadable.mkdir())
        assertTrue(journal.load().isEmpty())
        assertTrue(unreadable.isDirectory)
        assertTrue(dir.listFiles()!!.none { it.extension == "bad" })
        assertTrue(unreadable.delete())
        journal.write(record)
        assertEquals(record.snapshot, journal.load().single().snapshot)
    }

    private fun running() = JobRecord(JobSnapshot(UUID.randomUUID().toString(), "test", "Job", JobStatus.RUNNING))

    @Test fun eachCommitWritesOnlyOneItemAndStateDelta() {
        val dir = temp.newFolder()
        val journal = JobJournal(dir)
        val record = running()
        record.spec.put("sources", "x".repeat(16000))
        journal.write(record)
        val file = File(dir, "${record.snapshot.id}.json")
        val done = JSONArray()
        val state = JSONObject().put("done", done).put("names", JSONObject())
        fun append(i: Int): Long {
            val before = file.length()
            val name = "item-${i.toString().padStart(4, '0')}"
            done.put(name)
            state.getJSONObject("names").put(name, "copied")
            record.stage(state, item = ItemResult(name, ItemOutcome.DONE))
            val bytes = record.entry().size
            journal.write(record)
            val growth = file.length() - before
            assertEquals(bytes.toLong(), growth)
            return growth
        }
        append(0)
        val first = record.snapshot
        val sizes = (1..128).map { append(it) }
        assertTrue("Max bytes ${sizes.max()}", sizes.max() < 320)
        assertTrue("Growth ${sizes.max() - sizes.min()}", sizes.max() - sizes.min() <= 4)
        assertEquals(1, first.results.size)
        val loaded = journal.load().single()
        assertEquals(record.snapshot.results, loaded.snapshot.results)
        assertEquals(129, loaded.state.getJSONArray("done").length())
        assertEquals("copied", loaded.state.getJSONObject("names").getString("item-0128"))
        assertEquals(file.length(), loaded.offset)
    }

    @Test fun tornFinalCommitLosesNeitherPriorStateNorPriorResultsAndCanBeReplaced() {
        val dir = temp.newFolder()
        val journal = JobJournal(dir)
        val job = running()
        journal.write(job)
        val file = File(dir, "${job.snapshot.id}.json")
        job.stage(JSONObject().put("done", 1), item = ItemResult("kept", ItemOutcome.DONE))
        journal.write(job)
        val goodLength = file.length()
        job.stage(JSONObject().put("done", 2), item = ItemResult("torn", ItemOutcome.DONE))
        val entry = job.entry()
        file.appendBytes(entry.copyOf(entry.size - 1)) // valid JSON without the commit delimiter
        val recovered = journal.load().single()
        assertEquals(goodLength, recovered.offset)
        assertEquals(1, recovered.state.getInt("done"))
        assertEquals(listOf("kept"), recovered.snapshot.results.map { it.name })
        file.appendBytes(byteArrayOf(0xe2.toByte())) // incomplete UTF-8 also belongs to the torn tail
        val retry = journal.load().single()
        retry.stage(JSONObject().put("done", 3), item = ItemResult("retry", ItemOutcome.DONE))
        journal.write(retry)
        val saved = journal.load().single()
        assertEquals(listOf("kept", "retry"), saved.snapshot.results.map { it.name })
        assertEquals(3, saved.state.getInt("done"))
        assertEquals(file.length(), saved.offset)
    }

    @Test fun overwrittenSeparatorCannotHideTheLastSyncedCheckpoint() {
        val dir = temp.newFolder()
        val journal = JobJournal(dir)
        val good = running()
        journal.write(good)
        val bad = running()
        journal.write(bad)
        val file = File(dir, "${bad.snapshot.id}.json")
        bad.stage(item = ItemResult("first", ItemOutcome.DONE))
        journal.write(bad)
        val boundary = file.length()
        bad.stage(item = ItemResult("last", ItemOutcome.DONE))
        journal.write(bad)
        RandomAccessFile(file, "rw").use {
            it.seek(boundary - 1)
            it.write('!'.code)
            it.fd.sync()
        }
        val damaged = file.readBytes()
        val records = journal.load()
        assertEquals(good.snapshot, records.single { it.snapshot.status == JobStatus.RUNNING }.snapshot)
        assertEquals(1, records.count { it.snapshot.status == JobStatus.FAILED })
        assertArrayEquals(damaged, dir.listFiles()!!.single { it.extension == "bad" }.readBytes())
    }

    @Test fun damagedLengthCannotSwallowTheLastFrame() {
        val dir = temp.newFolder()
        val journal = JobJournal(dir)
        val job = running()
        journal.write(job)
        val start = job.offset
        repeat(2) {
            job.stage(JSONObject().put("n", it))
            journal.write(job)
        }
        val file = File(dir, "${job.snapshot.id}.json")
        RandomAccessFile(file, "rw").use {
            it.seek(start)
            it.writeBytes("7fffffff")
        }
        assertEquals(JobStatus.FAILED, journal.load().single().snapshot.status)
        assertEquals(job.offset, dir.listFiles()!!.single { it.extension == "bad" }.length())
    }

    @Test fun validChecksumAtWrongOffsetDoesNotTurnTornTailIntoInteriorDamage() {
        val dir = temp.newFolder()
        val journal = JobJournal(dir)
        val job = running()
        journal.write(job)
        val file = File(dir, "${job.snapshot.id}.json")
        file.appendText("junk")
        file.appendBytes(job.entry()) // valid CRC but stale offset
        val recovered = journal.load().single()
        assertEquals(job.offset, recovered.offset)
        assertEquals(job.snapshot, recovered.snapshot)
        assertTrue(file.exists())
    }

    @Test fun legacyRecordMigratesOnWriteAndHandlesReplacementsAndRemovals() {
        val dir = temp.newFolder()
        val journal = JobJournal(dir)
        val old = running()
        old.stage(item = ItemResult("legacy", ItemOutcome.DONE))
        old.state.put("items", JSONArray().put("old").put(2).put(3))
            .put("nested", JSONObject().put("key/with.dot", true).put("remove", JSONObject.NULL))
        val file = File(dir, "${old.snapshot.id}.json")
        val initial = old.encode().toString(2)
        file.writeText(initial)
        val current = journal.load().single()
        assertEquals(initial, file.readText())
        journal.write(current)
        val update = JSONObject().put("items", JSONArray().put("new"))
            .put("nested", JSONObject().put("key/with.dot", JSONObject.NULL))
        current.stage(update)
        journal.write(current)
        update.getJSONArray("items").put("later")
        val recovered = journal.load().single()
        assertEquals("legacy", recovered.snapshot.results.single().name)
        assertEquals(1, recovered.state.getJSONArray("items").length())
        assertEquals("new", recovered.state.getJSONArray("items").getString(0))
        val nested = recovered.state.getJSONObject("nested")
        assertTrue(nested.has("key/with.dot") && nested.isNull("key/with.dot"))
        assertTrue(!nested.has("remove"))
    }
    @Test fun damagedFinalPayloadWithValidJsonAndSurvivingLfKeepsVerifiedPrefix() {
        val dir = temp.newFolder()
        val journal = JobJournal(dir)
        val job = running()
        journal.write(job)
        val file = File(dir, "${job.snapshot.id}.json")
        job.stage(JSONObject().put("n", 1), item = ItemResult("one", ItemOutcome.DONE))
        journal.write(job)
        val prefix = file.length()
        job.stage(JSONObject().put("n", 2), item = ItemResult("two", ItemOutcome.DONE))
        val damaged = job.entry().decodeToString().replace("two", "six")
        assertTrue(damaged.endsWith("\n") && "six" in damaged)
        file.appendText(damaged)
        val restored = journal.load().single()
        assertEquals(prefix, restored.offset)
        assertEquals(1, restored.state.getInt("n"))
        assertEquals(listOf("one"), restored.snapshot.results.map { it.name })
        assertTrue(dir.listFiles()!!.none { it.extension == "bad" })
        restored.stage(item = ItemResult("new", ItemOutcome.DONE))
        journal.write(restored)
        assertEquals(listOf("one", "new"), journal.load().single().snapshot.results.map { it.name })
    }

    @Test fun rejectedScopedArrayGapRollsBackEarlierScalarBeforeWiderRetry() {
        val dir = temp.newFolder()
        val journal = JobJournal(dir)
        val job = running()
        job.state.put("n", 0).put("items", JSONArray())
        journal.write(job)
        val updated = JSONObject().put("n", 2).put("items", JSONArray().put("a").put("b"))
        assertThrows(IllegalArgumentException::class.java) {
            job.stage(updated, arrayOf(listOf("n"), listOf("items", "1")))
        }
        assertEquals(0, job.state.getInt("n"))
        assertEquals(0, job.state.getJSONArray("items").length())
        job.stage(updated, arrayOf(listOf("n"), listOf("items")), item = ItemResult("both", ItemOutcome.DONE))
        journal.write(job)
        val recovered = journal.load().single()
        assertEquals(2, recovered.state.getInt("n"))
        assertEquals("b", recovered.state.getJSONArray("items").getString(1))
        assertEquals("both", recovered.snapshot.results.single().name)
    }

    @Test fun ancestorTypeChangesRequireAnExplicitAncestorScope() {
        val types = listOf(JSONObject().put("0", "old"), JSONArray().put("old"), 42)
        for (old in types) for (new in types) {
            if (old === new) continue
            val job = running()
            job.state.put("parent", old).put("other", 1)
            val updated = JSONObject().put("parent", new).put("other", 2)
            assertThrows(IllegalArgumentException::class.java) {
                job.stage(updated, arrayOf(listOf("other"), listOf("parent", "0")))
            }
            assertEquals(1, job.state.getInt("other"))
            assertEquals(old, job.state.get("parent"))
            job.stage(updated, arrayOf(listOf("parent")))
            assertEquals(new.toString(), job.state.get("parent").toString())
            assertEquals(1, job.state.getInt("other"))
        }
    }

    @Test fun androidPaddedNullSlotsAreValuesForFullAndScopedChanges() {
        // Android JSONArray.put(index, value) can pad the gap with Java null.
        val padded = object : JSONArray() {
            override fun opt(index: Int): Any? = if (index in 0..1) null else super.opt(index)
            override fun get(index: Int): Any {
                check(index !in 0..1) { "Android throws for a raw null slot" }
                return super.get(index)
            }
        }.put(0).put(0).put("last")
        val updated = JSONObject().put("items", padded)
        for (scoped in listOf(true, false)) {
            val journal = JobJournal(temp.newFolder())
            val job = running()
            job.state.put("items", JSONArray().put("replace"))
            journal.write(job)
            val paths = if (scoped) Array(3) { listOf("items", it.toString()) } else emptyArray()
            job.stage(updated, paths)
            journal.write(job)
            val items = journal.load().single().state.getJSONArray("items")
            assertEquals(3, items.length())
            assertTrue(items.isNull(0) && items.isNull(1))
            assertEquals("last", items.getString(2))
        }
    }

    @Test fun compactionRecoversOldOrNewSnapshotAndResumesAtNewOffset() {
        val dir = temp.newFolder()
        val journal = JobJournal(dir, minLogBytes = 256)
        val job = running()
        job.stage(item = ItemResult("retained", ItemOutcome.DONE))
        journal.write(job)
        val file = File(dir, "${job.snapshot.id}.json")
        var n = 0
        while (!job.needsSnapshot(256)) {
            job.stage(JSONObject().put("n", ++n))
            journal.write(job)
            assertTrue(n < 10)
        }
        val oldLength = file.length()
        job.stage(JSONObject().put("n", n + 1), item = ItemResult("at-compaction", ItemOutcome.DONE))
        // Simulate death with a fully synced sibling still awaiting atomic rename.
        val staged = File.createTempFile("${job.snapshot.id}-", ".tmp", dir)
        val unrelated = File(dir, "${job.snapshot.id}-other.tmp").apply { writeText("keep") }
        staged.outputStream().use { it.write(job.entry(full = true)); it.fd.sync() }
        val before = journal.load().single()
        assertFalse(staged.exists())
        assertTrue(unrelated.exists())
        assertEquals(n, before.state.getInt("n"))
        assertEquals("retained", before.snapshot.results.single().name)
        journal.write(job)
        assertTrue(file.length() < oldLength)
        val after = journal.load().single()
        assertEquals(n + 1, after.state.getInt("n"))
        assertEquals(2, after.snapshot.results.size)
        assertEquals(file.length(), after.offset)
        job.stage(JSONObject().put("n", n + 2))
        journal.write(job)
        assertTrue(file.length() > after.offset)
        val last = journal.load().single()
        assertEquals(n + 2, last.state.getInt("n"))
        assertEquals(after.snapshot.results, last.snapshot.results)
        assertEquals(file.length(), last.offset)
    }

    @Test fun versionTwoLogMigratesWithItsHistoryOnNextWrite() {
        val dir = temp.newFolder()
        val journal = JobJournal(dir)
        val job = running()
        val file = File(dir, "${job.snapshot.id}.json")
        file.writeText("[\"FXJ\",2]\n" + job.encode() + "\n")
        file.appendText(JSONObject().put("status", "RUNNING").put("offset", file.length())
            .put("result", ItemResult("old", ItemOutcome.DONE).toJson()).toString() + "\n")
        val legacy = journal.load().single()
        assertEquals("old", legacy.snapshot.results.single().name)
        assertTrue(file.readText().startsWith("[\"FXJ\",2]"))
        legacy.stage(item = ItemResult("new", ItemOutcome.DONE))
        journal.write(legacy)
        assertTrue(file.readText().startsWith("[\"FXJ\",3]"))
        assertEquals(listOf("old", "new"), journal.load().single().snapshot.results.map { it.name })
    }

    @Test fun snapshotStagingFailureFallsBackToDeltaAndDefersRetry() {
        val dir = temp.newFolder()
        val journal = object : JobJournal(dir, minLogBytes = 256) {
            var attempts = 0
            override fun stageSnapshot(tmp: File, bytes: ByteArray) {
                if (++attempts == 1) return super.stageSnapshot(tmp, bytes)
                tmp.writeBytes(bytes.copyOf(128))
                throw IOException("Room for a delta only")
            }
        }
        val job = running()
        job.spec.put("source", "x".repeat(512))
        journal.write(job)
        while (!job.needsSnapshot(256)) journal.write(job)
        val previous = job.offset
        job.stage(JSONObject().put("n", 1), item = ItemResult("saved", ItemOutcome.DONE))
        val expected = previous + job.entry().size
        journal.write(job)
        assertEquals(expected, job.offset)
        assertFalse(job.needsSnapshot(256))
        job.stage(JSONObject().put("n", 2))
        journal.write(job)
        assertEquals(2, journal.attempts)
        assertTrue(dir.listFiles()!!.none { it.extension == "bad" || it.extension == "tmp" })
        val recovered = journal.load().single()
        assertEquals(2, recovered.state.getInt("n"))
        assertEquals("saved", recovered.snapshot.results.single().name)
        assertEquals(job.offset, recovered.offset)
    }

    @Test fun oversizedLengthIsRejectedEvenWhenItFitsInFile() {
        val job = running()
        val file = File(temp.root, "${job.snapshot.id}.json")
        RandomAccessFile(file, "rw").use {
            it.writeBytes("[\"FXJ\",3]\n02000001 00000000 ")
            it.setLength(it.filePointer + JobRecord.MAX_PAYLOAD_BYTES + 2)
        }
        val failure = assertThrows(IllegalArgumentException::class.java) { JobRecord.decode(file) }
        assertEquals("Invalid job payload length", failure.message)
        assertEquals(JobStatus.FAILED, JobJournal(temp.root).load().single().snapshot.status)
    }

    @Test fun decodeMemoryFailureIsIsolatedToOneRecord() {
        val bad = running()
        val good = running()
        val journal = object : JobJournal(temp.root) {
            override fun decode(file: File): JobRecord {
                if (file.nameWithoutExtension == bad.snapshot.id) throw OutOfMemoryError("decode")
                return super.decode(file)
            }
        }
        journal.write(bad)
        journal.write(good)
        val jobs = journal.load()
        assertEquals(good.snapshot, jobs.single { it.snapshot.status == JobStatus.RUNNING }.snapshot)
        assertEquals(1, jobs.count { it.snapshot.status == JobStatus.FAILED })
        assertEquals(1, temp.root.listFiles()!!.count { it.extension == "bad" })
    }

    @Test fun parentSyncMustSucceedBeforeAcknowledgingAnyCheckpoint() {
        val dir = File(temp.root, "jobs")
        val synced = mutableListOf<File>()
        fun openJournal() = object : JobJournal(dir) {
            override fun sync(directory: File) {
                synced.add(directory)
                if (synced.size <= 2) throw IOException("Parent sync failed")
                super.sync(directory)
            }
        }
        val job = running()
        assertThrows(IOException::class.java) { openJournal().write(job) }
        val restarted = openJournal()
        assertThrows(IOException::class.java) { restarted.write(job) }
        assertEquals(0L, job.offset)
        assertTrue(dir.listFiles()!!.isEmpty())
        restarted.write(job)
        restarted.write(job)
        assertEquals(listOf(temp.root, temp.root, temp.root, dir), synced)
        assertEquals(job.snapshot, restarted.load().single().snapshot)
    }

    @Test fun newScopedAncestorsDoNotDuplicateTheirDescendantsOnDisk() {
        val journal = JobJournal(temp.root)
        val job = running()
        journal.write(job)
        val state = JSONObject().put("nested", JSONArray().put(JSONObject().put("name", "unique-value")))
        job.stage(state, arrayOf(listOf("nested", "0", "name")))
        val wire = job.entry().decodeToString()
        assertEquals(1, Regex("unique-value").findAll(wire).count())
        journal.write(job)
        assertEquals(state.toString(), journal.load().single().state.toString())
    }

    @Test fun failedSnapshotOfUncertainJobCannotFallBackToTruncation() {
        val job = running()
        JobJournal(temp.root).write(job)
        val file = File(temp.root, "${job.snapshot.id}.json")
        file.appendText("torn")
        val torn = file.readBytes()
        val journal = object : JobJournal(temp.root) {
            override fun stageSnapshot(tmp: File, bytes: ByteArray) {
                throw IOException("No space for replacement")
            }
        }
        val restored = journal.load().single()
        restored.snapshot = restored.snapshot.copy(status = JobStatus.CANCELLED)
        assertThrows(IOException::class.java) { journal.write(restored) }
        assertArrayEquals(torn, file.readBytes())
        assertTrue(JobJournal(temp.root).load().single().recoveryUncertain)
    }
}
