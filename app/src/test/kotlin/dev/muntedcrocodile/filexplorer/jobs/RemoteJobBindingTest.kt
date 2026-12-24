// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.remote.RemoteCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class RemoteJobBindingTest {
    @get:Rule val temp = TemporaryFolder()
    private val original = Location.Remote("profile", "/folder/archive", "old server", "first")
    private val spec = JSONObject().put("sources", JSONArray()
        .put(Location.Archive(original, "child").toJson())
        .put(original.copy(path = "/another").toJson()))

    @Test fun distinctProfilesIncludeLegacyAndNestedLocations() {
        val input = spec.put("dest", original.copy(fingerprint = null).toJson())
        assertEquals(setOf(original.copy(path = "/"), original.copy(path = "/", fingerprint = null)), remoteBindings(input).toSet())
    }

    @Test fun staleRecoveryAndExplicitResumeNeverPromote() = runBlocking {
        val owner = Executors.newSingleThreadExecutor()
        val journal = JobJournal(temp.root)
        val promoted = AtomicBoolean(false)
        val foreground = object : JobForeground {
            override fun start(session: ForegroundSession) { promoted.set(true) }
            override fun stop(session: ForegroundSession) {}
        }
        try {
            val id = java.util.UUID.randomUUID().toString()
            journal.write(JobRecord(JobSnapshot(id, "test", "Job", JobStatus.RUNNING), spec))
            val queue = JobQueue({ journal }, emptyMap(), foreground, { error("No Android context") }, owner) {
                it.fingerprint == "replacement"
            }
            queue.start()
            withTimeout(5000) { queue.loaded.first { it } }
            val recovered = queue.jobs.value.single()
            assertEquals(JobStatus.PAUSED, recovered.status)
            assertEquals(listOf(original.copy(path = "/")), recovered.remoteBindings)
            assertTrue(recovered.current!!.contains("unavailable"))
            queue.resume(id)
            owner.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(JobStatus.PAUSED, queue.jobs.value.single().status)
            assertFalse(promoted.get())
        } finally {
            owner.shutdown()
            assertTrue(owner.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun staleRestartKeepsItsConfirmation() = runBlocking {
        val owner = Executors.newSingleThreadExecutor()
        val journal = JobJournal(temp.root)
        val foreground = object : JobForeground {
            override fun start(session: ForegroundSession) {}
            override fun stop(session: ForegroundSession) {}
        }
        try {
            val id = java.util.UUID.randomUUID().toString()
            journal.write(JobRecord(JobSnapshot(id, "ops.delete", "Delete", JobStatus.RUNNING), spec))
            val queue = JobQueue({ journal }, emptyMap(), foreground, { error("No Android context") }, owner) { false }
            queue.start()
            withTimeout(5000) { queue.loaded.first { it } }
            val note = queue.jobs.value.single().current!!
            assertTrue(note.startsWith(UNAVAILABLE_REMOTE))
            assertTrue(note.contains("confirm deletion"))
            queue.resume(id)
            owner.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(note, queue.jobs.value.single().current)
            assertEquals("Choose Resume to confirm deletion after restart.", withoutRemoteNote(note))
            assertNull(withoutRemoteNote(withRemoteNote(null)))
        } finally {
            owner.shutdown()
            assertTrue(owner.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun staleQueuedJobPausesAtAdmissionWithoutRunning() = runBlocking {
        val owner = Executors.newSingleThreadExecutor()
        val journal = JobJournal(temp.root)
        val ran = AtomicBoolean(false)
        val stopped = AtomicBoolean(false)
        val foreground = object : JobForeground {
            override fun start(session: ForegroundSession) { session.promoted() }
            override fun stop(session: ForegroundSession) { stopped.set(true) }
        }
        val kind = object : JobKind {
            override val kind = "test"
            override suspend fun run(spec: JSONObject, ctx: JobContext) { ran.set(true) }
        }
        try {
            val queue = JobQueue({ journal }, mapOf("test" to kind), foreground, { error("No Android context") }, owner) { false }
            queue.start()
            withTimeout(5000) { queue.loaded.first { it } }
            val id = queue.submit("test", "Job", spec)
            withTimeout(5000) { queue.jobs.first { jobs -> jobs.any { it.id == id && it.status == JobStatus.PAUSED } } }
            owner.submit {}.get(5, TimeUnit.SECONDS)
            val job = queue.jobs.value.single()
            assertTrue(job.current!!.startsWith(UNAVAILABLE_REMOTE))
            assertFalse(ran.get())
            assertTrue(stopped.get())
        } finally {
            owner.shutdown()
            assertTrue(owner.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun cancelReleasesBlockedRemoteCall() = runBlocking {
        val owner = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val foreground = object : JobForeground {
            override fun start(session: ForegroundSession) = session.promoted()
            override fun stop(session: ForegroundSession) { stopped.countDown() }
        }
        val kind = object : JobKind {
            override val kind = "test"
            override suspend fun run(spec: JSONObject, ctx: JobContext) {
                checkNotNull(RemoteCancellation.current).onCancel { released.countDown() }.use {
                    entered.countDown()
                    released.await(5, TimeUnit.SECONDS)
                }
            }
        }
        try {
            val queue = JobQueue({ JobJournal(temp.root) }, mapOf("test" to kind), foreground,
                { error("No Android context") }, owner) { true }
            queue.start()
            val id = queue.submit("test", "Job", spec)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            queue.cancel(id)
            assertTrue(released.await(5, TimeUnit.SECONDS))
            assertTrue(stopped.await(5, TimeUnit.SECONDS))
            withTimeout(5000) { queue.jobs.first { it.single().status == JobStatus.CANCELLED } }
            Unit
        } finally {
            released.countDown()
            owner.shutdown()
            assertTrue(owner.awaitTermination(5, TimeUnit.SECONDS))
        }
    }
}
