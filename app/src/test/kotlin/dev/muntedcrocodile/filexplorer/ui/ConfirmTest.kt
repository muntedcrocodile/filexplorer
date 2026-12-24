// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import dev.muntedcrocodile.filexplorer.workspace.ViewSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ConfirmTest {
    private val done = ItemResult("a", ItemOutcome.DONE, "SHA-256 00")
    private fun job(status: JobStatus, kind: String = "ops.transfer", vararg results: ItemResult) =
        JobSnapshot("id", kind, "Job", status, results = results.toList())

    @Test fun savingAPresetAsksOnlyWhenItWouldChangeAnother() {
        val saved = mapOf("Work" to ViewSettings())
        val other = ViewSettings(utc = true)
        assertNull(replacePresetQuestion(saved, "Home", other))
        assertNull(replacePresetQuestion(saved, "Work", ViewSettings()))
        assertEquals(Confirmation("Replace preset \"Work\"?", null, "Replace"), replacePresetQuestion(saved, "Work", other))
    }

    @Test fun removalsNameWhatGoes() {
        assertEquals("Delete preset \"Work\"?", deletePresetQuestion("Work").title)
        assertEquals(Confirmation("Revoke access to \"primary:Docs\"?",
            "Tabs and bookmarks there stop working until you add it again.", "Revoke"), revokeQuestion("primary:Docs"))
    }

    @Test fun clearingJobsAsksOnlyWhenAResultWouldBeMissed() {
        assertNull(clearFinishedQuestion(emptyList()))
        assertNull(clearFinishedQuestion(listOf(job(JobStatus.COMPLETED, results = arrayOf(done)), job(JobStatus.CANCELLED))))
        // Not finished, so clearing leaves them alone.
        assertNull(clearFinishedQuestion(listOf(job(JobStatus.RUNNING, "ops.checksum", done), job(JobStatus.PAUSED,
            results = arrayOf(ItemResult("a", ItemOutcome.FAILED))))))
        for (lost in listOf(job(JobStatus.FAILED), job(JobStatus.COMPLETED_WITH_ISSUES),
            job(JobStatus.CANCELLED, results = arrayOf(ItemResult("a", ItemOutcome.FAILED))), job(JobStatus.COMPLETED, "ops.checksum", done)))
            assertNotNull("${lost.kind} ${lost.status}", clearFinishedQuestion(listOf(job(JobStatus.COMPLETED), lost)))
    }
}
