// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.view.inputmethod.InputConnectionWrapper
import org.junit.Assert.*
import org.junit.Test

class TerminalCompositionTest {
    private var focused = true
    private var generation = 1
    private val sent = mutableListOf<String>()
    private val editable = StringBuilder("候補")
    private fun connection(binding: Int) = TerminalComposition(
        active = { focused && binding == generation },
        text = { editable },
        clear = { editable.clear() },
        send = { sent += it },
    )

    private fun editor(current: TerminalComposition) = object : InputConnectionWrapper(null, false) {
        override fun finishComposingText() = current.commit()
    }

    @Test fun extraSlashCommitsWordBeforeRestartAndKey() {
        val current = connection(generation)
        val composing = editor(current)
        sendAfterComposition(composing, restart = {
            assertEquals(listOf("候補"), sent)
            assertTrue(editable.isEmpty())
            current.cancel()
            generation++
            editable.append("next")
        }) {
            assertEquals(2, generation)
            sent += checkNotNull(TerminalKeys.encodeExtra(TerminalKeys.Extra.SLASH, false, false, false, false))
        }
        assertFalse(composing.finishComposingText())
        assertEquals("next", editable.toString())
        assertEquals(listOf("候補", "/"), sent)
    }

    @Test fun staleCompositionCannotRestartOrSendAnExtraKeyToTheNewBinding() {
        val stale = editor(connection(generation))
        generation++
        sendAfterComposition(stale, restart = { fail("restarted replacement") }) { fail("sent stale key") }
        assertTrue(sent.isEmpty())
    }

    @Test fun extraKeyWithoutCompositionDoesNotRestartInput() {
        sendAfterComposition(null, restart = { fail("unnecessary restart") }) { sent += "/" }
        assertEquals(listOf("/"), sent)
    }

    @Test fun finishSendsOnceAndFocusLossDoesNotResend() {
        val current = connection(1)
        assertTrue(current.commit())
        assertTrue(current.commit())
        focused = false
        current.cancel()
        assertFalse(current.commit())
        assertEquals(listOf("候補"), sent)
    }

    @Test fun explicitCommitReplacesCompositionAndStaleFinishCannotFlushNewText() {
        val old = connection(1)
        assertTrue(old.commit("決定"))
        editable.append("discard")
        old.cancel()
        val replacement = connection(++generation)
        editable.append("new")
        assertFalse(old.commit())
        assertTrue(replacement.commit())
        assertEquals(listOf("決定", "new"), sent)
    }

    @Test fun nestedRestartKeepsTheFocusedReplacementConnection() {
        var running = false
        var current = connection(generation)
        val view = object : TerminalViewListener({ running }) {
            override fun onStarted() {
                current.cancel()
                current = connection(++generation)
                editable.append("replacement")
            }

            override fun onStopped() = current.cancel()
        }
        val owner = object : TerminalSession.Listener {
            override fun onExit(code: Int) {
                running = true
                view.onStarted()
            }
        }
        listOf(owner, view).forEach { it.onExit(0) }
        assertTrue(current.commit())
        assertEquals(listOf("replacement"), sent)
    }
}
