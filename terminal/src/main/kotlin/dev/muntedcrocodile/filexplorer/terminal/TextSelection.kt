// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import com.termux.terminal.TerminalEmulator

/** A cell of the emulator. Negative rows are in the transcript. */
internal data class Cell(val column: Int, val row: Int) : Comparable<Cell> {
    override fun compareTo(other: Cell) = compareValuesBy(this, other, Cell::row, Cell::column)
}

/**
 * The text between two cells, and the screen it was selected on. A resize moves or reflows the rows, the normal and
 * alternate screens hold different text, and a restarted session has a new emulator. The
 * selection ends in all three cases, because its columns and rows would cover other text.
 */
internal class TextSelection(emulator: TerminalEmulator, var anchor: Cell, var moving: Cell) {
    private val buffer = emulator.screen
    private val columns = emulator.mColumns
    private val rows = emulator.mRows

    val first get() = minOf(anchor, moving)
    val last get() = maxOf(anchor, moving)

    fun isCurrent(emulator: TerminalEmulator?): Boolean =
        emulator != null && emulator.screen === buffer && emulator.mColumns == columns && emulator.mRows == rows

    /** Stays on the same text after [rows] new ones came in below it. */
    fun scroll(rows: Int) {
        anchor = anchor.copy(row = anchor.row - rows)
        moving = moving.copy(row = moving.row - rows)
    }
}
