// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.view.accessibility.AccessibilityNodeInfo
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TextStyle
import com.termux.terminal.WcWidth
import java.text.BreakIterator

// The emulator's cells as text for screen readers. Rows use the emulator's external
// coordinates (negative = transcript). Main thread only, like every other emulator read.

/** One line of output: rows [row]..[end] joined where the terminal wrapped them, without trailing blanks. */
internal class ScreenLine(val row: Int, val end: Int, val text: String)

/** A single endless line must not turn every look at the screen into a full transcript read. */
private const val MAX_JOINED_ROWS = 200

/** The rows a view scrolled to [topRow] shows. */
internal fun TerminalEmulator.visibleText(topRow: Int): String =
    lines(topRow, topRow + mRows - 1).joinToString("\n") { it.text }.trimEnd('\n')

/** The lines from row [first] to row [last]. */
internal fun TerminalEmulator.lines(first: Int = 0, last: Int = mRows - 1): Sequence<ScreenLine> =
    generateSequence(first.takeIf { it <= last }?.let { lineAt(it, last) }) { if (it.end < last) lineAt(it.end + 1, last) else null }

/** The line that starts at [row], read no further than row [last]. */
internal fun TerminalEmulator.lineAt(row: Int, last: Int = mRows - 1): ScreenLine {
    val text = StringBuilder()
    var end = row
    while (true) {
        val cells = rowText(end)
        if (end >= last || end - row >= MAX_JOINED_ROWS || !isWrapped(end, cells)) {
            text.append(cells)
            break
        }
        // A wide character that did not fit left the last cell empty. A real space there
        // looks the same, but is much rarer in front of a wide character.
        val padded = cells.endsWith(' ') && startsWide(end + 1)
        text.append(cells, 0, if (padded) cells.length - 1 else cells.length)
        end++
    }
    return ScreenLine(row, end, text.trimEnd(' ').toString())
}

/** The first row of the line that [row] belongs to. */
internal fun TerminalEmulator.lineStart(row: Int): Int {
    val top = maxOf(-screen.activeTranscriptRows, row - MAX_JOINED_ROWS)
    var start = row
    while (start > top && isWrapped(start - 1, rowText(start - 1))) start--
    return start
}

/**
 * The emulator keeps a row's wrap flag when the row is erased or reused, so the flag only
 * counts while the row is still full. One empty cell at the end can be a wrapped space.
 */
private fun TerminalEmulator.isWrapped(row: Int, cells: String): Boolean =
    screen.getLineWrap(row) && cells.trimEnd(' ').length >= cells.length - 1

private fun TerminalEmulator.startsWide(row: Int): Boolean =
    WcWidth.width(screen.allocateFullLineIfNecessary(screen.externalToInternalRow(row)).mText, 0) == 2

/** All cells of a row. Concealed text is blank here because it is not drawn either. */
private fun TerminalEmulator.rowText(row: Int): String {
    val line = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(row))
    val chars = line.mText
    val used = line.spaceUsed
    val out = StringBuilder(used)
    var index = 0
    var column = 0
    var concealed = false
    while (index < used) {
        val codePoint = Character.codePointAt(chars, index, used)
        val length = Character.charCount(codePoint)
        val width = WcWidth.width(codePoint)
        if (width > 0) { // combining characters share the cell before them
            val style = line.getStyle(column.coerceAtMost(mColumns - 1))
            concealed = TextStyle.decodeEffect(style) and TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE != 0
            column += width
        }
        if (!concealed) out.append(chars, index, length) else repeat(width) { out.append(' ') }
        index += length
    }
    return out.toString()
}

internal fun String.hasLetterOrDigit(): Boolean {
    var index = 0
    while (index < length) {
        val codePoint = codePointAt(index)
        if (Character.isLetterOrDigit(codePoint)) return true
        index += Character.charCount(codePoint)
    }
    return false
}

/** Which way the view can scroll through the transcript. Full-screen and mouse programs scroll themselves. */
internal class ScrollRange(topRow: Int, transcriptRows: Int, programScrolls: Boolean) {
    val back = !programScrolls && topRow > -transcriptRows
    val forward = !programScrolls && topRow < 0
}

/** Moves a screen reader's reading position through the screen text by character, word or line. */
internal object TextSteps {
    /** The next piece after [position], or before it if not [forward]; null at the end of the text. */
    fun step(text: String, granularity: Int, position: Int, forward: Boolean): IntRange? {
        val from = position.coerceIn(0, text.length)
        return when (granularity) {
            AccessibilityNodeInfo.MOVEMENT_GRANULARITY_CHARACTER ->
                piece(text, BreakIterator.getCharacterInstance(), from, forward) { it != "\n" }
            AccessibilityNodeInfo.MOVEMENT_GRANULARITY_WORD ->
                piece(text, BreakIterator.getWordInstance(), from, forward) { it.hasLetterOrDigit() }
            else -> line(text, from, forward)
        }
    }

    /**
     * Where [position] in [old] is in [text], the screen's text now: on the same line, which output
     * may have moved up. -1 if that line and everything above it is gone.
     */
    fun follow(old: String, position: Int, text: String): Int {
        val before = old.split('\n')
        val now = text.split('\n')
        val at = position.coerceIn(0, old.length)
        val line = old.substring(0, at).count { it == '\n' }
        val column = at - before.take(line).sumOf { it.length + 1 }
        fun positionIn(row: Int, column: Int) =
            now.take(row).sumOf { it.length + 1 } + column.coerceIn(0, now[row].length)

        // The first line on the screen may have lost its first rows.
        fun isRest(row: Int, line: String) = row == 0 && now[0].isNotEmpty() && line.endsWith(now[0])
        for (gone in 0..line) {
            val row = line - gone
            if (row > now.lastIndex) continue
            val sameAbove = (0 until row).all { now[it] == before[it + gone] || isRest(it, before[it + gone]) }
            if (!sameAbove) continue
            if (now[row].startsWith(before[line].take(column))) return positionIn(row, column)
            if (isRest(row, before[line])) return positionIn(row, column - (before[line].length - now[row].length))
        }
        // Something above was rewritten in place, such as a progress bar.
        val inPlace = (0..minOf(line, now.lastIndex)).any { now[it].isNotEmpty() && now[it] == before[it] }
        return if (inPlace) positionIn(minOf(line, now.lastIndex), column) else -1
    }

    private fun piece(
        text: String, breaks: BreakIterator, from: Int, forward: Boolean, wanted: (String) -> Boolean,
    ): IntRange? {
        breaks.setText(text)
        var at = from
        while (if (forward) at < text.length else at > 0) {
            val next = if (forward) breaks.following(at) else breaks.preceding(at)
            if (next == BreakIterator.DONE) return null
            val start = minOf(at, next)
            val end = maxOf(at, next)
            if (wanted(text.substring(start, end))) return start until end
            at = next
        }
        return null
    }

    private fun line(text: String, from: Int, forward: Boolean): IntRange? {
        if (forward) {
            var start = from
            while (start < text.length && text[start] == '\n') start++
            if (start == text.length) return null
            val newline = text.indexOf('\n', start)
            val end = if (newline < 0) text.length else newline
            return start until end
        }
        var end = from
        while (end > 0 && text[end - 1] == '\n') end--
        if (end == 0) return null
        return text.lastIndexOf('\n', end - 1) + 1 until end
    }
}
