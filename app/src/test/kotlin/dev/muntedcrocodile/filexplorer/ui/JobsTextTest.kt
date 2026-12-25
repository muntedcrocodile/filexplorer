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
import org.junit.Assert.assertNull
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

    private fun results(size: Int, outcome: (Int) -> ItemOutcome) = List(size) { ItemResult("item-$it", outcome(it)) }

    @Test fun anEarlyFailureInALongJobIsListedFirst() {
        val all = results(3000) { if (it == 7) ItemOutcome.FAILED else if (it == 3 || it == 2000) ItemOutcome.SKIPPED else ItemOutcome.DONE }
        val shown = ResultOrder().update(all)
        assertEquals(500, shown.size)
        assertEquals(listOf(7, 3, 2000), shown.take(3))
        assertEquals((2503 until 3000).toList(), shown.drop(3))
        assertEquals("Showing 500 of 3000 results. Failed and skipped items are listed first.", resultsCut(shown.size, all.size))
    }

    @Test fun aShortListIsComplete() {
        val all = results(4) { if (it == 2) ItemOutcome.FAILED else ItemOutcome.DONE }
        val shown = ResultOrder().update(all)
        assertEquals(listOf(2, 0, 1, 3), shown)
        assertNull(resultsCut(shown.size, all.size))
        assertEquals(emptyList<Int>(), ResultOrder().update(emptyList()))
    }

    @Test fun problemsNeverPushTheListOverItsLimit() {
        val order = ResultOrder(limit = 3)
        assertEquals(listOf(0, 1, 2), order.update(results(5) { ItemOutcome.SKIPPED }))
        val failing = results(10) { if (it < 5) ItemOutcome.SKIPPED else ItemOutcome.FAILED }
        assertEquals(listOf(5, 6, 7), order.update(failing))
    }

    @Test fun aGrowingJobGivesTheSameListAndReadsEachResultOnce() {
        val all = results(40) { ItemOutcome.entries[it * 7 % 3] }
        var reads = 0
        fun upTo(n: Int) = object : AbstractList<ItemResult>() {
            override val size = n
            override fun get(index: Int): ItemResult { reads++; return all[index] }
        }
        val order = ResultOrder(limit = 30)
        for (size in listOf(0, 1, 5, 5, 25, 40)) assertEquals(ResultOrder(limit = 30).update(all.take(size)), order.update(upTo(size)))
        assertEquals(40, reads)
    }
}
