// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException

/**
 * Collects the listing of one [folder] whose length the server decides, and fails it at a fixed size.
 *
 * It fails instead of returning the entries so far as incomplete, as a local read error does:
 * search and the folder picker would present them as the whole folder.
 *
 * Android commonly gives an app a 256 MB heap. An entry costs an estimated 370 bytes while it is
 * converted from [RemoteStat] and 290 afterwards, without its text. 200,000 entries are
 * therefore 74 MB, then 58 MB. The text is 32 MB at the limit, or 64 MB outside ASCII. That
 * leaves room for the screen and a second listing. It allows 160 characters of path, name and
 * link target for each of 200,000 entries.
 */
internal class ListingCollector(private val folder: String) {
    companion object {
        const val MAX_ENTRIES = 200_000
        const val MAX_TEXT = 32_000_000L
    }

    private var text = 0L
    val entries = ArrayList<RemoteStat>()

    fun add(entry: RemoteStat) {
        text += entry.path.length + entry.name.length + (entry.linkTarget?.length ?: 0)
        if (entries.size == MAX_ENTRIES || text > MAX_TEXT) {
            throw FsException(FsError.IO, "This folder is too large to list, or the server never ends the list: $folder")
        }
        entries.add(entry)
    }
}
