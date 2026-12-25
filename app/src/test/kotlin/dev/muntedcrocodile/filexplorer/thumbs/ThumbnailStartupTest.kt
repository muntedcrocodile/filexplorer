// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import dev.muntedcrocodile.filexplorer.thumbs.remote.SnapshotJobPressure
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThumbnailStartupTest {
    private val local = FakeSource()
    private val document = FakeSource()
    private val remote = FakeSource()
    private val names = mapOf<ThumbnailSource, String>(local to "local", document to "document", remote to "remote")

    @Test fun sourcesRegisterInPriorityOrderBeforeInvalidationStarts() {
        val log = mutableListOf<String>()
        ThumbnailStartup.wire(
            register = { log += names.getValue(it) },
            local = { local },
            document = { document },
            remote = { ThumbnailStartup.Remote(remote) { log += "invalidation" } },
        )
        assertEquals(listOf("local", "document", "remote", "invalidation"), log)
    }

    /** The job-to-connection rule start-up hands to the remote source, on real job snapshots. */
    @Test fun onlyQueuedOrRunningJobsPauseAndOnlyTheirOwnConnection() {
        var connectionsOf: ((JobSnapshot) -> Set<String>?)? = null
        ThumbnailStartup.wire(register = {}, local = { local }, document = { document },
            remote = { connectionsOf = it; ThumbnailStartup.Remote(remote) {} })
        val jobs = MutableStateFlow<List<JobSnapshot>>(emptyList())
        val pressure = SnapshotJobPressure(jobs, connectionsOf!!)
        fun job(status: JobStatus, vararg connections: String) = JobSnapshot("j-$status", "ops.transfer", "Copy", status,
            remoteBindings = connections.map { Location.Remote(it, "/x", it, "f-$it") })

        for (status in JobStatus.entries) {
            jobs.value = listOf(job(status, "a"))
            assertEquals(status.name, status == JobStatus.QUEUED || status == JobStatus.RUNNING, pressure.isPressured("a"))
            assertFalse(status.name, pressure.isPressured("b"))
        }
        // A paused job on B does not add to the one running on A; a local-only job pauses nothing.
        jobs.value = listOf(job(JobStatus.RUNNING, "a"), job(JobStatus.PAUSED, "b"), job(JobStatus.WAITING, "b"), job(JobStatus.QUEUED))
        assertTrue(pressure.isPressured("a"))
        assertFalse(pressure.isPressured("b"))
        // A remote-to-remote transfer holds both ends.
        jobs.value = listOf(job(JobStatus.RUNNING, "a", "b"))
        assertTrue(pressure.isPressured("a") && pressure.isPressured("b"))
    }
}
