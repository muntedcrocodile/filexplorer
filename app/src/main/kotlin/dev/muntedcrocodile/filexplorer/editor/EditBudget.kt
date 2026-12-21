// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import io.github.rosemoe.sora.text.Content

/**
 * Leave space for the live document, editor layout, analyzer, draft, encoded output and
 * overlapping snapshots. Sora has per-line objects as well as character storage.
 */
internal class EditBudget(heapBytes: Long = Runtime.getRuntime().maxMemory()) {
    val maxChars = minOf(EditorSettings.MAX_EDIT_LIMIT, heapBytes / 64).toInt()
    val maxLines = (heapBytes / 2048).coerceAtMost(200_000).toInt()
    val maxLine = 64 * 1024
    val highlightLimit = maxChars / 8
    val undoBytes = 4L * maxChars + 256 // One whole-document replace must always fit.

    fun permits(
        text: CharSequence,
        remainingChars: Int = 0,
        remainingLines: Int = 1,
        prefix: Int = 0,
        suffix: Int = 0,
    ): Boolean {
        if (text.length > maxChars - remainingChars) return false
        var line = prefix
        var lines = remainingLines
        var cr = false
        for (c in text) {
            if (c == '\r' || c == '\n') {
                if (!(cr && c == '\n') && ++lines > maxLines) return false
                line = 0
            } else if (++line > maxLine) return false
            cr = c == '\r'
        }
        return line + suffix <= maxLine
    }
}

/** Charge both halves of replacements, including merged/batched actions. Overcounting
 * evicted history is safe. Reset before pushing a fresh action so undo remains consistent. */
internal class UndoBudget(private val capacity: Long) {
    private var used = 0L

    fun needsReset(removed: Int, inserted: Int): Boolean {
        val cost = 256 + 2L * (removed + inserted)
        val reset = cost > capacity - used
        used = if (reset) cost else used + cost
        return reset
    }
}

/** Sora routes IME input, paste and programmatic replacements through Content. Refuse
 * before Sora deletes a selection or allocates lines. Undo/redo replay already checked states. */
internal class BoundedContent(text: String, private val budget: EditBudget, private val refused: () -> Unit) : Content() {
    private val history = UndoBudget(budget.undoBytes)

    init {
        require(budget.permits(text))
        isUndoEnabled = false
        super.insert(0, 0, text)
        isUndoEnabled = true
        maxUndoStackSize = 100
    }

    fun permitsRange(start: Int, end: Int, value: CharSequence): Boolean {
        if (start !in 0..length || end !in start..length) return false
        val s = indexer.getCharPosition(start)
        val e = indexer.getCharPosition(end)
        return checkEdit(s.line, s.column, e.line, e.column, value, charge = false)
    }

    private fun checkEdit(sl: Int, sc: Int, el: Int, ec: Int, value: CharSequence, charge: Boolean): Boolean {
        // Content.deleteInternal expands a nonempty range touching the middle
        // of CRLF to include the entire separator. Account for both code units for undo.
        val deleting = sl != el || sc != ec
        val start = minOf(sc, getColumnCount(sl))
        val extend = deleting && ec > getColumnCount(el) && el + 1 < lineCount
        val last = if (extend) el + 1 else el
        val end = if (extend) 0 else minOf(ec, getColumnCount(el))
        val removed = getCharIndex(last, end) - getCharIndex(sl, start)
        if (!budget.permits(value, length - removed, lineCount - (last - sl), start, getColumnCount(last) - end)) {
            refused()
            return false
        }
        if (charge && history.needsReset(removed, value.length)) {
            isUndoEnabled = false
            isUndoEnabled = true
        }
        return true
    }

    private fun allow(sl: Int, sc: Int, el: Int, ec: Int, value: CharSequence): Boolean =
        isUndoManagerWorking || checkEdit(sl, sc, el, ec, value, charge = true)

    fun replaceDocument(value: CharSequence): Boolean {
        val last = lineCount - 1
        val column = getColumnCount(last)
        if (!allow(0, 0, last, column, value)) return false
        super.replace(0, 0, last, column, value)
        return true
    }

    override fun insert(line: Int, column: Int, text: CharSequence) {
        if (allow(line, column, line, column, text)) super.insert(line, column, text)
    }

    override fun replace(sl: Int, sc: Int, el: Int, ec: Int, text: CharSequence) {
        if (allow(sl, sc, el, ec, text)) super.replace(sl, sc, el, ec, text)
    }

    override fun delete(sl: Int, sc: Int, el: Int, ec: Int) {
        if (allow(sl, sc, el, ec, "")) super.delete(sl, sc, el, ec)
    }

    override fun delete(start: Int, end: Int) {
        val s = indexer.getCharPosition(start)
        val e = indexer.getCharPosition(end)
        delete(s.line, s.column, e.line, e.column)
    }
}
