@file:Suppress("DEPRECATION")
package dev.muntedcrocodile.filexplorer.terminal

import android.test.InstrumentationTestCase
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** Checks the actual View/InputConnection against a byte recorder. Not real-shell proof. */
class TerminalViewInstrumentedTest : InstrumentationTestCase() {
    private class Recorder : TerminalSession, RegisteredTerminalInput {
        private class Intent : InputIntent
        private class Ticket(val data: ByteArray) : InputTicket
        private val intents = java.util.IdentityHashMap<InputIntent, Boolean>()
        override fun beginInput(origin: InputOrigin): Outcome<InputIntent> = Outcome.Success(Intent().also { intents[it] = true })
        override fun abandonInput(intent: InputIntent): Outcome<Unit> { check(intents.remove(intent) != null); return Outcome.Success(Unit) }
        override fun encodeInput(intent: InputIntent, encodedBytes: ByteArray): Outcome<InputTicket> { check(intents.remove(intent) != null); return Outcome.Success(Ticket(encodedBytes.copyOf())) }
        override suspend fun flushInput(ticket: InputTicket): InputWriteOutcome { val data = (ticket as Ticket).data; if (data.isNotEmpty()) bytes.send(data); return InputWriteOutcome.Written }
        override val id = SessionId("view-test")
        val bytes = Channel<ByteArray>(128)
        override suspend fun writeInput(encodedBytes: ByteArray): Outcome<Unit> { bytes.send(encodedBytes); return Outcome.Success(Unit) }
        override suspend fun resize(size: TerminalSize) = Outcome.Success(Unit)
        override suspend fun observeOutput(emit: suspend (ByteArray) -> Unit): Outcome<Unit> = awaitCancellation()
        override suspend fun observeEvents(emit: suspend (ShellEvent) -> Unit): Outcome<Unit> = awaitCancellation()
        override suspend fun requestDirectory(requestId: NavigationRequestId, location: Location) = Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Test recorder"))
        override suspend fun requestSafeBoundary(requestId: NavigationRequestId) = Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Test recorder"))
        override suspend fun close() = Outcome.Success(Unit)
    }
    fun testImeCompositionUnicodePasteModifiersAndHardwareKeys() = runBlocking {
        val recorder = Recorder()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var cleanup: TerminalEngine? = null
        lateinit var engine: TerminalEngine
        lateinit var view: FileXplorerTerminalView
        try {
            instrumentation.runOnMainSync {
                engine = TerminalEngine(recorder, TerminalSize(80, 24, 640, 480), scope)
                cleanup = engine
                view = FileXplorerTerminalView(instrumentation.targetContext)
                view.bind(engine)
                val editor = EditorInfo()
                val input = view.onCreateInputConnection(editor)
                assertTrue(editor.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
                input.setComposingText("に", 1)
                input.setComposingText("日本🙂", 1)
                assertTrue(recorder.bytes.tryReceive().isFailure)
                input.commitText("日本🙂", 1)
                input.finishComposingText() // must not commit twice
            }
            assertEquals("日本🙂", withTimeout(3000) { recorder.bytes.receive() }.toString(Charsets.UTF_8))
            instrumentation.runOnMainSync {
                assertTrue(recorder.bytes.tryReceive().isFailure)
                val input = view.onCreateInputConnection(EditorInfo())
                input.setComposingText("abcd", 1)
                android.text.Selection.setSelection((input as android.view.inputmethod.BaseInputConnection).editable, 2)
                input.deleteSurroundingText(1, 1)
                input.finishComposingText() // selection in the middle removes b/c, commits ad
                input.setComposingText("a🙂", 1)
                input.deleteSurroundingTextInCodePoints(1, 0)
                input.finishComposingText()
                view.extraKey(ExtraKey.ControlLatch)
                input.commitText("c", 1)
                assertFalse(engine.modifiers.control)
                view.extraKey(ExtraKey.AltLatch)
                input.commitText("x", 1)
                engine.emulator.acceptOutput("\u001b[?1h\u001b[?2004h".toByteArray())
                view.extraKey(ExtraKey.Key(TerminalKey.UP))
                view.paste("one\ntwo")
                view.onKeyDown(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN))
                input.deleteSurroundingText(1, 1)
                input.closeConnection()
                view.unbind()
            }
            val expected = listOf("ad", "a", "\u0003", "\u001bx", "\u001bOA", "\u001b[200~one\rtwo\u001b[201~", "\u001bOB", "\u007f", "\u001b[3~")
            for (bytes in expected) assertEquals(bytes, withTimeout(3000) { recorder.bytes.receive() }.toString(Charsets.UTF_8))
            assertTrue(recorder.bytes.tryReceive().isFailure)
        } finally {
            instrumentation.runOnMainSync { cleanup?.dispose() }
            scope.cancel()
        }
    }
    fun testInputBufferRejectionPreservesModifierAndAllowsRetry() = runBlocking {
        val recorder = Recorder()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var cleanup: TerminalEngine? = null
        try {
            instrumentation.runOnMainSync {
                val engine = TerminalEngine(recorder, TerminalSize(80, 24, 0, 0), scope)
                cleanup = engine
                engine.extraKey(ExtraKey.ControlLatch)
                assertFalse(engine.send(TerminalInput.CommitText("x".repeat(1024 * 1024 + 1))))
                assertEquals(FailureCode.IO, engine.lastFailure?.code)
                assertTrue(engine.modifiers.control)
                assertTrue(engine.send(TerminalInput.CommitText("c")))
                assertFalse(engine.modifiers.control)
            }
            assertEquals("\u0003", withTimeout(3000) { recorder.bytes.receive() }.toString(Charsets.UTF_8))
            assertTrue(recorder.bytes.tryReceive().isFailure)
        } finally {
            instrumentation.runOnMainSync { cleanup?.dispose() }
            scope.cancel()
        }
    }

}
