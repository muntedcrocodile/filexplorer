// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.content.Context
import android.view.View

// When the keys stand beside the terminal, and on which side, apart from the drawing in TerminalPane.kt.

/** The side that the user chose for the keys beside the terminal. */
internal object KeySideSetting {
    private const val PREFERENCES = "terminal"
    private const val KEY = "keys_side"

    fun get(context: Context): KeySide =
        keySide(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)?.getString(KEY, null))

    fun set(context: Context, side: KeySide) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)?.edit()?.putString(KEY, side.name)?.apply()
    }
}

/** The side [saved] by name. Right without one, or with one that this version does not know. */
internal fun keySide(saved: String?): KeySide = KeySide.entries.firstOrNull { it.name == saved } ?: KeySide.RIGHT

internal val KeySide.label: String get() = when (this) { KeySide.RIGHT -> "Right"; KeySide.LEFT -> "Left" }

/** Fewer characters in a line than this are too few to work with. The keys then stay below the text. */
internal const val LEAST_COLUMNS = 40

/**
 * Whether the keys can stand beside the text in [width] by [height]: they need [keysWidth] and [keysHeight],
 * and [columns] tells how many characters fit into what is left.
 */
internal fun keysFitBeside(width: Int, height: Int, keysWidth: Int, keysHeight: Int, columns: (width: Int) -> Int): Boolean =
    height >= keysHeight && columns(width - keysWidth) >= LEAST_COLUMNS

/** Where the keys go: on [side] of the text, or below it in [rows] rows. */
internal data class KeysPlace(val side: KeySide?, val rows: Int)

/**
 * The place of the keys if [wanted] is the side for them, or null if they belong below the text in any case. If they do
 * not fit on that side, one row stays below even a single line of text: large text must not take CTRL and the arrows away.
 */
internal fun placeKeys(
    wanted: KeySide?, width: Int, height: Int, keysWidth: Int, keysLeast: Int, columns: (width: Int) -> Int,
    textHeight: (lines: Int) -> Int, keysHeight: (rows: Int) -> Int,
): KeysPlace =
    if (wanted != null && keysFitBeside(width, height, keysWidth, keysLeast, columns)) KeysPlace(wanted, 0)
    else KeysPlace(null, keyRows(height, textHeight, keysHeight, least = if (wanted == null) 3 else 1))

/**
 * How far the keys stay away from the edge of the window: out of the area where a swipe means Back. [gesture] is that
 * area and [safe] what the page already leaves free there, both from the edge. [least] is the margin without such an area.
 */
internal fun keysMargin(gesture: Int, safe: Int, least: Int): Int = maxOf(gesture - safe, least)

/** Where the terminal comes among the terminal and its keys, from the left with [directionBeside]. */
internal fun terminalIndex(side: KeySide?): Int = if (side == KeySide.LEFT) 1 else 0

/**
 * The layout direction of the terminal with its keys on [side]. Left and right are meant as such, also in a language that
 * is written from right to left, where Android would mirror them. The strip below the text follows the language.
 */
internal fun directionBeside(side: KeySide?): Int =
    if (side == null) View.LAYOUT_DIRECTION_INHERIT else View.LAYOUT_DIRECTION_LTR
