// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
import dev.muntedcrocodile.filexplorer.NotificationPrompt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class JobServiceAdapterTest {
    @Test fun refusedStartRevokesRequestAndIgnoresLatePromotion() {
        val events = mutableListOf<String>()
        val adapter = JobServiceAdapter<Unit> { events.add("stopped") }
        val session = ForegroundSession({ events.add("promoted") }, { events.add(it) })
        assertThrows(IllegalStateException::class.java) { adapter.start(session) { error("refused") } }
        assertTrue(session.revoked)
        adapter.promoted(Unit, FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertEquals(listOf(JobServiceAdapter.REFUSED, "stopped"), events)
    }

    @Test fun timeoutRevokesBeforeTeardown() {
        val events = mutableListOf<String>()
        val session = ForegroundSession({ events.add("promoted") }, { events.add("unavailable") })
        val adapter = JobServiceAdapter<Unit> {
            assertTrue(session.revoked)
            events.add("stopped")
        }
        adapter.start(session) {}
        adapter.promoted(Unit, FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        adapter.timeout(Unit)
        adapter.destroyed(Unit)
        assertEquals(listOf("promoted", "unavailable", "stopped"), events)
        assertEquals(null, adapter.running)
    }

    @Test fun idleTeardownHandlesLateStartAndIgnoresStaleStop() {
        val events = mutableListOf<String>()
        val adapter = JobServiceAdapter<Unit> { events.add("stopped") }
        fun session() = ForegroundSession({ events.add("promoted") }, { error("Unexpected refusal") })
        val old = session()
        adapter.start(old) {}
        adapter.idle(old)
        adapter.promoted(Unit, FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val active = session()
        adapter.start(active) {}
        adapter.promoted(Unit, FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        adapter.idle(old)
        assertEquals(Unit, adapter.running)
        adapter.idle(active)
        adapter.destroyed(Unit)
        assertEquals(listOf("stopped", "promoted", "stopped"), events)
        assertEquals(null, adapter.running)
    }

    @Test fun cancellingReservationLetsTheOtherSurfaceDispatchAndPersist() = runBlocking {
        withTimeout(30000) {
            val prompt = NotificationPrompt()
            val reserved = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            val first = launch {
                prompt.request(read = {
                    reserved.complete(Unit)
                    awaitCancellation()
                }, persist = { events.add("lost prompt") }) { events.add("ineligible") }
            }
            reserved.await()
            val second = launch(start = CoroutineStart.UNDISPATCHED) {
                prompt.request({ false }, { events.add("persisted") }) { events.add("launched") }
            }
            assertTrue(events.isEmpty())
            first.cancelAndJoin()
            second.join()
            assertEquals(listOf("launched", "persisted"), events)
        }
    }

    @Test fun failedDispatchIsRetryableAndSuccessSurvivesRestart() = runBlocking {
        val prompt = NotificationPrompt()
        var persisted = false
        var launches = 0
        prompt.request({ false }, { persisted = true }) { throw IllegalStateException("unregistered") }
        assertFalse(persisted)
        prompt.request({ false }, { persisted = true }) {
            assertFalse(persisted)
            launches++
        }
        assertTrue(persisted)
        prompt.request({ false }, { throw AssertionError("duplicate") }) { launches++ }
        var guidance = false
        NotificationPrompt().request({ persisted }, { throw AssertionError("duplicate") }, { guidance = true }) {
            launches++
        }
        assertTrue(guidance)
        assertEquals(1, launches)
    }

    @Test fun losingLifecycleAfterDispatchStillPersistsCompletion() = runBlocking {
        withTimeout(30000) {
            val prompt = NotificationPrompt()
            val saving = CompletableDeferred<Unit>()
            val allowSave = CompletableDeferred<Unit>()
            var persisted = false
            val first = launch {
                prompt.request({ false }, {
                    saving.complete(Unit)
                    allowSave.await()
                    persisted = true
                }) {}
            }
            saving.await()
            first.cancel()
            allowSave.complete(Unit)
            first.join()
            assertTrue(persisted)
        }
    }

    @Test fun failedFlagWriteIsRetriedWithoutPromptingAgain() = runBlocking {
        val prompt = NotificationPrompt()
        var stored = false
        var writes = 0
        var launches = 0
        val persist: suspend () -> Unit = {
            writes++
            if (writes == 1) throw java.io.IOException("disk full")
            stored = true
        }
        prompt.request({ stored }, persist) { launches++ }
        assertFalse(stored)
        prompt.request({ stored }, persist) { launches++ }
        assertTrue(stored)
        assertEquals(2, writes)
        var guidance = false
        NotificationPrompt().request({ stored }, { throw AssertionError("duplicate") }, { guidance = true }) { launches++ }
        assertTrue(guidance)
        assertEquals(1, launches)
    }
}
