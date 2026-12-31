// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.view.View
import org.junit.Assert.*
import org.junit.Test

class SideKeysTest {
    /** Letters 8 wide with 4 on both sides, keys of 48, rows of at least 34: a screen with one pixel per dp. */
    private fun columns(width: Int) = (width - 8) / 8
    private fun beside(width: Int, height: Int, margin: Int = 30) = keysFitBeside(width, height, margin + 5 * 48, 2 * 34, ::columns)

    @Test fun keysStandBesideTheTextOnAPhoneOnItsSide() {
        assertTrue(beside(810, 104))
        assertTrue(beside(704, 86)) // A small phone.
    }

    @Test fun keysStayBelowWithoutRoomForThemOrForTheText() {
        assertFalse("a split screen", beside(423, 104))
        assertFalse("a notice above the text of a small phone", beside(704, 60))
        assertFalse(beside(704, 0))
        val least = 30 + 5 * 48 + LEAST_COLUMNS * 8 + 8
        assertTrue(beside(least, 2 * 34))
        assertFalse(beside(least - 1, 2 * 34))
        assertFalse(beside(least, 2 * 34 - 1))
    }

    @Test fun keysKeepOutOfTheBackAreaWhereverTheCameraIs() {
        assertEquals(30, keysMargin(gesture = 30, safe = 0, least = 4))
        assertEquals(30, keysMargin(gesture = 66, safe = 36, least = 4)) // Camera on the side of the keys.
        assertEquals(4, keysMargin(gesture = 0, safe = 48, least = 4)) // Three buttons there.
        assertEquals(4, keysMargin(gesture = 0, safe = 0, least = 4))
    }

    @Test fun keysAreOnTheRightUntilTheUserChoosesLeft() {
        assertEquals(KeySide.RIGHT, keySide(null))
        assertEquals(KeySide.RIGHT, keySide("TOP"))
        for (side in KeySide.entries) assertEquals(side, keySide(side.name))
    }

    @Test fun rightAndLeftStayTheSameInALanguageWrittenFromRightToLeft() {
        for (language in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) for (side in KeySide.entries) {
            val children = if (terminalIndex(side) == 0) listOf("text", "keys") else listOf("keys", "text")
            // As Android lays out a row: from the right if its direction, or the one it inherits, is right to left.
            val direction = directionBeside(side).let { if (it == View.LAYOUT_DIRECTION_INHERIT) language else it }
            val fromLeft = if (direction == View.LAYOUT_DIRECTION_RTL) children.reversed() else children
            assertEquals("$side, $language", if (side == KeySide.RIGHT) "keys" else "text", fromLeft.last())
        }
        assertEquals("the strip follows the language", View.LAYOUT_DIRECTION_INHERIT, directionBeside(null))
    }

    /** Text whose lines are [line] high in the 810 by 140 that the open keyboard left on a phone, where the keys went away at 33. */
    private fun place(wanted: KeySide?, line: Int, height: Int = 140) = placeKeys(
        wanted, 810, height, 30 + 5 * 48, 2 * 34, columns = { (it - 8) * 2 / line },
        textHeight = { it * line + 8 }, keysHeight = { if (it == 0) 0 else it * 34 + 6 },
    )

    @Test fun largeTextMovesTheKeysBelowItAndNeverTakesThemAway() {
        for (side in KeySide.entries) {
            assertEquals(KeysPlace(side, 0), place(side, 16))
            for (line in 27..56) assertEquals("$line", KeysPlace(null, 1), place(side, line))
        }
        assertEquals("not a single line would be left", KeysPlace(null, 0), place(KeySide.RIGHT, 33, height = 80))
        assertEquals("as before where the keys belong below", KeysPlace(null, 0), place(null, 33))
    }
}
