// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui.grid

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Taps, holds and drags while a refresh swaps the listing under the finger. */
class GridInputTest {
    private val opened = mutableListOf<String>()
    private var selection: Set<Location> = emptySet()

    private val haptics = object : HapticFeedback {
        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) = Unit
    }
    private val onOpen: (Entry) -> Unit = { opened += it.name }
    private val onToggle: (Location) -> Unit = { select(if (it in selection) selection - it else selection + it) }
    private val onSet: (Set<Location>) -> Unit = { select(it) }
    private val input = GridInput(haptics, mutableStateOf(onOpen), mutableStateOf(onToggle), mutableStateOf(onSet))

    private fun select(to: Set<Location>) {
        selection = to
        input.selection = to
    }

    private fun at(name: String): Location = Location.Local("/sdcard/$name")
    private fun list(vararg names: String) { input.entries = names.map { Entry(at(it), it, EntryType.FILE) } }
    private fun all(vararg names: String): Set<Location> = names.map { at(it) }.toSet()

    @Test fun aFileInsertedMidDragIsNotSelected() {
        list("a", "b", "c", "d", "e")
        input.hold(at("b"))
        input.dragTo(3)
        assertEquals(all("b", "c", "d"), selection)
        list("a", "aa", "b", "c", "d", "e") // a copy of aa finished; the finger is still on d
        input.dragTo(4)
        assertEquals(all("b", "c", "d"), selection)
        input.dragTo(5)
        assertEquals(all("b", "c", "d", "e"), selection)
        input.dragTo(1) // back past the anchor, onto the new file
        assertEquals(all("aa", "b"), selection)
    }

    @Test fun aFileRemovedMidDragDoesNotShiftTheRange() {
        list("a", "b", "c", "d", "e")
        input.hold(at("c"))
        input.dragTo(3)
        list("b", "c", "d", "e")
        input.dragTo(2)
        assertEquals(all("c", "d"), selection)
    }

    @Test fun theSameIndexAfterASwapIsANewItem() {
        list("a", "b", "c", "d")
        input.hold(at("b"))
        input.dragTo(2)
        assertEquals(all("b", "c"), selection)
        list("a", "b", "bb", "c", "d")
        input.dragTo(2) // same index, now bb
        assertEquals(all("b", "bb"), selection)
    }

    @Test fun losingTheAnchorEndsTheDrag() {
        list("a", "b", "c", "d")
        input.hold(at("b"))
        input.dragTo(2)
        list("a", "c", "d")
        val before = selection
        input.dragTo(2)
        assertEquals(before, selection)
        assertFalse(input.dragging)
        list("a", "b", "c", "d") // it stays ended even if the item comes back
        input.dragTo(3)
        assertEquals(before, selection)
    }

    @Test fun anEarlierSelectionIsKeptButNotItsDeletedFiles() {
        list("a", "b", "c", "d", "e")
        select(all("a", "e"))
        input.hold(at("b"))
        input.dragTo(2)
        assertEquals(all("a", "b", "c", "e"), selection)
        list("b", "c", "d", "e") // a was deleted
        input.dragTo(2)
        assertEquals(all("b", "c", "d", "e"), selection)
        input.dragTo(1)
        assertEquals(all("b", "c", "e"), selection)
    }

    @Test fun aTapOpensThePressedFileAfterASwap() {
        list("a", "b")
        val pressed = input.entries[1].location
        list("a", "aa", "b")
        input.tap(pressed)
        assertEquals(listOf("b"), opened)
        list("a", "aa")
        input.tap(pressed) // gone: nothing opens
        assertEquals(listOf("b"), opened)
    }

    @Test fun aHoldSelectsThePressedFileAfterASwap() {
        list("a", "b")
        val pressed = input.entries[1].location
        list("a", "aa", "b")
        input.hold(pressed)
        assertEquals(all("b"), selection)
        assertTrue(input.dragging)
        input.endDrag()
        select(emptySet())
        list("a", "aa")
        input.hold(pressed) // gone: nothing is selected and no drag starts
        assertEquals(emptySet<Location>(), selection)
        assertFalse(input.dragging)
    }
}
