// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.EmptyCoroutineContext

/** What happens to a tab's SSH shell when its terminal comes on screen. These tests run the effect of the pane. */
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

    private val other = SshSession("two", "print", "/") { _, _ -> Idle() }

    private object NoNodes : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }

    /** An Activity with the pane's effect in it, and nothing drawn. */
    private inner class FakeActivity : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this)
        private val composition = Composition(NoNodes, Recomposer(EmptyCoroutineContext))
        /** What the pane was told last. */
        var entered = false

        /** Shows the terminal of [tab], or another page with null. */
        fun show(tab: String?) = composition.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides this) {
                if (tab != null) entered = sshTerminalEntered(tab, if (tab == "tab") session else other)
            }
        }
        fun start() { lifecycle.currentState = Lifecycle.State.RESUMED }
        fun stop() { lifecycle.currentState = Lifecycle.State.CREATED }
        fun destroy() {
            lifecycle.currentState = Lifecycle.State.DESTROYED
            composition.dispose()
        }
    }

    private var activity = FakeActivity().apply { start() }
    private fun enter() = activity.show("tab")
    private fun leave() = activity.show(null)
    private fun recreate() {
        activity.stop()
        activity.destroy()
        activity = FakeActivity()
        enter()
        activity.start()
    }
    private fun runAndEnd(code: Int) { connected.value = true; exit(code) }

    @After fun nothingOnScreen() { leave(); activity.destroy() }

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

    @Test fun aShellThatEndsOnScreenWaitsForTheUserAlsoInARecreatedActivity() {
        enter()
        runAndEnd(0)
        enter()
        recreate() // The phone was turned, or Android had destroyed the Activity behind another app.
        assertEquals(1, starts)
        assertEquals(0, session.exitCode.value)
        session.restart() // Reconnect
        assertEquals(2, starts)
    }

    @Test fun comingBackToTheAppStartsNothing() {
        enter()
        runAndEnd(0)
        repeat(2) { // The home screen, then the lock screen.
            activity.stop()
            activity.start()
            enter()
        }
        assertEquals(1, starts)
        assertEquals(0, session.exitCode.value)
        assertTrue("the message shows", activity.entered)
        leave()
        enter()
        assertEquals(2, starts)
    }

    @Test fun aShellThatEndedStartsAgainWhenAnotherTabWasOnScreen() {
        enter()
        runAndEnd(0)
        activity.show("other")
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
