package dev.muntedcrocodile.filexplorer.terminal

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger

/** Retained screen and ordered input pump. Main-thread API; owns no Activity or View.
 * A future SSH session can use this unchanged once it implements the core raw session seam. */
class TerminalEngine(val session: TerminalSession, initialSize: TerminalSize, scope: CoroutineScope) {
    private val listeners = mutableSetOf<() -> Unit>()
    private val input = Channel<ByteArray>(128)
    private val pendingBytes = AtomicInteger()
    val emulator = TermuxEmulatorAdapter(initialSize, ::enqueue)
    var modifiers = ModifierLatches()
        private set
    var state: ShellSessionState = ShellSessionState.Starting
        private set
    var lastFailure: Failure? = null
        private set
    private val owner = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val resizes = Channel<TerminalSize>(Channel.CONFLATED)
    private var size = initialSize
    private var disposed = false

    init {
        owner.launch {
            for (bytes in input) {
                try {
                    val result = session.writeInput(bytes)
                    if (result is Outcome.Failed) { lastFailure = result.failure; changed() }
                } finally { pendingBytes.addAndGet(-bytes.size) }
            }
        }
        owner.launch { session.observeOutput { emulator.acceptOutput(it); changed() } }
        owner.launch { session.observeEvents { event ->
            if (event is ShellEvent.StateChanged) { state = event.state; changed() }
        } }
        owner.launch { for (next in resizes) {
            val result = session.resize(next)
            if (result is Outcome.Failed) { lastFailure = result.failure; changed() }
        } }
    }
    /** Remove the subscription on detach. Reattach gets the same emulator, never output replay. */
    fun observeScreen(listener: () -> Unit): AutoCloseable {
        listeners.add(listener)
        listener()
        return AutoCloseable { listeners.remove(listener) }
    }
    private fun changed() { listeners.toList().forEach { it() } }
    private fun enqueue(bytes: ByteArray): Boolean {
        if (disposed || bytes.isEmpty()) return !disposed
        if (bytes.size > MAX_PENDING_BYTES || pendingBytes.get() + bytes.size > MAX_PENDING_BYTES) {
            lastFailure = Failure(FailureCode.IO, "Terminal input buffer is full; input was not sent")
            changed(); return false
        }
        pendingBytes.addAndGet(bytes.size)
        if (input.trySend(bytes).isFailure) {
            pendingBytes.addAndGet(-bytes.size)
            lastFailure = Failure(FailureCode.DISCONNECTED, "Terminal input queue is unavailable; input was not sent")
            changed(); return false
        }
        return true
    }
    fun send(event: TerminalInput): Boolean {
        if (disposed) return false
        // One user action (including bracket delimiters) becomes one ordered queue item.
        val (next, modified) = modifiers.apply(event)
        val bytes = ByteArrayOutputStream()
        emulator.handleInput(modified) { bytes.write(it) }
        val accepted = enqueue(bytes.toByteArray())
        if (accepted) modifiers = next
        changed()
        return accepted
    }
    /** The UI renders the exact core rows and reflects modifiers via observeScreen. */
    fun extraKey(key: ExtraKey): Boolean = when (key) {
        ExtraKey.ControlLatch -> { modifiers = modifiers.toggleControl(); changed(); true }
        ExtraKey.AltLatch -> { modifiers = modifiers.toggleAlt(); changed(); true }
        is ExtraKey.Key -> send(TerminalInput.Key(key.key))
        is ExtraKey.Text -> send(TerminalInput.CommitText(key.text))
    }
    fun hardwareKey(code: Int, held: Modifiers, numLock: Boolean): Boolean {
        val (_, event) = modifiers.apply(TerminalInput.Key(TerminalKey.ENTER, held))
        var accepted = true
        val handled = emulator.encodeKey(code, (event as TerminalInput.Key).modifiers, { accepted = enqueue(it) }, numLock)
        if (handled && accepted) { modifiers = ModifierLatches(); changed() }
        return handled
    }
    fun resize(next: TerminalSize) {
        next.validated()
        if (size == next || disposed) return
        size = next
        emulator.resize(next)
        resizes.trySend(next)
        changed()
    }
    internal fun dispose() {
        disposed = true
        listeners.clear()
        owner.cancel()
        input.close(); resizes.close()
    }
    companion object { private const val MAX_PENDING_BYTES = 1024 * 1024 }
}
