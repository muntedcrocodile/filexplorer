// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.rosemoe.sora.widget

/** Sora exposes hasComposingText but keeps the range on its package-private connection.
 * Read it live, since edits, cursor moves and resets can move or cancel composition. */
internal fun CodeEditor.compositionBounds(): Pair<Int, Int>? {
    val range = inputConnection.composingText
    return if (range.startIndex >= 0 && range.endIndex >= 0) range.startIndex to range.endIndex else null
}

/** Clipboard paste uses this connection even when the IME sees a wrapper. */
internal fun CodeEditor.pasteConnection(): android.view.inputmethod.InputConnection? = inputConnection
