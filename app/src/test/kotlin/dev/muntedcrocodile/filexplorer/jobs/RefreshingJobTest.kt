// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.archive.CreateJob
import dev.muntedcrocodile.filexplorer.archive.ExtractJob
import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.ops.ChecksumJob
import dev.muntedcrocodile.filexplorer.ops.DeleteJob
import dev.muntedcrocodile.filexplorer.ops.TransferJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RefreshingJobTest {
    private val events = mutableListOf<String>()

    private fun job(end: () -> Unit) = RefreshingJob(object : JobKind {
        override val kind = "test"
        override suspend fun run(spec: JSONObject, ctx: JobContext) { events += "ran"; end() }
        override fun onTerminal(spec: JSONObject) { events += "released" }
    }) { events += "refreshed" }

    @Test fun refreshesOnceTheWorkIsDone() = runBlocking {
        job {}.run(JSONObject(), FakeJobContext())
        assertEquals(listOf("ran", "refreshed"), events)
    }

    @Test fun refreshesAfterAFailureOrCancelAndPassesItOn() = runBlocking {
        for (end in listOf(IOException("full"), CancellationException("cancelled"))) {
            events.clear()
            val thrown = runCatching { job { throw end }.run(JSONObject(), FakeJobContext()) }.exceptionOrNull()
            assertSame(end, thrown)
            assertEquals(listOf("ran", "refreshed"), events)
        }
    }

    @Test fun keepsTheRestOfTheJob() {
        val job = job {}
        assertEquals("test", job.kind)
        job.onTerminal(JSONObject())
        assertEquals(listOf("released"), events)
    }

    @Test fun onlyAChecksumLeavesFilesAlone() {
        for (job in listOf(CreateJob, ExtractJob, TransferJob, DeleteJob)) assertTrue(job.kind, job.changesFiles)
        assertFalse(ChecksumJob.changesFiles)
    }
}
