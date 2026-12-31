// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import dev.muntedcrocodile.filexplorer.terminal.TerminalKeys.Extra

/** A place in the block of keys beside the terminal: [key], and [second] in the same place while [MORE] is on. */
enum class SideKey(val key: Extra?, val second: Extra? = null) {
    ESC(Extra.ESC, Extra.SLASH),
    CTRL(Extra.CTRL),
    ALT(Extra.ALT),
    UP(Extra.UP, Extra.PGUP),
    /** Changes to the second keys and back. */
    MORE(null),
    TAB(Extra.TAB, Extra.DASH),
    /** The key of the app, see [ExtraKeysView.showMenuKey]. */
    MENU(null),
    LEFT(Extra.LEFT, Extra.HOME),
    DOWN(Extra.DOWN, Extra.PGDN),
    RIGHT(Extra.RIGHT, Extra.END);

    /** The key that shows here, or null for one that is not sent to the terminal. */
    fun shown(more: Boolean): Extra? = if (more) second ?: key else key
}

/** On which side of the terminal the block of keys stands. The arrows are always at the edge of the screen. */
enum class KeySide(val rows: List<List<SideKey>>) {
    RIGHT(listOf(
        listOf(SideKey.ESC, SideKey.CTRL, SideKey.ALT, SideKey.UP, SideKey.MORE),
        listOf(SideKey.TAB, SideKey.MENU, SideKey.LEFT, SideKey.DOWN, SideKey.RIGHT),
    )),
    LEFT(listOf(
        listOf(SideKey.MORE, SideKey.UP, SideKey.ESC, SideKey.CTRL, SideKey.ALT),
        listOf(SideKey.LEFT, SideKey.DOWN, SideKey.RIGHT, SideKey.TAB, SideKey.MENU),
    )),
}
