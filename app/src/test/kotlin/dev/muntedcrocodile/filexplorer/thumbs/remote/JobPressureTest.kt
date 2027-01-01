// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JobPressureTest {
    @Test fun onlyQueuedOrRunningJobsPauseAndOnlyTheirOwnConnection() = runBlocking {
        val jobs = MutableStateFlow<List<JobSnapshot>>(emptyList())
        val pressure = JobPressure(jobs)
        for (status in JobStatus.entries) {
            jobs.value = listOf(jobOn("a", status = status))
            assertEquals(status.name, status == JobStatus.QUEUED || status == JobStatus.RUNNING, pressure.pressure("a").first())
            assertFalse(status.name, pressure.isPressured("b"))
        }
        // A paused job on B does not add to the one running on A; a local-only job pauses nothing.
        jobs.value = listOf(jobOn("a"), jobOn("b", status = JobStatus.PAUSED), jobOn("b", status = JobStatus.WAITING), jobOn(status = JobStatus.QUEUED))
        assertTrue(pressure.isPressured("a"))
        assertFalse(pressure.isPressured("b"))
        // A remote-to-remote transfer holds both ends.
        jobs.value = listOf(jobOn("a", "b"))
        assertTrue(pressure.isPressured("a") && pressure.isPressured("b"))
    }
}
