// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.view.KeyEvent
import dev.muntedcrocodile.filexplorer.terminal.TerminalKeys.Extra
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TerminalKeysTest {
    private fun cp(c: Char) = c.code

    @Test fun ordinaryImeCommitStillAppliesModifiersToOnlyTheFirstCodePoint() {
        assertEquals("\u0003at\r", TerminalKeys.encodeText("cat\n", ctrl = true))
        assertEquals("\u001b🙂cat", TerminalKeys.encodeText("🙂cat", alt = true))
    }

    @Test fun plainTextPassesThroughAndEnterIsCarriageReturn() {
        assertEquals("a", TerminalKeys.encodeCodePoint(cp('a'), false, false))
        assertEquals("😀", TerminalKeys.encodeCodePoint(0x1F600, false, false))
        assertEquals("\r", TerminalKeys.encodeCodePoint(cp('\n'), false, false))
    }

    @Test fun ctrlJStaysDistinctFromEnterAndCtrlM() {
        assertEquals("\n", TerminalKeys.encodeCodePoint(cp('j'), true, false))
        assertEquals("\u001b\n", TerminalKeys.encodeCodePoint(cp('J'), true, true))
        assertEquals("\r", TerminalKeys.encodeCodePoint(cp('m'), true, false))
        assertEquals("\r", TerminalKeys.encodeCodePoint(cp('\n'), true, false))
    }

    @Test fun ctrlLettersBecomeControlCharacters() {
        assertEquals("\u0003", TerminalKeys.encodeCodePoint(cp('c'), ctrl = true, alt = false))
        assertEquals("\u0003", TerminalKeys.encodeCodePoint(cp('C'), ctrl = true, alt = false))
        assertEquals("\u0004", TerminalKeys.encodeCodePoint(cp('d'), ctrl = true, alt = false))
        assertEquals("\u001a", TerminalKeys.encodeCodePoint(cp('z'), ctrl = true, alt = false))
        assertEquals("\u000c", TerminalKeys.encodeCodePoint(cp('l'), ctrl = true, alt = false))
        assertEquals("\u0000", TerminalKeys.encodeCodePoint(cp(' '), ctrl = true, alt = false))
        assertEquals("\u001b", TerminalKeys.encodeCodePoint(cp('['), ctrl = true, alt = false))
        assertEquals("\u001f", TerminalKeys.encodeCodePoint(cp('/'), ctrl = true, alt = false))
        assertEquals("\u007f", TerminalKeys.encodeCodePoint(cp('?'), ctrl = true, alt = false))
        // No control mapping: the character itself.
        assertEquals("é", TerminalKeys.encodeCodePoint(cp('é'), ctrl = true, alt = false))
    }

    @Test fun altPrefixesEscape() {
        assertEquals("\u001bb", TerminalKeys.encodeCodePoint(cp('b'), ctrl = false, alt = true))
        assertEquals("\u001b\u0003", TerminalKeys.encodeCodePoint(cp('c'), ctrl = true, alt = true))
    }

    @Test fun arrowsFollowCursorKeyMode() {
        assertEquals("\u001b[A", TerminalKeys.encodeKey(KeyEvent.KEYCODE_DPAD_UP, false, false, false, cursorApp = false, keypadApp = false))
        assertEquals("\u001bOA", TerminalKeys.encodeKey(KeyEvent.KEYCODE_DPAD_UP, false, false, false, cursorApp = true, keypadApp = false))
        assertEquals("\u001b[1;5D", TerminalKeys.encodeKey(KeyEvent.KEYCODE_DPAD_LEFT, true, false, false, cursorApp = true, keypadApp = false))
        assertEquals("\u001b[1;3C", TerminalKeys.encodeKey(KeyEvent.KEYCODE_DPAD_RIGHT, false, true, false, cursorApp = false, keypadApp = false))
        assertEquals("\u001b[1;2H", TerminalKeys.encodeKey(KeyEvent.KEYCODE_MOVE_HOME, false, false, true, cursorApp = false, keypadApp = false))
    }

    @Test fun specialKeys() {
        assertEquals("\r", TerminalKeys.encodeKey(KeyEvent.KEYCODE_ENTER, false, false, false, false, false))
        assertEquals("\u007f", TerminalKeys.encodeKey(KeyEvent.KEYCODE_DEL, false, false, false, false, false))
        assertEquals("\u001b\u007f", TerminalKeys.encodeKey(KeyEvent.KEYCODE_DEL, false, true, false, false, false))
        assertEquals("\u001b[Z", TerminalKeys.encodeKey(KeyEvent.KEYCODE_TAB, false, false, true, false, false))
        assertEquals("\u001b\t", TerminalKeys.encodeKey(KeyEvent.KEYCODE_TAB, false, true, false, false, false))
        assertEquals("\u001b\u001b", TerminalKeys.encodeKey(KeyEvent.KEYCODE_ESCAPE, false, true, false, false, false))
        assertNull(TerminalKeys.encodeKey(KeyEvent.KEYCODE_A, false, false, false, false, false))
        assertNull(TerminalKeys.encodeKey(KeyEvent.KEYCODE_SPACE, false, false, false, false, false))
        assertEquals("\u0000", TerminalKeys.encodeKey(KeyEvent.KEYCODE_SPACE, true, false, false, false, false))
    }

    @Test fun extraKeyLayoutIsTheTwoRowReference() {
        assertEquals(
            listOf(listOf("ESC", "/", "-", "HOME", "↑", "END", "PGUP"), listOf("TAB", "CTRL", "ALT", "←", "↓", "→", "PGDN")),
            Extra.ROWS.map { row -> row.map { it.label } },
        )
    }

    @Test fun extraKeysEncodeForCurrentModes() {
        fun enc(k: Extra, ctrl: Boolean = false, alt: Boolean = false, app: Boolean = false) =
            TerminalKeys.encodeExtra(k, ctrl, alt, cursorApp = app, keypadApp = false)
        assertEquals("\u001b", enc(Extra.ESC))
        assertEquals("/", enc(Extra.SLASH))
        assertEquals("-", enc(Extra.DASH))
        assertEquals("\t", enc(Extra.TAB))
        assertEquals("\u001b[5~", enc(Extra.PGUP))
        assertEquals("\u001b[6~", enc(Extra.PGDN))
        assertEquals("\u001b[H", enc(Extra.HOME))
        assertEquals("\u001bOH", enc(Extra.HOME, app = true))
        assertEquals("\u001b[F", enc(Extra.END))
        assertEquals("\u001bOB", enc(Extra.DOWN, app = true))
        assertEquals("\u001b[1;5A", enc(Extra.UP, ctrl = true))
        assertEquals("\u001f", enc(Extra.SLASH, ctrl = true))
        assertEquals("\u001b-", enc(Extra.DASH, alt = true))
        assertNull(enc(Extra.CTRL))
        assertNull(enc(Extra.ALT))
    }
}
