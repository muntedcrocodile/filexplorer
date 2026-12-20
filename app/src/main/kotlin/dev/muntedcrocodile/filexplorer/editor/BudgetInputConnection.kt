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
        // Sora commits by deleting the composition and then editing at the cursor.
        // Only a collapsed caret at its end guarantees the preflighted replacement.
        if (!composing && active != null && selection() != (active.second to active.second)) return false
        val (start, end) = active ?: selection()
        if (!content.permitsRange(start, end, text)) return false
        val deleteFirst = if (composing) active == null else active != null
        if (!deleteFirst || start == end) return true
        // A lone LF is dispatched as an Enter key without deleting a composition.
        if (!composing && text.length == 1 && text[0] == '\n') return true
        // A leading newline can trigger additional indentation after deletion.
        if (text.firstOrNull() == '\r' || text.firstOrNull() == '\n') return false
        return content.permitsRange(start, end, "")
    }

    override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean =
        permits(text, true) && target.setComposingText(text, newCursorPosition)

    override fun setComposingText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean =
        permits(text, true) && target.setComposingText(text, newCursorPosition, textAttribute)

    override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean =
        permits(text, false) && target.commitText(text, newCursorPosition)

    override fun commitText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean =
        permits(text, false) && target.commitText(text, newCursorPosition, textAttribute)

    override fun replaceText(
        start: Int, end: Int, text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?,
    ): Boolean = editable() && content.permitsRange(minOf(start, end), maxOf(start, end), text) &&
        target.replaceText(start, end, text, newCursorPosition, textAttribute)
}
