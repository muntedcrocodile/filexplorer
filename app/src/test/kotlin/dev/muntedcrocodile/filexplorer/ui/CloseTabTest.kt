// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import android.content.Context
import android.content.ContextWrapper
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.terminal.SshSession
import dev.muntedcrocodile.filexplorer.terminal.SshSessions
import dev.muntedcrocodile.filexplorer.terminal.TerminalRegistry
import dev.muntedcrocodile.filexplorer.terminal.TerminalTransport
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class CloseTabTest {
    private class FakeTransport : TerminalTransport {
        var closed = false
        override fun start(cols: Int, rows: Int, onOutput: (ByteArray, Int) -> Unit, onExit: (Int) -> Unit) = Unit
        override fun write(bytes: ByteArray, offset: Int, length: Int) = Unit
        override fun resize(cols: Int, rows: Int) = Unit
        override fun close() { closed = true }
    }

    private val context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }
    private val none = LiveShells(local = false, ssh = false)

    @Test fun localShellIsLiveOnlyWhileItRuns() {
        val tab = "close-tab-local"
        try {
            assertEquals(none, liveShells(tab))
            // The terminal page was opened, but no shell was launched yet.
            val session = TerminalRegistry.getOrStart(context, tab, "/")
            assertEquals(none, liveShells(tab))
            session.terminal.attach(FakeTransport())
            assertEquals(LiveShells(local = true, ssh = false), liveShells(tab))
            // Ended from the notification: hung up, even before the process is reaped.
            TerminalRegistry.closeAll()
            assertEquals(none, liveShells(tab))
        } finally {
            TerminalRegistry.close(tab)
        }
    }

    @Test fun sshShellIsLiveOnlyOnceConnected() {
        lateinit var connected: MutableStateFlow<Boolean>
        val transport = FakeTransport()
        val session = SshSession("one", "print", "/") { _, flag -> connected = flag; transport }
        val same = Location.Remote("one", "/elsewhere", "me@one", "print")
        val other = Location.Remote("two", "/", "me@two", "print")
        assertEquals(none, liveShells(null, session))
        assertFalse(SshSessions.endsLiveShell(session, other))
        connected.value = true
        assertEquals(LiveShells(local = false, ssh = true), liveShells(null, session))
        assertFalse(SshSessions.endsLiveShell(session, same))
        assertTrue(SshSessions.endsLiveShell(session, other))
        assertTrue(SshSessions.endsLiveShell(session, same.copy(fingerprint = "changed")))
        assertFalse(SshSessions.endsLiveShell(null, other))
        session.close()
        assertTrue(transport.closed)
    }

    @Test fun onlyALiveShellNeedsAQuestion() {
        assertNull(closeTabQuestion(none))
        val local = closeTabQuestion(LiveShells(local = true, ssh = false))!!
        assertEquals("Close tab and end its shell?", local.title)
        assertEquals("Anything still running in this shell will stop.", local.text)
        val ssh = closeTabQuestion(LiveShells(local = false, ssh = true))!!
        assertTrue(ssh.text!!.contains("tmux"))
        val both = closeTabQuestion(LiveShells(local = true, ssh = true))!!
        assertEquals("Close tab and end its shells?", both.title)
    }

    @Test fun cancellingKeepsTheShell() {
        val tab = "close-tab-cancel"
        val transport = FakeTransport()
        try {
            TerminalRegistry.getOrStart(context, tab, "/").terminal.attach(transport)
            CloseTab.request(tab)
            assertEquals(tab, CloseTab.pending?.tabId)
            CloseTab.answer(false)
            assertNull(CloseTab.pending)
            assertFalse(transport.closed)
            assertTrue(liveShells(tab).local)
        } finally {
            TerminalRegistry.close(tab)
        }
    }
}
