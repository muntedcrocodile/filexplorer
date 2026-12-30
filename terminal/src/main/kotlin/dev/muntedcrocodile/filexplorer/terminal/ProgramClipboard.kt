// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

/**
 * Lets programs change the clipboard (OSC 52) only while the user can see their terminal, and tells
 * the user about every change. [tell] gets the number of changes since the last quiet moment, never
 * the text. It is called at once for the first change and then at most every [INTERVAL_MS], so many
 * changes make one notice that counts. Main thread only.
 */
internal class ProgramClipboard(
    private val onScreen: () -> Boolean,
    private val write: (String) -> Unit,
    private val tell: (Int) -> Unit,
    private val post: (Runnable, delayMs: Long) -> Unit,
) {
    private var changes = 0
    private var told = 0
    private var waiting = false

    fun set(text: String) {
        if (!onScreen()) return
        write(text)
        changes++
        if (!waiting) tellNow()
    }

    private fun tellNow() {
        told = changes
        tell(changes)
        waiting = true
        post({
            waiting = false
            if (changes > told) tellNow() else { changes = 0; told = 0 }
        }, INTERVAL_MS)
    }

    companion object { const val INTERVAL_MS = 2000L }
}
