// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ConflictQuestion
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Test

class JobsTextTest {
    private fun job(status: JobStatus) = JobSnapshot("id", "ops.transfer", "Copy a", status)
    private val question = ConflictQuestion(Entry(Location.Local("/to/a"), "a", EntryType.FILE), "a", null, CompletableDeferred())

    @Test fun onlyAJobWithAQuestionOffersToAnswerIt() {
        assertEquals(listOf(JobButton.PAUSE, JobButton.CANCEL), jobButtons(job(JobStatus.RUNNING), cancelling = false))
        assertEquals(listOf(JobButton.RESUME, JobButton.CANCEL), jobButtons(job(JobStatus.PAUSED), cancelling = false))
        assertEquals(listOf(JobButton.ANSWER, JobButton.PAUSE, JobButton.CANCEL),
            jobButtons(job(JobStatus.WAITING).copy(question = question), cancelling = false))
        assertEquals(listOf(JobButton.ANSWER, JobButton.RESUME, JobButton.CANCEL),
            jobButtons(job(JobStatus.PAUSED).copy(question = question), cancelling = false))
    }

    @Test fun aJobThatIsEndingOffersNothing() {
        assertEquals(emptyList<JobButton>(), jobButtons(job(JobStatus.WAITING).copy(question = question), cancelling = true))
        for (status in JobStatus.entries.filter { it.finished })
            assertEquals(emptyList<JobButton>(), jobButtons(job(status), cancelling = false))
    }

    @Test fun aCancelledJobIsNotShownAsAnError() {
        assertEquals(Fx.muted, jobMessageColor(JobStatus.CANCELLED))
        assertEquals(Fx.dangerText, jobMessageColor(JobStatus.FAILED))
    }

    @Test fun resultsStartWithAWordForTheOutcome() {
        assertEquals("Done  a", resultText(ItemResult("a", ItemOutcome.DONE)))
        assertEquals("Skipped  b\n    Folder", resultText(ItemResult("b", ItemOutcome.SKIPPED, "Folder")))
        assertEquals("Failed  c\n    No space left", resultText(ItemResult("c", ItemOutcome.FAILED, "No space left")))
    }
}
