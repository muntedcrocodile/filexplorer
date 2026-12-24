// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import android.view.inputmethod.InputConnection
import android.view.inputmethod.TextAttribute

/** Sora can delete selected or composing text before calling Content.insert. Budget
 * the entire change before delegating, including the intermediate deletion. */
internal class BudgetInputConnection(
    private val target: InputConnection,
    private val content: BoundedContent,
    private val editable: () -> Boolean,
    private val selection: () -> Pair<Int, Int>,
    private val composition: () -> Pair<Int, Int>?,
) : InputConnection by target {
    private fun permits(text: CharSequence, composing: Boolean): Boolean {
        if (!editable()) return false
        val active = composition()
        if (!composing && active != null) return permitsCommit(text, active)
        val (start, end) = active ?: selection()
        if (!content.permitsRange(start, end, text)) return false
        // Without a composition, setComposingText deletes the selection before inserting.
        if (!composing || active != null || start == end) return true
        // A leading newline can trigger additional indentation after deletion.
        if (text.firstOrNull() == '\r' || text.firstOrNull() == '\n') return false
        return content.permitsRange(start, end, "")
    }

    /** Sora commits by deleting the composition, then inserting at the caret or
     * replacing the selection that remains. Check the intermediate deletion and the
     * combined result, so a refused insertion can never follow a landed deletion. */
    private fun permitsCommit(text: CharSequence, active: Pair<Int, Int>): Boolean {
        val (start, end) = active
        val (left, right) = selection()
        val length = content.length
        if (start !in 0..length || end !in start..length || left !in 0..length || right !in left..length) return false
        // A lone LF is dispatched as an Enter key without deleting a composition.
        if (text.length == 1 && text[0] == '\n') return content.permitsRange(start, end, text)
        // Content widens a deletion that splits CRLF; IMEs never compose that way.
        if (splitsCrLf(start) || splitsCrLf(end)) return false
        // With the caret at the end of a composition the new text extends, Sora may
        // insert only the extension instead of deleting the composition.
        val extends = left == right && left == end && text.length > end - start &&
            text.startsWith(content.substring(start, end))
        val inserted = if (extends) text.subSequence(end - start, text.length) else text
        // An insertion at a collapsed caret auto-indents after a leading newline.
        val collapsed = left == right || start <= left && right <= end
        if (collapsed && (inserted.firstOrNull() == '\r' || inserted.firstOrNull() == '\n')) return false
        if (!content.permitsRange(start, end, "")) return false
        // Touching ranges leave one replacement spanning both, such as a suggestion
        // tapped with the caret inside the word being composed.
        if (left <= end && right >= start) return content.permitsRange(minOf(start, left), maxOf(end, right), text)
        // Separate ranges: removing a single-line composition only shortens text, so the
        // current content is a conservative check. A multiline one joins two lines,
        // which must not hold the selection.
        if (!content.permitsRange(left, right, text)) return false
        val first = line(start)
        val last = line(end)
        return first == last || line(right) < first || line(left) > last
    }

    private fun line(index: Int) = content.indexer.getCharPosition(index).line

    private fun splitsCrLf(index: Int) = index in 1 until content.length && content[index - 1] == '\r' && content[index] == '\n'

    fun permitsPaste(text: CharSequence) = permits(text, composing = false)

    override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean =
        permits(text, true) && target.setComposingText(text, newCursorPosition)

    override fun setComposingText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean =
        permits(text, true) && target.setComposingText(text, newCursorPosition, textAttribute)

    override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean =
        permits(text, false) && target.commitText(text, newCursorPosition)

    override fun commitText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean =
        permits(text, false) && target.commitText(text, newCursorPosition, textAttribute)

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean =
        deleteAround(beforeLength, afterLength, false)

    override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
        deleteAround(beforeLength, afterLength, true)

    private fun deleteAround(before: Int, after: Int, codePoints: Boolean): Boolean {
        if (!editable() || before < 0 || after < 0) return false
        val (left, right) = selection()
        if (left !in 0..content.length || right !in left..content.length) return false
        val start = if (codePoints) boundary(left, before, -1) ?: return false else left - minOf(left, before)
        val end = if (codePoints) boundary(right, after, 1) ?: return false else right + minOf(content.length - right, after)
        // Outside composition Sora dispatches (1, 0) as Backspace, including
        // requests clipped to that pair. It deletes the selection itself.
        val backspace = before == 1 && after == 0 || left - start == 1 && end == right
        if (left != right && backspace && composition() == null) {
            return content.permitsRange(left, right, "") && target.deleteSurroundingText(1, 0)
        }
        // Sora deletes the left side first, preserving the selection. The second
        // join can now have a longer prefix, so check both intermediate and final text.
        if (!content.permitsRange(start, left, "")) return false
        if (end > right) {
            if (content.indexer.getCharPosition(left).line == content.indexer.getCharPosition(right).line) {
                if (!content.permitsRange(start, end, content.substring(left, right))) return false
            } else if (!content.permitsRange(right, end, "")) return false
        }
        // Sora 0.23.6 only implements the UTF-16 variant.
        return target.deleteSurroundingText(left - start, end - right)
    }

    private fun boundary(cursor: Int, count: Int, direction: Int): Int? {
        var index = cursor
        var remaining = count
        while (remaining-- > 0 && (if (direction < 0) index > 0 else index < content.length)) {
            val c = content[if (direction < 0) index - 1 else index]
            index += direction
            if (!c.isSurrogate()) continue
            if (direction < 0) {
                if (!c.isLowSurrogate() || index == 0 || !content[index - 1].isHighSurrogate()) return null
            } else if (!c.isHighSurrogate() || index == content.length || !content[index].isLowSurrogate()) return null
            index += direction
        }
        return index
    }

    override fun replaceText(
        start: Int, end: Int, text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?,
    ): Boolean {
        if (!editable() || start < 0 || end < 0) return false
        val first = minOf(start, end, content.length)
        val last = maxOf(start, end).coerceAtMost(content.length)
        if (!content.permitsRange(first, last, text)) return false
        // BaseInputConnection edits its own Editable. Sora renders this Content instead.
        if (composition() != null && !target.finishComposingText()) return false
        target.beginBatchEdit()
        try {
            content.replace(first, last, text)
            val base = if (newCursorPosition > 0) first + text.length - 1 else first
            val cursor = (base.toLong() + newCursorPosition).coerceIn(0, content.length.toLong()).toInt()
            return target.setSelection(cursor, cursor)
        } finally {
            target.endBatchEdit()
        }
    }
}
