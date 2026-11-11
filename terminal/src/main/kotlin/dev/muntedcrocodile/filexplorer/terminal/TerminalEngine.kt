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
    private data class PendingInput(val ticket: InputTicket, val size: Int)
    private val registered = session as? RegisteredTerminalInput
    private val input = Channel<PendingInput>(128)
    private var replyIntent: InputIntent? = null
    private val pendingBytes = AtomicInteger()
    private val pendingItems = AtomicInteger()
    val emulator = TermuxEmulatorAdapter(initialSize, { bytes -> enqueueReply(bytes) }, ::beginReply)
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
            for (pending in input) {
                try {
                    when (val result = registered!!.flushInput(pending.ticket)) {
                        InputWriteOutcome.Written -> Unit
                        is InputWriteOutcome.Refused -> { lastFailure = result.failure; changed() }
                        is InputWriteOutcome.Unknown -> { lastFailure = Failure(FailureCode.AMBIGUOUS_OUTCOME, result.reason); changed() }
                    }
                } finally { pendingBytes.addAndGet(-pending.size); pendingItems.decrementAndGet() }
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
    private fun begin(origin: InputOrigin): InputIntent? = when (val result = registered?.beginInput(origin)) {
        is Outcome.Success -> result.value
        is Outcome.Failed -> { lastFailure = result.failure; changed(); null }
        null -> { lastFailure = Failure(FailureCode.DENIED, "Registered input owner required"); changed(); null }
    }
    private fun beginReply() { if (replyIntent == null) replyIntent = begin(InputOrigin.TERMINAL_RESPONSE) }
    private fun enqueueReply(bytes: ByteArray) {
        beginReply(); val intent = replyIntent; replyIntent = null
        if (intent != null) enqueue(intent, bytes)
    }
    private fun enqueue(intent: InputIntent, bytes: ByteArray): Boolean {
        if (disposed || bytes.size > 16384 || pendingBytes.get() + bytes.size > MAX_PENDING_BYTES || pendingItems.get() >= 128) {
            registered?.abandonInput(intent)
            lastFailure = Failure(FailureCode.IO, "Terminal input buffer is full; input was not sent"); changed(); return false
        }
        val result = registered?.encodeInput(intent, bytes)
        if (result !is Outcome.Success) { registered?.abandonInput(intent); lastFailure = (result as? Outcome.Failed)?.failure ?: Failure(FailureCode.DENIED, "Registered input required"); changed(); return false }
        pendingBytes.addAndGet(bytes.size); pendingItems.incrementAndGet()
        if (input.trySend(PendingInput(result.value, bytes.size)).isFailure) {
            pendingBytes.addAndGet(-bytes.size); pendingItems.decrementAndGet()
            lastFailure = Failure(FailureCode.IO, "Terminal writer capacity exhausted; ticket remains held"); changed(); return false
        }
        return true
    }
    fun send(event: TerminalInput): Boolean = send(event, when (event) {
        is TerminalInput.Compose, TerminalInput.CancelComposition, is TerminalInput.CommitText -> InputOrigin.IME
        is TerminalInput.Paste -> InputOrigin.PASTE
        is TerminalInput.Key -> InputOrigin.KEY
    })
    private fun send(event: TerminalInput, origin: InputOrigin): Boolean {
        if (disposed) return false
        val intent = begin(origin) ?: return false // BEFORE encoding or asynchronous write scheduling
        val text = when (event) { is TerminalInput.Compose -> event.text; is TerminalInput.CommitText -> event.text; is TerminalInput.Paste -> event.text; else -> "" }
        if (text.length > 4096) {
            registered?.abandonInput(intent); lastFailure = Failure(FailureCode.IO, "Terminal input exceeds bounded action size; not sent"); changed(); return false
        }
        val (next, modified) = modifiers.apply(event)
        val bytes = ByteArrayOutputStream()
        emulator.handleInput(modified) { bytes.write(it) }
        val accepted = enqueue(intent, bytes.toByteArray())
        if (accepted) modifiers = next
        changed()
        return accepted
    }
    /** The UI renders the exact core rows and reflects modifiers via observeScreen. */
    fun extraKey(key: ExtraKey): Boolean = when (key) {
        ExtraKey.ControlLatch -> { modifiers = modifiers.toggleControl(); changed(); true }
        ExtraKey.AltLatch -> { modifiers = modifiers.toggleAlt(); changed(); true }
        is ExtraKey.Key -> send(TerminalInput.Key(key.key), InputOrigin.EXTRA_KEY)
        is ExtraKey.Text -> send(TerminalInput.CommitText(key.text), InputOrigin.EXTRA_KEY)
    }
    fun hardwareKey(code: Int, held: Modifiers, numLock: Boolean): Boolean {
        if (disposed) return false
        val intent = begin(InputOrigin.HARDWARE_KEY) ?: return false
        val (_, event) = modifiers.apply(TerminalInput.Key(TerminalKey.ENTER, held))
        val bytes = ByteArrayOutputStream()
        val handled = emulator.encodeKey(code, (event as TerminalInput.Key).modifiers, { bytes.write(it) }, numLock)
        val accepted = enqueue(intent, bytes.toByteArray())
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
