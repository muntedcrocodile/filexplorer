// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import android.view.KeyEvent
import dev.muntedcrocodile.filexplorer.terminal.ShellKind

/** One bottom-bar item. [selected] is null for an item that opens something instead of being a page. */
internal class BarItem(
    val glyph: String, val label: String, val selected: Boolean?, val enabled: Boolean = true,
    val disabledReason: String? = null, val highlight: Boolean = false,
    /** The local shell on the screen, for the Terminal item. A press then opens the menu with Android and Linux. */
    val shell: ShellKind? = null, private val onPress: () -> Unit,
) {
    /** What a tap and the item's keyboard shortcut both do. */
    fun press() {
        if (enabled) onPress() else AppState.show("Terminal unavailable: ${disabledReason ?: "no shell for this location"}")
    }
}

/** The bottom bar on screen. [reachable] is false while something that a tap cannot pass covers it. */
internal class ShownBar(val items: List<BarItem>, val reachable: () -> Boolean)

/** Ctrl+Shift+1 opens the first bottom-bar item, and so on in the bar's own order. */
internal const val SHORTCUT_MODIFIERS = KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON

private const val ANY_MODIFIER = SHORTCUT_MODIFIERS or KeyEvent.META_ALT_ON or KeyEvent.META_META_ON or
    KeyEvent.META_SYM_ON or KeyEvent.META_FUNCTION_ON

/**
 * Position of the bottom-bar item that a key press opens, or null when the press is not a shortcut.
 * It goes by the key, not its character, because Shift changes the character differently on each layout.
 * The number pad is left out: with Num Lock off, its keys are arrows, End and Page Down.
 */
internal fun shortcutPosition(keyCode: Int, metaState: Int, items: Int): Int? {
    if (metaState and ANY_MODIFIER != SHORTCUT_MODIFIERS || keyCode > KeyEvent.KEYCODE_9) return null
    return (keyCode - KeyEvent.KEYCODE_1).takeIf { it in 0 until items }
}

/** Keyboard shortcuts for the bottom bar. The activity asks here before any view gets the key. */
internal class PageShortcuts {
    /** Set by the bottom bar while it is drawn. */
    var bar: ShownBar? = null

    /** Keys whose press was used here, so that their repeats and release reach nobody else either. */
    private val held = mutableSetOf<Int>()

    /** Returns true when the event was used and must go no further. */
    fun onKey(action: Int, keyCode: Int, repeatCount: Int, metaState: Int): Boolean {
        if (action == KeyEvent.ACTION_UP) return held.remove(keyCode)
        if (action != KeyEvent.ACTION_DOWN || repeatCount > 0) return keyCode in held
        held.remove(keyCode) // Another window may have received the last release.
        val shown = bar ?: return false
        val position = shortcutPosition(keyCode, metaState, shown.items.size) ?: return false
        held.add(keyCode)
        // Behind the open drawer the terminal keeps the focus, and would get a stray character or signal.
        if (shown.reachable()) shown.items[position].press()
        return true
    }

    /** Label and key code of each shortcut that works now, for the system's list of shortcuts. */
    fun listed(): List<Pair<String, Int>> = bar?.takeIf { it.reachable() }?.items.orEmpty()
        .take(9).mapIndexed { i, item -> item.label to KeyEvent.KEYCODE_1 + i }
}
