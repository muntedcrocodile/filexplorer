// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import com.termux.terminal.TerminalEmulator

/**
 * The screen a selection was made on. A resize moves or reflows the rows, the normal and
 * alternate screens hold different text, and a restarted session has a new emulator. The
 * selection ends in all three cases, because its columns and rows would cover other text.
 */
internal class SelectionScreen(emulator: TerminalEmulator) {
    private val buffer = emulator.screen
    private val columns = emulator.mColumns
    private val rows = emulator.mRows

    fun isCurrent(emulator: TerminalEmulator?): Boolean =
        emulator != null && emulator.screen === buffer && emulator.mColumns == columns && emulator.mRows == rows
}
