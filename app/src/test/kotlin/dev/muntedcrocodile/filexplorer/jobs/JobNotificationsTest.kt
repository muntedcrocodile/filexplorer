// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JobNotificationsTest {
    private fun job(id: String, status: JobStatus, name: String? = null, current: String? = null, error: String? = null) =
        JobSnapshot(id, "ops.transfer", "Copy \"$id\" → /to", status, current = current, error = error, question = name?.let {
            ConflictQuestion(Entry(Location.Local("/to/$it"), it, EntryType.FILE), it, null, CompletableDeferred())
        })

    private fun waiting(id: String, name: String) = job(id, JobStatus.WAITING, name)

    @Test fun runningToWaitingSwapsProgressForTheQuestion() {
        val running = jobNotices(listOf(job("a", JobStatus.RUNNING)))
        assertNotNull(running.progress)
        assertNull(running.waiting)
        assertEquals(JobNotices(null, JobNotice("File job needs your choice", "\"x.txt\" already exists · Copy \"a\" → /to"), null),
            jobNotices(listOf(waiting("a", "x.txt"))))
    }

    @Test fun answeringCancellingOrRemovingClearsTheQuestion() {
        val queued = jobNotices(listOf(job("a", JobStatus.QUEUED)))
        assertNull(queued.waiting)
        assertEquals("Queued · Copy \"a\" → /to", queued.progress?.text)
        val none = JobNotices(null, null, null)
        assertEquals(none, jobNotices(listOf(job("a", JobStatus.CANCELLED))))
        assertEquals(none, jobNotices(listOf(job("a", JobStatus.COMPLETED))))
        assertEquals(none, jobNotices(emptyList()))
    }

    @Test fun severalWaitingJobsShareOneNotification() {
        val both = jobNotices(listOf(waiting("a", "x.txt"), waiting("b", "y\n.txt"))).waiting!!
        assertEquals("2 file jobs need your choice", both.title)
        assertEquals("\"x.txt\" already exists · Copy \"a\" → /to\n\"y\\n.txt\" already exists · Copy \"b\" → /to", both.text)
        val many = jobNotices((1..7).map { waiting("$it", "f$it") }).waiting!!
        assertEquals("7 file jobs need your choice", many.title)
        assertEquals("2 more", many.text.lines().last())
    }

    @Test fun aPausedJobKeepsItsOpenQuestion() {
        assertNotNull(jobNotices(listOf(job("a", JobStatus.PAUSED, "x.txt"))).waiting)
    }

    @Test fun waitingAndRunningJobsAreBothShownAndCountedApart() {
        val n = jobNotices(listOf(waiting("a", "x.txt"), job("b", JobStatus.RUNNING)))
        assertEquals("Running · Copy \"b\" → /to", n.progress?.text)
        assertEquals("File job needs your choice", n.waiting?.title)
    }

    @Test fun progressPrefersTheRunningJobAndCountsTheRest() {
        val running = job("r", JobStatus.RUNNING).copy(bytesDone = 25, bytesTotal = 100)
        val queued = job("q", JobStatus.QUEUED)
        assertEquals(JobNotice("FileXplorer jobs", "Running (1 more job) · Copy \"r\" → /to", 25),
            jobNotices(listOf(queued, running)).progress)
        assertEquals("Running (2 more jobs) · Copy \"r\" → /to",
            jobNotices(listOf(queued, running, queued.copy(id = "q2"))).progress?.text)
        assertNull(jobNotices(listOf(running.copy(bytesTotal = 0))).progress?.percent)
    }

    @Test fun stopsAreReportedOnlyWhenOutOfSight() {
        val running = listOf(job("a", JobStatus.RUNNING))
        val failed = listOf(job("a", JobStatus.FAILED, error = "No space left"))
        val away = JobWatch().next(running, visible = false)

        var watch = away.next(failed, visible = false)
        assertEquals(JobNotice("File job failed", "No space left · Copy \"a\" → /to"), jobNotices(failed, watch.unseen).stopped)
        watch = watch.next(failed, visible = false)
        assertEquals(setOf("a"), watch.unseen)
        assertTrue(watch.next(emptyList(), visible = false).unseen.isEmpty())
        // Opening the app clears it, and leaving again does not bring it back.
        watch = watch.next(failed, visible = true)
        assertTrue(watch.unseen.isEmpty())
        assertTrue(watch.next(failed, visible = false).unseen.isEmpty())

        assertTrue(away.next(failed, visible = true).unseen.isEmpty())
        for (quiet in listOf(JobStatus.COMPLETED, JobStatus.CANCELLED, JobStatus.WAITING, JobStatus.QUEUED))
            assertTrue(away.next(listOf(job("a", quiet)), visible = false).unseen.isEmpty())
    }

    @Test fun failedItemsAndPausesOutOfSightAreReported() {
        val away = JobWatch().next(listOf(job("a", JobStatus.RUNNING), job("b", JobStatus.RUNNING)), visible = false)
        val issues = job("a", JobStatus.COMPLETED_WITH_ISSUES).copy(results = listOf(ItemResult("a", ItemOutcome.FAILED)))
        val paused = job("b", JobStatus.PAUSED, current = "Foreground service stopped. Open the app and resume.")
        fun stopped(vararg jobs: JobSnapshot) = jobNotices(jobs.toList(), away.next(jobs.toList(), visible = false).unseen).stopped
        assertEquals(JobNotice("File job completed with problems", "Some items failed · Copy \"a\" → /to"), stopped(issues))
        assertEquals(JobNotice("File job paused", "Foreground service stopped. Open the app and resume. · Copy \"b\" → /to"), stopped(paused))
        assertEquals("2 file jobs need attention", stopped(issues, paused)?.title)
        // An open question already has its own notification.
        assertNull(stopped(job("b", JobStatus.PAUSED, "x.txt")))
    }

    @Test fun aRecoveredJobThatAndroidRefusesToRunIsReported() = runBlocking {
        val loaded = MutableStateFlow(false)
        val jobs = MutableStateFlow(emptyList<JobSnapshot>())
        val seen = mutableListOf<Set<String>>()
        val watching = watchStops(loaded, jobs, flowOf(false)) { _, unseen, _ -> seen += unseen }
        yield()
        assertTrue(seen.isEmpty())
        val old = job("old", JobStatus.FAILED)
        jobs.value = listOf(job("a", JobStatus.QUEUED), old)
        loaded.value = true
        // Before the watcher gets its turn: only the list as loaded shows that this pause is new.
        jobs.value = listOf(job("a", JobStatus.PAUSED), old)
        withTimeout(10_000) { while (seen.isEmpty()) yield() }
        watching.cancel()
        assertEquals(setOf("a"), seen.first())
    }

    @Test fun jobsLeftByAnEarlierProcessAreNotReported() {
        val old = listOf(job("a", JobStatus.FAILED))
        val watch = JobWatch().next(old, visible = true)
        assertTrue(watch.unseen.isEmpty())
        // A job that fails before its first list is seen still counts.
        assertEquals(setOf("b"), watch.next(old + job("b", JobStatus.FAILED), visible = false).unseen)
    }
}
