// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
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
            record.stageState(state)
            record.append(ItemResult(name, ItemOutcome.DONE))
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
        job.stageState(JSONObject().put("done", 1))
        job.append(ItemResult("kept", ItemOutcome.DONE))
        journal.write(job)
        val goodLength = file.length()
        job.stageState(JSONObject().put("done", 2))
        job.append(ItemResult("torn", ItemOutcome.DONE))
        val entry = job.entry()
        file.appendBytes(entry.copyOf(entry.size - 1)) // valid JSON without the commit delimiter
        val recovered = journal.load().single()
        assertEquals(goodLength, recovered.offset)
        assertEquals(1, recovered.state.getInt("done"))
        assertEquals(listOf("kept"), recovered.snapshot.results.map { it.name })
        file.appendBytes(byteArrayOf(0xe2.toByte())) // incomplete UTF-8 also belongs to the torn tail
        val retry = journal.load().single()
        retry.stageState(JSONObject().put("done", 3))
        retry.append(ItemResult("retry", ItemOutcome.DONE))
        journal.write(retry)
        val saved = journal.load().single()
        assertEquals(listOf("kept", "retry"), saved.snapshot.results.map { it.name })
        assertEquals(3, saved.state.getInt("done"))
        assertEquals(file.length(), saved.offset)
    }

    @Test fun invalidCommittedLineQuarantinesOnlyAffectedJob() {
        val dir = temp.newFolder()
        val journal = JobJournal(dir)
        val good = running()
        journal.write(good)
        val bad = running()
        journal.write(bad)
        val file = File(dir, "${bad.snapshot.id}.json")
        file.appendText(JSONObject().put("offset", file.length()).put("status", "RUNNING")
            .put("result", JSONObject().put("outcome", "UNKNOWN")).toString() + "\n")
        val records = journal.load()
        assertEquals(good.snapshot, records.single { it.snapshot.status == JobStatus.RUNNING }.snapshot)
        assertEquals(1, records.count { it.snapshot.status == JobStatus.FAILED })
        assertEquals(1, dir.listFiles()!!.count { it.extension == "bad" })
    }

    @Test fun legacyRecordMigratesOnWriteAndHandlesReplacementsAndRemovals() {
        val dir = temp.newFolder()
        val journal = JobJournal(dir)
        val old = running()
        old.append(ItemResult("legacy", ItemOutcome.DONE))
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
        current.stageState(update)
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
}
