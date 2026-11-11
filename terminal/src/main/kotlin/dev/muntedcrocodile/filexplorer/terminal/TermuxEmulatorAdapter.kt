package dev.muntedcrocodile.filexplorer.terminal

import android.view.KeyEvent
import com.termux.terminal.KeyHandler
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TerminalEmulator as VtEmulator
import dev.muntedcrocodile.filexplorer.core.*

/** Main-thread-confined emulator and mode-aware encoder. Output is never app-echoed.
 * OSC clipboard requests are ignored; copying/pasting must be explicit user actions. */
class TermuxEmulatorAdapter(size: TerminalSize, private val reply: (ByteArray) -> Unit, private val beforeReply: () -> Unit) : TerminalEmulator {
    constructor(size: TerminalSize, reply: (ByteArray) -> Unit) : this(size, reply, {})
    override val terminalType = TERM
    var composition: TerminalInput.Compose? = null
        private set
    private var inputSink: ((ByteArray) -> Unit)? = null
    private val output = object : TerminalOutput() {
        override fun beforeWrite() { if (inputSink == null) beforeReply() }
        override fun write(data: ByteArray, offset: Int, count: Int) { if (inputSink == null) beforeReply(); (inputSink ?: reply)(data.copyOfRange(offset, offset + count)) }
        override fun titleChanged(oldTitle: String?, newTitle: String?) {}
        override fun onCopyTextToClipboard(text: String?) {}
        override fun onPasteTextFromClipboard() {}
        override fun onBell() {}
        override fun onColorsChanged() {}
    }
    val screen = VtEmulator(output, size.validated().columns, size.rows, 2000, object : TerminalSessionClient {})
    override fun acceptOutput(bytes: ByteArray) { screen.append(bytes, bytes.size) }
    override fun resize(size: TerminalSize) { size.validated(); screen.resize(size.columns, size.rows) }
    override fun handleInput(input: TerminalInput, emit: (ByteArray) -> Unit) {
        inputSink = emit
        try {
            when (input) {
                is TerminalInput.Compose -> composition = input
                TerminalInput.CancelComposition -> composition = null
                is TerminalInput.Paste -> screen.paste(input.text)
                is TerminalInput.Key -> encodeKey(input.key.androidCode(), input.modifiers, emit)
                is TerminalInput.CommitText -> {
                    composition = null
                    input.text.codePoints().forEach { code ->
                        var cp = code
                        if (input.modifiers.control) cp = when (cp) {
                            in 97..122 -> cp - 96
                            in 65..90 -> cp - 64
                            32, 64, 50 -> 0
                            91, 51 -> 27
                            92, 52 -> 28
                            93, 53 -> 29
                            94, 54 -> 30
                            95, 55, 47 -> 31
                            63, 56 -> 127
                            else -> cp
                        }
                        val bytes = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)
                        emit(if (input.modifiers.alt) byteArrayOf(27) + bytes else bytes)
                    }
                }
            }
        } finally { inputSink = null }
    }
    /** Hardware keypad/function keys use the same upstream mode encoder as extra keys. */
    fun encodeKey(code: Int, modifiers: Modifiers, emit: (ByteArray) -> Unit, numLock: Boolean = false): Boolean {
        val flags = (if (modifiers.control) KeyHandler.KEYMOD_CTRL else 0) or
            (if (modifiers.alt) KeyHandler.KEYMOD_ALT else 0) or
            (if (modifiers.shift) KeyHandler.KEYMOD_SHIFT else 0) or
            (if (numLock) KeyHandler.KEYMOD_NUM_LOCK else 0)
        val encoded = KeyHandler.getCode(code, flags, screen.isCursorKeysApplicationMode, screen.isKeypadApplicationMode) ?: return false
        emit(encoded.toByteArray(Charsets.UTF_8))
        return true
    }
    companion object { const val TERM = "filexplorer-candidate" }
}

internal fun TerminalKey.androidCode(): Int = when (this) {
    TerminalKey.ESCAPE -> KeyEvent.KEYCODE_ESCAPE
    TerminalKey.TAB -> KeyEvent.KEYCODE_TAB
    TerminalKey.ENTER -> KeyEvent.KEYCODE_ENTER
    TerminalKey.BACKSPACE -> KeyEvent.KEYCODE_DEL
    TerminalKey.DELETE -> KeyEvent.KEYCODE_FORWARD_DEL
    TerminalKey.HOME -> KeyEvent.KEYCODE_MOVE_HOME
    TerminalKey.UP -> KeyEvent.KEYCODE_DPAD_UP
    TerminalKey.END -> KeyEvent.KEYCODE_MOVE_END
    TerminalKey.PAGE_UP -> KeyEvent.KEYCODE_PAGE_UP
    TerminalKey.LEFT -> KeyEvent.KEYCODE_DPAD_LEFT
    TerminalKey.DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
    TerminalKey.RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT
    TerminalKey.PAGE_DOWN -> KeyEvent.KEYCODE_PAGE_DOWN
}
