// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.view.KeyEvent
import com.termux.terminal.KeyHandler

/** Pure key -> terminal byte encoding shared by the view, the extra-key strip and tests. */
object TerminalKeys {
    const val ESC = "\u001b"

    /**
     * Encodes one typed code point with modifiers. Ctrl maps to the C0 control character
     * the way xterm does (Ctrl+A = 0x01, Ctrl+Space/2/@ = NUL, Ctrl+[ / 3 = ESC, ...); Alt
     * prefixes ESC (meta sends escape). Code points without a control mapping are sent
     * unchanged when only Ctrl applies.
     */
    fun encodeCodePoint(codePoint: Int, ctrl: Boolean, alt: Boolean): String {
        // Normalise soft-keyboard Enter before Ctrl+J produces a literal LF.
        var cp = if (codePoint == '\n'.code) '\r'.code else codePoint
        if (ctrl) cp = controlCode(cp) ?: cp
        val text = String(Character.toChars(cp))
        return if (alt) ESC + text else text
    }

    /** Encode committed text, applying any requested modifiers only to the first code point. */
    internal fun encodeText(text: CharSequence, ctrl: Boolean = false, alt: Boolean = false): String = buildString {
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            append(encodeCodePoint(cp, ctrl && i == 0, alt && i == 0))
            i += Character.charCount(cp)
        }
    }

    /** The C0 control character for Ctrl+[codePoint], or null if none. */
    fun controlCode(codePoint: Int): Int? = when (codePoint) {
        in 'a'.code..'z'.code -> codePoint - 'a'.code + 1
        in 'A'.code..'Z'.code -> codePoint - 'A'.code + 1
        ' '.code, '2'.code, '@'.code -> 0
        '['.code, '3'.code -> 27
        '\\'.code, '4'.code -> 28
        ']'.code, '5'.code -> 29
        '^'.code, '6'.code, '~'.code -> 30
        '_'.code, '7'.code, '/'.code, '-'.code -> 31
        '?'.code, '8'.code -> 127
        else -> null
    }

    /**
     * Encodes a non-printing key (arrows, Home/End, PgUp/PgDn, Tab, Esc, Enter, Del, F-keys)
     * for the terminal's current cursor/keypad modes via Termux's [KeyHandler]. Returns null
     * for keys that produce text (handled by [encodeCodePoint]).
     */
    fun encodeKey(
        keyCode: Int, ctrl: Boolean, alt: Boolean, shift: Boolean,
        cursorApp: Boolean, keypadApp: Boolean,
    ): String? {
        var mode = 0
        if (ctrl) mode = mode or KeyHandler.KEYMOD_CTRL
        if (alt) mode = mode or KeyHandler.KEYMOD_ALT
        if (shift) mode = mode or KeyHandler.KEYMOD_SHIFT
        val code = KeyHandler.getCode(keyCode, mode, cursorApp, keypadApp) ?: return null
        // KeyHandler ignores Alt for these; meta-prefix them like xterm's metaSendsEscape.
        return if (alt && keyCode in ALT_PREFIXED) ESC + code else code
    }

    private val ALT_PREFIXED = setOf(
        KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN,
    )

    /** The keys on the extra-key strip, in display order (two rows of seven). */
    enum class Extra(val label: String, val description: String, val keyCode: Int = 0, val text: String? = null) {
        ESC("ESC", "Escape", keyCode = KeyEvent.KEYCODE_ESCAPE),
        SLASH("/", "Slash", text = "/"),
        DASH("-", "Dash", text = "-"),
        HOME("HOME", "Home", keyCode = KeyEvent.KEYCODE_MOVE_HOME),
        UP("↑", "Up arrow", keyCode = KeyEvent.KEYCODE_DPAD_UP),
        END("END", "End", keyCode = KeyEvent.KEYCODE_MOVE_END),
        PGUP("PGUP", "Page up", keyCode = KeyEvent.KEYCODE_PAGE_UP),
        TAB("TAB", "Tab", keyCode = KeyEvent.KEYCODE_TAB),
        CTRL("CTRL", "Control modifier"),
        ALT("ALT", "Alt modifier"),
        LEFT("←", "Left arrow", keyCode = KeyEvent.KEYCODE_DPAD_LEFT),
        DOWN("↓", "Down arrow", keyCode = KeyEvent.KEYCODE_DPAD_DOWN),
        RIGHT("→", "Right arrow", keyCode = KeyEvent.KEYCODE_DPAD_RIGHT),
        PGDN("PGDN", "Page down", keyCode = KeyEvent.KEYCODE_PAGE_DOWN);

        val isModifier: Boolean get() = this == CTRL || this == ALT
        /** Arrow and page keys auto-repeat while held. */
        val repeats: Boolean get() = this in setOf(UP, DOWN, LEFT, RIGHT, PGUP, PGDN)

        companion object {
            val ROWS: List<List<Extra>> = listOf(
                listOf(ESC, SLASH, DASH, HOME, UP, END, PGUP),
                listOf(TAB, CTRL, ALT, LEFT, DOWN, RIGHT, PGDN),
            )
        }
    }

    /** Encodes an extra key with the given modifiers. Modifier keys themselves encode to null. */
    fun encodeExtra(key: Extra, ctrl: Boolean, alt: Boolean, cursorApp: Boolean, keypadApp: Boolean): String? {
        if (key.isModifier) return null
        key.text?.let { return encodeCodePoint(it.codePointAt(0), ctrl, alt) }
        return encodeKey(key.keyCode, ctrl, alt, shift = false, cursorApp = cursorApp, keypadApp = keypadApp)
    }
}

/**
 * Latching Ctrl/Alt state of the extra-key strip. A tap arms the modifier for the next
 * key (from the strip, the soft keyboard or a hardware keyboard), after which it clears;
 * a long press locks it until tapped again.
 */
class ModifierLatch {
    enum class State { OFF, ONCE, LOCKED }

    var ctrl: State = State.OFF
        private set
    var alt: State = State.OFF
        private set

    private val listeners = mutableListOf<() -> Unit>()
    fun addListener(listener: () -> Unit) { listeners += listener }
    fun removeListener(listener: () -> Unit) { listeners -= listener }

    val ctrlActive: Boolean get() = ctrl != State.OFF
    val altActive: Boolean get() = alt != State.OFF

    fun tap(key: TerminalKeys.Extra) = update(key) { if (it == State.OFF) State.ONCE else State.OFF }
    fun lock(key: TerminalKeys.Extra) = update(key) { if (it == State.LOCKED) State.OFF else State.LOCKED }

    /** Returns (ctrl, alt) for the key being sent now and clears one-shot modifiers. */
    fun consume(): Pair<Boolean, Boolean> {
        val result = ctrlActive to altActive
        var changed = false
        if (ctrl == State.ONCE) { ctrl = State.OFF; changed = true }
        if (alt == State.ONCE) { alt = State.OFF; changed = true }
        if (changed) notifyChanged()
        return result
    }

    fun clear() {
        if (ctrl == State.OFF && alt == State.OFF) return
        ctrl = State.OFF; alt = State.OFF
        notifyChanged()
    }

    private fun update(key: TerminalKeys.Extra, transform: (State) -> State) {
        when (key) {
            TerminalKeys.Extra.CTRL -> ctrl = transform(ctrl)
            TerminalKeys.Extra.ALT -> alt = transform(alt)
            else -> return
        }
        notifyChanged()
    }

    private fun notifyChanged() = listeners.toList().forEach { it() }
}
