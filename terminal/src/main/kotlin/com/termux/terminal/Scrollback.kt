// SPDX-License-Identifier: AGPL-3.0-or-later
package com.termux.terminal

/**
 * Copy completed rows across a restart without interpreting any scrollback as
 * terminal input. The caller discards the old emulator. Never copy the alternate
 * screen, live cursor state, saved modes, unfinished escapes or OSC title stack.
 */
internal fun TerminalEmulator.restoreScrollback(previous: TerminalEmulator) {
    if (previous.isAlternateBufferActive) {
        // Bypass any unfinished escape sequence. Reflow needs the saved
        // main-screen cursor if the alternate screen changed width.
        previous.doDecSetOrReset(false, 1049)
    }
    val old = previous.screen
    val fresh = screen
    var end = old.mScreenRows
    while (end > 0 && old.mLines[old.externalToInternalRow(end - 1)].isBlank) end--
    val start = maxOf(-old.activeTranscriptRows, end - (fresh.mTotalRows - mRows))
    for (row in start until end) {
        val source = old.mLines[old.externalToInternalRow(row)]
        val destination = fresh.mLines[fresh.externalToInternalRow(0)]
        destination.copyInterval(source, 0, mColumns, 0)
        destination.mLineWrap = source.mLineWrap
        fresh.scrollDownOneLine(0, mRows, TextStyle.NORMAL)
    }
}
