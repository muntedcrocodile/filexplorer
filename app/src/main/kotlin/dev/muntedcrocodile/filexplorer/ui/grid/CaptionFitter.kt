// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui.grid

import dev.muntedcrocodile.filexplorer.fs.visibleName

/**
 * Captions for one tile width. Laying out text is the expensive part of a new tile, and a plain
 * [NameTruncation.truncate] lays a long name out about seven times. The caption font is monospaced,
 * so [columns] (characters per line, 0 when unknown) settles short names without any layout and
 * gives the search a starting point that is normally exact. [fits] still decides every truncated
 * caption, so a wrong estimate only costs time.
 *
 * Remembers the last [limit] captions, so scrolling back costs no layout. Not thread-safe: use it
 * from composition only.
 */
internal class CaptionFitter(
    private val lines: Int,
    private val columns: (isDirectory: Boolean) -> Int,
    private val limit: Int = 1024,
    private val fits: (text: String, isDirectory: Boolean) -> Boolean,
) {
    private data class Name(val name: String, val isDirectory: Boolean)

    private val known = object : LinkedHashMap<Name, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Name, String>?) = size > limit
    }

    fun caption(name: String, isDirectory: Boolean): String {
        val key = Name(name, isDirectory)
        return known[key] ?: fit(visibleName(name), isDirectory).also { known[key] = it }
    }

    private fun fit(text: String, isDirectory: Boolean): String {
        val perLine = columns(isDirectory)
        val length = text.length + if (isDirectory) 1 else 0
        // One line of plain characters fits wherever the text could break.
        if (length <= perLine && text.all { it in ' '..'~' }) return if (isDirectory) "$text/" else text
        return NameTruncation.truncate(text, isDirectory, if (perLine > 0) perLine * lines else null) { fits(it, isDirectory) }
    }
}
