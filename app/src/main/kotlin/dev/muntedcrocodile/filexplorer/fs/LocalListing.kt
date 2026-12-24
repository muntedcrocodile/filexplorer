// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.fs

import java.io.Closeable
import java.io.IOException

/** One open folder. Failures are [DirectoryReadException]s, from [close] too. */
internal interface DirectoryReader : Closeable {
    /** The next name in folder order, or null at the end. */
    fun next(): String?
}

/** [code] is an errno. */
internal class DirectoryReadException(val code: Int) : IOException("Directory read failed: errno $code")

/** Lists [path] from [open], reading each name's metadata with [entry]. */
internal fun listDirectory(path: String, open: () -> DirectoryReader, entry: (String) -> Entry): Listing {
    val names = mutableListOf<String>()
    val reader = open()
    // As File.list() does: a failed read ends the folder.
    try {
        reader.use { while (true) names.add(it.next() ?: break) }
    } catch (_: DirectoryReadException) {}
    var failures = 0
    val entries = names.mapNotNull { name ->
        try { entry(name) } catch (_: FsException) { failures++; null }
    }
    return Listing(entries, complete = failures == 0,
        note = if (failures > 0) "$failures entr${if (failures == 1) "y" else "ies"} could not be read" else null)
}
