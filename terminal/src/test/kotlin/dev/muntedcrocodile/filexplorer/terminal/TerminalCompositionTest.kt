// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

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

    private val modifiers = ModifierLatch()
    private fun slash(
        composing: TerminalComposition?,
        restart: () -> Unit = {},
        send: (String) -> Unit = { sent += it },
    ) = sendAfterComposition(composing, modifiers, { ctrl, alt ->
        TerminalKeys.encodeExtra(TerminalKeys.Extra.SLASH, ctrl, alt, false, false)
    }, send, restart)

    @Test fun extraSlashCommitsWordAndKeyBeforeRestart() {
        val current = connection(generation)
        assertTrue(slash(current, restart = {
            assertEquals(listOf("候補/"), sent)
            assertTrue(editable.isEmpty())
            current.cancel()
            generation++
            editable.append("next")
        }))
        assertFalse(current.commit())
        assertEquals("next", editable.toString())
        assertEquals(listOf("候補/"), sent)
    }

    @Test fun oneShotModifiersApplyOnlyToTheSlashAfterTheWord() {
        for ((modifier, suffix) in listOf(
            TerminalKeys.Extra.CTRL to "\u001f",
            TerminalKeys.Extra.ALT to "\u001b/",
        )) {
            editable.clear().append("cat")
            modifiers.tap(modifier)
            slash(connection(generation))
            slash(null)
            assertEquals(listOf("cat$suffix", "/"), sent)
            sent.clear()
        }
    }

    @Test fun flushWithoutAKeyLeavesTheLatchForTheNextKey() {
        editable.clear().append("cat")
        modifiers.tap(TerminalKeys.Extra.CTRL)
        assertTrue(sendAfterComposition(connection(generation), null, { _, _ -> null }, { sent += it }) {})
        assertTrue(modifiers.ctrlActive)
        editable.append("ls")
        assertTrue(sendAfterComposition(connection(generation), null, { _, _ -> "\r" }, { sent += it }) {})
        assertTrue(modifiers.ctrlActive)
        slash(null)
        assertEquals(listOf("cat", "ls\r", "\u001f"), sent)
        assertFalse(modifiers.ctrlActive)
    }

    @Test fun lockedCtrlOnlyModifiesTheKeysAfterComposedUnicodeAndNewlines() {
        editable.clear().append("c候補🙂\n")
        modifiers.lock(TerminalKeys.Extra.CTRL)
        slash(connection(generation))
        slash(null)
        assertEquals(listOf("c候補🙂\r\u001f", "\u001f"), sent)
    }

    @Test fun queueAdmitsTheEntireWordAndSlashOrNeither() {
        for (capacity in listOf(1, 3, 4)) {
            val queue = PtyInputQueue(capacity)
            val writes = mutableListOf<Boolean>()
            editable.clear().append("cat")
            slash(connection(generation)) {
                val bytes = it.toByteArray()
                writes += queue.input(bytes, 0, bytes.size)
            }
            assertEquals(listOf(capacity == 4), writes)
            if (capacity == 4) assertArrayEquals("cat/".toByteArray(), queue.take()!!.data)
            else assertTrue(queue.input(ByteArray(capacity), 0, capacity))
            assertTrue(sent.isEmpty())
        }
    }

    @Test fun staleCompositionCannotRestartOrSendAnExtraKeyToTheNewBinding() {
        val stale = connection(generation)
        generation++
        modifiers.tap(TerminalKeys.Extra.CTRL)
        assertFalse(slash(stale, restart = { fail("restarted replacement") }) { fail("sent stale key") })
        assertTrue(modifiers.ctrlActive)
        assertTrue(sent.isEmpty())
    }

    @Test fun extraKeyWithoutCompositionDoesNotRestartInput() {
        slash(null, restart = { fail("unnecessary restart") })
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
