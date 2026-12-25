// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

class JobSnapshotCountsTest {
    @get:Rule val temp = TemporaryFolder()

    private fun running() = JobRecord(JobSnapshot(UUID.randomUUID().toString(), "test", "Job", JobStatus.RUNNING))
    private fun mixed(i: Int) = ItemResult("item-$i", ItemOutcome.entries[i % 3])

    private fun assertCounts(failed: Int, skipped: Int, snapshot: JobSnapshot) {
        assertEquals(failed, snapshot.failedItems)
        assertEquals(skipped, snapshot.skippedItems)
        assertEquals(snapshot.results.count { it.outcome == ItemOutcome.FAILED }, snapshot.failedItems)
        assertEquals(snapshot.results.count { it.outcome == ItemOutcome.SKIPPED }, snapshot.skippedItems)
    }

    @Test fun countersFollowEveryResult() {
        val job = running()
        assertCounts(0, 0, job.snapshot)
        repeat(3000) { job.stage(item = mixed(it)) }
        val before = job.snapshot
        assertCounts(1000, 1000, before)
        job.stage(item = ItemResult("late", ItemOutcome.FAILED))
        // A snapshot the screen still holds keeps its own numbers, and progress leaves them alone.
        assertCounts(1000, 1000, before)
        assertCounts(1001, 1000, job.snapshot.copy(itemsDone = 3001, current = "next"))
    }

    @Test fun countersAreRightAfterARestart() {
        val dir = temp.newFolder()
        val job = running()
        val journal = JobJournal(dir)
        // The first write saves two results in the full record, the others follow one by one.
        repeat(2) { job.stage(item = mixed(it)) }
        journal.write(job)
        for (i in 2 until 9) {
            job.stage(item = mixed(i))
            journal.write(job)
        }
        val restored = JobJournal(dir).load().single()
        assertCounts(3, 3, restored.snapshot)
        restored.stage(item = ItemResult("after", ItemOutcome.SKIPPED))
        assertCounts(3, 4, restored.snapshot)
    }

    @Test fun jobsSavedByOlderBuildsAreCounted() {
        val plain = running()
        repeat(6) { plain.stage(item = mixed(it)) }
        val saved = plain.encode()
        assertFalse(saved.has("failedItems") || saved.has("skippedItems"))
        val dir = temp.newFolder()
        File(dir, "${plain.snapshot.id}.json").writeText(saved.toString(2))
        assertCounts(2, 2, JobJournal(dir).load().single().snapshot)

        val log = File(temp.newFolder(), "${plain.snapshot.id}.json")
        log.writeText("[\"FXJ\",2]\n$saved\n")
        log.appendText(JSONObject().put("status", "RUNNING").put("offset", log.length())
            .put("result", ItemResult("old", ItemOutcome.FAILED).toJson()).toString() + "\n")
        assertCounts(3, 2, JobRecord.decode(log).snapshot)
    }

    @Test fun aRetryReplacesAResultThatWasNotSavedCompletely() {
        val dir = temp.newFolder()
        val journal = JobJournal(dir)
        val job = running()
        job.stage(item = ItemResult("kept", ItemOutcome.SKIPPED))
        journal.write(job)
        job.stage(item = ItemResult("retried", ItemOutcome.FAILED))
        journal.write(job)
        assertCounts(1, 1, job.snapshot)
        RandomAccessFile(File(dir, "${job.snapshot.id}.json"), "rw").use { it.setLength(it.length() - 5) }

        val restored = journal.load().single()
        assertTrue(restored.recoveryUncertain)
        assertCounts(0, 1, restored.snapshot)
        restored.stage(item = ItemResult("retried", ItemOutcome.DONE))
        journal.write(restored)
        assertCounts(0, 1, journal.load().single().snapshot)
    }
}
