// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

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
}
