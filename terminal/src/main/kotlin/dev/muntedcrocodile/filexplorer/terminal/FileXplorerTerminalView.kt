package dev.muntedcrocodile.filexplorer.terminal

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.util.AttributeSet
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import com.termux.view.TerminalRenderer
import dev.muntedcrocodile.filexplorer.core.*
import kotlin.math.max

/** Native emulator surface for the approved Wrap workspace. No command field or Send action.
 * Main thread only. bind() attaches a retained engine; unbind()/detach never kills its PTY.
 * The app owns the approved extra-key strip; call extraKey() to preserve this View's focus. */
class FileXplorerTerminalView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val textSize = (14 * resources.displayMetrics.scaledDensity).toInt().coerceAtLeast(1)
    private val renderer = TerminalRenderer(textSize, Typeface.MONOSPACE)
    private var engine: TerminalEngine? = null
    private var subscription: AutoCloseable? = null
    private var connection: TerminalConnection? = null
    private var topRow = 0
    private var lastY = 0f
    private var moved = false
    private var deadAccent = 0
    init {
        isFocusable = true
        isFocusableInTouchMode = true
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        contentDescription = "Interactive terminal"
    }
    fun bind(engine: TerminalEngine) {
        unbind()
        this.engine = engine
        if (isAttachedToWindow) subscribe()
        updateSize()
        invalidate()
    }
    fun unbind() {
        connection?.discardComposition(); connection = null
        subscription?.close(); subscription = null
        engine = null
        invalidate()
    }
    private fun subscribe() {
        subscription?.close()
        subscription = engine?.observeScreen {
            val screen = engine?.emulator?.screen
            if (screen != null) {
                if (screen.isAlternateBufferActive) topRow = 0
                else if (topRow < 0) topRow = (topRow - screen.scrollCounter).coerceAtLeast(-screen.screen.activeTranscriptRows)
                screen.clearScrollCounter()
            }
            invalidate()
        }
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); subscribe() }
    override fun onDetachedFromWindow() {
        connection?.discardComposition(); connection = null
        subscription?.close(); subscription = null
        super.onDetachedFromWindow()
    }
    fun extraKey(key: ExtraKey): Boolean {
        requestFocus()
        return engine?.extraKey(key) ?: false
    }
    fun paste(text: String): Boolean { topRow = 0; return engine?.send(TerminalInput.Paste(text)) ?: false }
    /** Explicit copy action; does not persist transcripts. Coordinates are terminal cells. */
    fun selectedText(x1: Int, y1: Int, x2: Int, y2: Int): String = engine?.emulator?.screen?.getSelectedText(x1, y1, x2, y2).orEmpty()
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { updateSize() }
    private fun updateSize() {
        if (width <= 0 || height <= 0) return
        engine?.resize(TerminalSize(max(2, (width / renderer.fontWidth).toInt()), max(2, height / renderer.fontLineSpacing), width.coerceAtMost(65535), height.coerceAtMost(65535)))
    }
    override fun onDraw(canvas: Canvas) {
        val emulator = engine?.emulator ?: return
        canvas.drawColor(emulator.screen.mColors.mCurrentColors[com.termux.terminal.TextStyle.COLOR_INDEX_BACKGROUND])
        renderer.render(emulator.screen, canvas, topRow, -1, -1, -1, -1)
        // Uncommitted IME text stays ephemeral, outside the VT screen. Do not draw it here:
        // only PTY/program output may echo text, including while a password reader disables ECHO.
    }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lastY = event.y; moved = false; return true }
            MotionEvent.ACTION_MOVE -> {
                val delta = ((event.y - lastY) / renderer.fontLineSpacing).toInt()
                if (delta != 0) {
                    moved = true; lastY = event.y
                    val emulator = engine?.emulator?.screen
                    if (emulator != null && !emulator.isAlternateBufferActive) {
                        topRow = (topRow - delta).coerceIn(-emulator.screen.activeTranscriptRows, 0); invalidate()
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> { if (!moved) performClick(); return true }
        }
        return true
    }
    override fun performClick(): Boolean {
        super.performClick(); requestFocus()
        context.getSystemService(InputMethodManager::class.java).showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
        return true
    }
    override fun onCheckIsTextEditor() = true
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_NONE
        outAttrs.initialSelStart = 0; outAttrs.initialSelEnd = 0
        connection?.discardComposition()
        return TerminalConnection().also { connection = it }
    }
    private fun committed(text: String): Boolean { topRow = 0; return engine?.send(TerminalInput.CommitText(text)) ?: false }
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (KeyEvent.isModifierKey(keyCode)) return super.onKeyDown(keyCode, event)
        if (event.isCtrlPressed && event.isShiftPressed && keyCode == KeyEvent.KEYCODE_V) {
            val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
            if (clip != null && clip.itemCount > 0) paste(clip.getItemAt(0).coerceToText(context).toString())
            return true
        }
        val held = Modifiers(event.isCtrlPressed, event.isAltPressed, event.isShiftPressed)
        if (engine?.hardwareKey(keyCode, held, event.isNumLockOn) == true) { topRow = 0; return true }
        val meta = event.metaState and (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK).inv()
        var cp = event.getUnicodeChar(meta)
        if (cp and KeyCharacterMap.COMBINING_ACCENT != 0) { deadAccent = cp and KeyCharacterMap.COMBINING_ACCENT_MASK; return true }
        if (cp == 0) return super.onKeyDown(keyCode, event)
        if (deadAccent != 0) {
            val combined = KeyCharacterMap.getDeadChar(deadAccent, cp)
            if (combined != 0) cp = combined else committed(String(Character.toChars(deadAccent)))
            deadAccent = 0
        }
        topRow = 0
        return engine?.send(TerminalInput.CommitText(String(Character.toChars(cp)), held)) ?: false
    }
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean = if (keyCode == KeyEvent.KEYCODE_BACK || KeyEvent.isModifierKey(keyCode)) super.onKeyUp(keyCode, event) else true
    @Suppress("DEPRECATION")
    override fun onKeyMultiple(keyCode: Int, count: Int, event: KeyEvent): Boolean = event.characters?.let { committed(it) } ?: super.onKeyMultiple(keyCode, count, event)

    private inner class TerminalConnection : BaseInputConnection(this@FileXplorerTerminalView, true) {
        private val composing = SpannableStringBuilder()
        override fun getEditable(): Editable = composing
        override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
            composing.replace(0, composing.length, text)
            val cursor = (if (newCursorPosition > 0) composing.length + newCursorPosition - 1 else newCursorPosition).coerceIn(0, composing.length)
            android.text.Selection.setSelection(composing, cursor)
            return engine?.send(TerminalInput.Compose(composing.toString(), cursor, cursor)) ?: false
        }
        override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
            discardComposition()
            return committed(text.toString())
        }
        override fun finishComposingText(): Boolean {
            val text = composing.toString()
            discardComposition()
            return text.isEmpty() || committed(text)
        }
        fun discardComposition() { composing.clear(); engine?.send(TerminalInput.CancelComposition) }
        override fun closeConnection() { discardComposition(); super.closeConnection() }
        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            if (beforeLength < 0 || afterLength < 0 || beforeLength > 4096 || afterLength > 4096) return false
            if (composing.isNotEmpty()) {
                val start = android.text.Selection.getSelectionStart(composing).coerceAtLeast(0)
                val end = android.text.Selection.getSelectionEnd(composing).coerceAtLeast(start)
                val from = (start - beforeLength).coerceAtLeast(0)
                val to = (end + afterLength).coerceAtMost(composing.length)
                composing.delete(from, to)
                return setComposingText(composing.toString(), 1)
            }
            repeat(beforeLength) { if (engine?.send(TerminalInput.Key(TerminalKey.BACKSPACE)) != true) return false }
            repeat(afterLength) { if (engine?.send(TerminalInput.Key(TerminalKey.DELETE)) != true) return false }
            return true
        }
        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
            if (composing.isEmpty()) return deleteSurroundingText(beforeLength, afterLength)
            if (beforeLength < 0 || afterLength < 0) return false
            val cursor = android.text.Selection.getSelectionStart(composing).coerceIn(0, composing.length)
            val before = composing.toString().codePointCount(0, cursor).coerceAtMost(beforeLength)
            val after = composing.toString().codePointCount(cursor, composing.length).coerceAtMost(afterLength)
            val from = Character.offsetByCodePoints(composing, cursor, -before)
            val to = Character.offsetByCodePoints(composing, cursor, after)
            composing.delete(from, to)
            return setComposingText(composing.toString(), 1)
        }
        override fun sendKeyEvent(event: KeyEvent): Boolean = this@FileXplorerTerminalView.dispatchKeyEvent(event)
        override fun performEditorAction(actionCode: Int): Boolean = engine?.send(TerminalInput.Key(TerminalKey.ENTER)) ?: false
        override fun performContextMenuAction(id: Int): Boolean {
            if (id != android.R.id.paste && id != android.R.id.pasteAsPlainText) return false
            val clip = context.getSystemService(ClipboardManager::class.java).primaryClip ?: return true
            return clip.itemCount == 0 || paste(clip.getItemAt(0).coerceToText(context).toString())
        }
    }
}
