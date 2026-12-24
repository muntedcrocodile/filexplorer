// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

class RemoteThumbLimiterTest {
    @Test fun neverMoreThanTwoAtOnce() = runBlocking {
        val limiter = RemoteThumbLimiter()
        val now = AtomicInteger()
        val peak = AtomicInteger()
        val jobs = (1..60).map { i ->
            launch(Dispatchers.Default) {
                limiter.withPermit {
                    val n = now.incrementAndGet()
                    peak.accumulateAndGet(n, ::maxOf)
                    delay(Random(i).nextLong(1, 4))
                    now.decrementAndGet()
                }
            }
        }
        jobs.forEach { it.join() }
        assertEquals(2, peak.get())
        assertEquals(0, limiter.active)
        assertEquals(0, limiter.waiting)
    }

    @Test fun newestWaiterGoesFirst() = runBlocking {
        val limiter = RemoteThumbLimiter(permits = 2)
        limiter.acquire(); limiter.acquire()
        val order = mutableListOf<Int>()
        val waiters = (1..4).map { i ->
            launch(start = CoroutineStart.UNDISPATCHED) { limiter.withPermit { order += i; yield() } }
        }
        assertEquals(4, limiter.waiting)
        limiter.release()
        limiter.release()
        waiters.forEach { it.join() }
        assertEquals(listOf(4, 3, 2, 1), order)
        assertEquals(0, limiter.active)
    }

    @Test fun cancelledWaitersLeaveAndNeverLeakPermits() = runBlocking {
        val limiter = RemoteThumbLimiter(permits = 2)
        limiter.acquire(); limiter.acquire()
        val got = mutableListOf<Int>()
        val a = launch(start = CoroutineStart.UNDISPATCHED) { limiter.acquire(); got += 1 }
        val b = launch(start = CoroutineStart.UNDISPATCHED) { limiter.acquire(); got += 2 }
        a.cancel()
        yield()
        assertEquals(1, limiter.waiting)
        // Grant to b, then cancel b before it runs: the permit must come back.
        limiter.release()
        b.cancel()
        b.join(); a.join()
        assertTrue(got.isEmpty())
        assertEquals(1, limiter.active)
        assertEquals(0, limiter.waiting)
        limiter.release()
        assertEquals(0, limiter.active)
    }
}

class JobPressureTest {
    private fun job(id: String, status: JobStatus) = JobSnapshot(id, "ops.transfer", id, status)

    @Test fun activeJobsOnTheConnectionPressureOnlyThatConnection() = runBlocking {
        val jobs = MutableStateFlow<List<JobSnapshot>>(emptyList())
        val pressure = SnapshotJobPressure(jobs) { setOf(it.title) }
        assertFalse(pressure.pressure("c1").first())
        for (status in listOf(JobStatus.QUEUED, JobStatus.RUNNING)) {
            jobs.value = listOf(job("c1", status))
            assertTrue(status.name, pressure.isPressured("c1"))
            assertFalse(pressure.isPressured("c2"))
        }
        for (status in listOf(JobStatus.WAITING, JobStatus.PAUSED, JobStatus.COMPLETED, JobStatus.FAILED, JobStatus.CANCELLED, JobStatus.COMPLETED_WITH_ISSUES)) {
            jobs.value = listOf(job("c1", status))
            assertFalse(status.name, pressure.isPressured("c1"))
        }
    }

    @Test fun unknownJobLocationsPressureEveryConnection() {
        val jobs = MutableStateFlow(listOf(job("x", JobStatus.RUNNING)))
        val pressure = SnapshotJobPressure(jobs)
        assertTrue(pressure.isPressured("c1"))
        assertTrue(pressure.isPressured("anything"))
    }

    @Test fun connectionsAreFoundInJobSpecs() {
        val remote = { conn: String, path: String -> JSONObject().put("k", "remote").put("conn", conn).put("path", path).put("label", conn) }
        val spec = JSONObject()
            .put("sources", JSONArray().put(remote("a", "/x")).put(JSONObject().put("k", "local").put("path", "/sdcard/y")))
            .put("dest", JSONObject().put("k", "archive").put("container", remote("b", "/z.zip")).put("path", ""))
            .put("move", true)
        assertEquals(setOf("a", "b"), JobConnections.inSpec(spec))
        assertEquals(emptySet<String>(), JobConnections.inSpec(JSONObject().put("targets", JSONArray())))
    }

    @Test fun bindingsNameTheConnectionsAJobTouches() {
        val bound = mapOf("j1" to listOf(Location.Remote("a", "/x", "A", "fa"), Location.Remote("a", "/y", "A", "fa")),
            "j2" to listOf(Location.Remote("b", "/", "B", "fb")))
        val jobs = MutableStateFlow(listOf(job("j1", JobStatus.RUNNING), job("j2", JobStatus.PAUSED), job("j3", JobStatus.QUEUED)))
        val pressure = SnapshotJobPressure(jobs, JobConnections.fromBindings { bound[it.id].orEmpty() })
        assertTrue(pressure.isPressured("a"))
        assertFalse(pressure.isPressured("b")) // paused
        assertFalse(pressure.isPressured("c")) // j3 is local-only
    }
}
