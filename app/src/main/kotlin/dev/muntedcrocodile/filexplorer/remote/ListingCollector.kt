// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import java.util.Locale

/**
 * Collects the listing of one [folder] whose length the server decides, and fails it at a fixed size.
 *
 * It fails instead of returning the entries so far as incomplete, as a local read error does:
 * search and the folder picker would present them as the whole folder.
 *
 * Android commonly gives an app a 256 MB heap. An entry costs an estimated 430 bytes while it is
 * given the location the caller used and 290 afterwards, without its text. 200,000 entries are
 * therefore 86 MB, then 58 MB. Their text is 32 MB at most, which allows each entry 160 bytes of
 * path, name and link target. A refresh keeps the old listing until the new one is complete, so
 * one folder at both limits needs 58 + 32 + 86 + 32 = 208 MB. Two such folders refreshed at the
 * same time do not fit.
 */
internal class ListingCollector(private val folder: String) {
    companion object {
        const val MAX_ENTRIES = 200_000
        const val MAX_TEXT_BYTES = 32_000_000L

        /** Android stores a string in one byte a character if all of it is ASCII without NUL, otherwise in two. */
        private fun bytes(text: String): Long =
            if (text.all { it in '\u0001'..'\u007f' }) text.length.toLong() else 2L * text.length
    }

    /** The cause of the failure at the limit, which tells it from other errors. */
    class LimitReached : Exception()

    private var received = 0
    private var text = 0L
    val entries = ArrayList<Entry>()

    fun add(entry: Entry) {
        count(bytes(entry.path) + bytes(entry.name) + (entry.linkTarget?.let { bytes(it) } ?: 0L))
        entries.add(entry)
    }

    /** Counts an entry that is left out, such as `..`. A server can send those for ever too. */
    fun skip() = count(0L)

    private fun count(bytes: Long) {
        received++
        text += bytes
        if (received > MAX_ENTRIES || text > MAX_TEXT_BYTES) {
            val limit = "%,d".format(Locale.ROOT, MAX_ENTRIES)
            throw FsException(FsError.IO,
                "This folder has more than $limit entries, or its names are too long to hold in memory: $folder", LimitReached())
        }
    }
}
