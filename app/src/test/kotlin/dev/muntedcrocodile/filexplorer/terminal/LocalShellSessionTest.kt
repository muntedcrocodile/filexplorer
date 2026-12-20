// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import org.junit.Assert.*
import org.junit.Test

class LocalShellSessionTest {
    private val sent = mutableListOf<String>()
    private val sync = LocalDirectorySync { _, path -> sent.add(path) }.apply { start() }
    private val ready = ShellProtocol.Message.Ready(ShellProtocol.VERSION)

    @Test fun waitsForReadyAndKeepsOnlyLatestRequest() {
        sync.handle(ShellProtocol.Message.Cwd("/unexpected"))
        assertNull(sync.cwd.value)
        sync.requestCd("/first")
        sync.requestCd("/next")
        assertTrue(sent.isEmpty())
        sync.handle(ready)
        sync.handle(ready)
        assertEquals(listOf("/next"), sent)
        sync.handle(ShellProtocol.Message.CdOk(2, "/next"))
        assertEquals("/next", sync.cwd.value)
        assertNull(sync.pendingCd.value)
    }

    @Test fun unavailableOrMismatchedChannelCannotPublishPaths() {
        sync.requestCd("/waiting")
        sync.handle(ShellProtocol.Message.Ready("unsupported"))
        sync.handle(ready)
        sync.handle(ShellProtocol.Message.Cwd("/unexpected"))
        assertTrue(sent.isEmpty())
        assertFalse(sync.syncAvailable.value)
        assertNull(sync.cwd.value)
        assertNull(sync.pendingCd.value)
        assertNotNull(sync.lastCdError.value)
    }

    @Test fun closureClearsPendingStateAndRejectsLateReports() {
        sync.handle(ready)
        sync.handle(ShellProtocol.Message.Cwd("/old"))
        sync.requestCd("/new")
        sync.stop(clearCwd = true)
        sync.handle(ShellProtocol.Message.CdOk(1, "/new"))
        sync.unavailable()
        assertFalse(sync.syncAvailable.value)
        assertNull(sync.pendingCd.value)
        assertNull(sync.lastCdError.value)
        assertNull(sync.cwd.value)
    }

    @Test fun eofCancelsRequestAndRestartRequiresNewHandshake() {
        sync.handle(ready)
        sync.requestCd("/new")
        sync.unavailable()
        assertNull(sync.pendingCd.value)
        assertNotNull(sync.lastCdError.value)
        sync.stop()
        sync.start()
        assertFalse(sync.syncAvailable.value)
        assertNull(sync.lastCdError.value)
        sync.handle(ready)
        assertTrue(sync.syncAvailable.value)
        assertEquals(listOf("/new"), sent)
    }
}
