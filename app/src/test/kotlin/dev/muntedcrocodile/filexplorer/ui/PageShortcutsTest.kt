// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import android.view.KeyEvent
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class PageShortcutsTest {
    private val ctrlShift = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_RIGHT_ON
    private val opened = mutableListOf<String>()
    private var reachable = true
    private val shortcuts = PageShortcuts().apply {
        bar = ShownBar(listOf("Tabs (1)", "Explore", "Terminal", "Jobs", "Settings").map { label ->
            BarItem("", label, false, enabled = label != "Terminal", disabledReason = "why") { opened += label }
        }) { reachable }
    }

    @After fun clearMessage() { AppState.toast = null }

    private fun down(key: Int, meta: Int = ctrlShift, repeat: Int = 0) = shortcuts.onKey(KeyEvent.ACTION_DOWN, key, repeat, meta)
    private fun up(key: Int, meta: Int = ctrlShift) = shortcuts.onKey(KeyEvent.ACTION_UP, key, 0, meta)

    private fun position(key: Int, meta: Int = ctrlShift) = shortcutPosition(key, meta, 5)

    @Test fun digitsFollowTheBarsOrder() {
        assertEquals(listOf(0, 1, 2, 3, 4), (KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_5).map { position(it) })
        assertNull(position(KeyEvent.KEYCODE_0))
        assertNull(position(KeyEvent.KEYCODE_6))
        assertNull(position(KeyEvent.KEYCODE_NUMPAD_1))
        // However many items there are, only digit keys count.
        assertNull(shortcutPosition(KeyEvent.KEYCODE_STAR, ctrlShift, 20))
    }

    @Test fun onlyCtrlAndShiftTogetherCount() {
        val key = KeyEvent.KEYCODE_2
        assertNull(position(key, 0))
        assertNull(position(key, KeyEvent.META_CTRL_ON))
        assertNull(position(key, KeyEvent.META_SHIFT_ON))
        for (extra in listOf(KeyEvent.META_ALT_ON, KeyEvent.META_META_ON, KeyEvent.META_SYM_ON, KeyEvent.META_FUNCTION_ON)) {
            assertNull(position(key, ctrlShift or extra))
        }
        // The lock keys are not modifiers.
        assertEquals(1, position(key, ctrlShift or KeyEvent.META_CAPS_LOCK_ON or KeyEvent.META_NUM_LOCK_ON))
    }

    @Test fun aCoveredBarOpensNothingAndStillKeepsTheKeyFromTheShell() {
        reachable = false
        assertTrue(down(KeyEvent.KEYCODE_2))
        // Uncovering the bar must not turn a held key into a press.
        reachable = true
        assertTrue(down(KeyEvent.KEYCODE_2, repeat = 1))
        assertTrue(up(KeyEvent.KEYCODE_2))
        assertEquals(emptyList<String>(), opened)
        // Other typing still reaches the shell.
        reachable = false
        assertFalse(down(KeyEvent.KEYCODE_2, meta = 0))
        assertEquals(emptyList<Pair<String, Int>>(), shortcuts.listed())
    }

    @Test fun withoutABarTheWholeKeyGoesThrough() {
        shortcuts.bar = null
        assertFalse(down(KeyEvent.KEYCODE_2))
        assertFalse(down(KeyEvent.KEYCODE_2, repeat = 1))
        assertFalse(up(KeyEvent.KEYCODE_2))
        assertEquals(emptyList<Pair<String, Int>>(), shortcuts.listed())
        assertEquals(emptyList<String>(), opened)
    }

    @Test fun holdingOpensOnceAndNothingReachesTheShell() {
        assertTrue(down(KeyEvent.KEYCODE_2))
        // The press may cover the bar, and Ctrl and Shift may be released first.
        reachable = false
        assertTrue(down(KeyEvent.KEYCODE_2, repeat = 1))
        assertTrue(down(KeyEvent.KEYCODE_2, meta = 0, repeat = 2))
        assertTrue(up(KeyEvent.KEYCODE_2, meta = 0))
        assertEquals(listOf("Explore"), opened)
        assertFalse(up(KeyEvent.KEYCODE_2))
    }

    @Test fun aReleaseLostToAnotherWindowDoesNotSwallowTyping() {
        assertTrue(down(KeyEvent.KEYCODE_2))
        assertFalse(down(KeyEvent.KEYCODE_2, meta = 0))
        assertFalse(down(KeyEvent.KEYCODE_2, meta = 0, repeat = 1))
        assertFalse(up(KeyEvent.KEYCODE_2, meta = 0))
    }

    @Test fun shortcutKeysPressedWhileAlreadyHeldAreNotTaken() {
        // Ctrl and Shift added while the digit repeats: the shell already has the press.
        assertFalse(down(KeyEvent.KEYCODE_2, meta = 0))
        assertFalse(down(KeyEvent.KEYCODE_2, repeat = 1))
        assertFalse(up(KeyEvent.KEYCODE_2))
        assertEquals(emptyList<String>(), opened)
    }

    @Test fun aDisabledItemGivesTheReasonATapGives() {
        assertTrue(down(KeyEvent.KEYCODE_3))
        assertTrue(up(KeyEvent.KEYCODE_3))
        assertEquals(emptyList<String>(), opened)
        assertEquals("Terminal unavailable: why", AppState.toast)
    }

    @Test fun theSystemListUsesTheBarsLabels() {
        assertEquals(listOf("Tabs (1)" to KeyEvent.KEYCODE_1, "Explore" to KeyEvent.KEYCODE_2, "Terminal" to KeyEvent.KEYCODE_3,
            "Jobs" to KeyEvent.KEYCODE_4, "Settings" to KeyEvent.KEYCODE_5), shortcuts.listed())
    }
}
