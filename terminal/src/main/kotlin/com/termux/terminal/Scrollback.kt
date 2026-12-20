// SPDX-License-Identifier: AGPL-3.0-or-later
package com.termux.terminal

/**
 * Copy completed rows across a restart without interpreting any scrollback as
 * terminal input. The caller discards the old emulator. Never copy the alternate
 * screen, live cursor state, saved modes, unfinished escapes or OSC title stack.
 */
internal fun TerminalEmulator.restoreScrollback(previous: TerminalEmulator) {
    if (previous.isAlternateBufferActive) {
        previous.reset() // abandon incomplete parser state before leaving the alternate screen
        val normal = "\u001b[?1049l".toByteArray()
        previous.append(normal, normal.size)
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
