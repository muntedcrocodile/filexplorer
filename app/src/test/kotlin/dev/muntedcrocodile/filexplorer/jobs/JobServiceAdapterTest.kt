// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
import dev.muntedcrocodile.filexplorer.NotificationPermission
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

    @Test fun jobsAndTerminalShareOnePersistedPromptInEitherOrder() {
        var persisted = false
        fun claim() = NotificationPermission.claim({ persisted }, { persisted = true; true })
        assertFalse(NotificationPermission.claim({ false }, { false }))
        assertTrue(claim())
        assertFalse(claim())
        assertFalse(NotificationPermission.claim({ persisted }, { error("Already asked") }))
    }
}
