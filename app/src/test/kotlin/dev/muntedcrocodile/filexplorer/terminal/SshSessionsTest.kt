// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What happens to a tab's SSH shell when its terminal comes on screen. The functions here are called as the pane does. */
class SshSessionsTest {
    private open class Idle : TerminalTransport {
        override fun start(cols: Int, rows: Int, onOutput: (bytes: ByteArray, length: Int) -> Unit, onExit: (code: Int) -> Unit) = Unit
        override fun write(bytes: ByteArray, offset: Int, length: Int) = Unit
        override fun resize(cols: Int, rows: Int) = Unit
        override fun close() = Unit
    }

    private var starts = 0
    private lateinit var connected: MutableStateFlow<Boolean>
    private lateinit var exit: (Int) -> Unit

    private val session = SshSession("one", "print", "/") { _, flag ->
        connected = flag
        object : Idle() {
            override fun start(cols: Int, rows: Int, onOutput: (bytes: ByteArray, length: Int) -> Unit, onExit: (code: Int) -> Unit) {
                starts++
                exit = onExit
            }
        }
    }.apply {
        // A plain JVM has no main looper.
        TerminalSession::class.java.methods.single { it.name.startsWith("setPost") }.invoke(terminal, { r: Runnable -> r.run() })
    }

    private fun enter() = SshSessions.entered("tab", session)
    private fun leave() = SshSessions.left(recreating = false)
    private fun turn() { SshSessions.left(recreating = true); enter() }
    private fun runAndEnd(code: Int) { connected.value = true; exit(code) }

    @After fun nothingOnScreen() = leave()

    @Test fun aShellThatEndedStartsAgainOnceWhenItsTerminalComesOnScreen() {
        enter()
        assertEquals(1, starts)
        for ((times, code) in listOf(0, 3).withIndex()) {
            runAndEnd(code)
            assertEquals(code, session.exitCode.value)
            leave()
            assertEquals("not while nobody looks", times + 1, starts)
            enter()
            assertEquals(times + 2, starts)
            assertNull(session.exitCode.value)
            assertFalse(session.connected.value)
            enter()
            assertEquals("once", times + 2, starts)
        }
    }

    @Test fun aShellThatEndsOnScreenWaitsForTheUserAlsoWhenThePhoneIsTurned() {
        enter()
        runAndEnd(0)
        enter()
        turn()
        assertEquals(1, starts)
        assertEquals(0, session.exitCode.value)
        session.restart() // Reconnect
        assertEquals(2, starts)
    }

    @Test fun aShellThatEndedStartsAgainWhenAnotherTabWasOnScreen() {
        enter()
        runAndEnd(0)
        SshSessions.entered("other", SshSession("two", "print", "/") { _, _ -> Idle() })
        assertEquals(1, starts)
        enter()
        assertEquals(2, starts)
    }

    @Test fun aConnectionThatFailedOrWasLostWaitsForTheUser() {
        enter()
        exit(-1) // A failed or cancelled sign-in, a refused key or a refused permission.
        leave()
        enter()
        assertEquals(1, starts)
        session.restart()
        runAndEnd(-1) // The connection was lost.
        leave()
        enter()
        assertEquals(2, starts)
        assertEquals(-1, session.exitCode.value)
    }

    @Test fun aRestartThatFailsIsNotRepeated() {
        enter()
        runAndEnd(0)
        leave()
        enter()
        exit(-1) // For example, the user cancelled the question for the password.
        leave()
        enter()
        assertEquals(2, starts)
    }

    @Test fun aRunningShellStays() {
        enter()
        connected.value = true
        leave()
        enter()
        assertEquals(1, starts)
        assertTrue(session.isLive)
    }
}
