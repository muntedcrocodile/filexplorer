// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.fs

import dev.muntedcrocodile.filexplorer.remote.RemoteCancellation
import java.io.Closeable
import java.io.IOException

/** One open folder. Failures are [DirectoryReadException]s, from [close] too. */
internal interface DirectoryReader : Closeable {
    /** The next name in folder order, or null at the end. */
    fun next(): String?
}

/** [code] is an errno. */
internal class DirectoryReadException(val code: Int) : IOException("Directory read failed: errno $code")

private const val CANCEL_CHECK_ENTRIES = 256

/**
 * Lists [path] from [open], reading each name's metadata with [entry].
 *
 * A read error fails the whole listing instead of returning the names read so far as
 * incomplete: search and the folder picker use the entries without looking at
 * [Listing.complete], so they would present a shorter folder as the real one.
 */
internal fun listDirectory(path: String, open: () -> DirectoryReader, entry: (String) -> Entry): Listing {
    val entries = mutableListOf<Entry>()
    val problems = mutableListOf<String>()
    var failures = 0
    try {
        open().use { reader ->
            var read = 0
            while (true) {
                if (read++ % CANCEL_CHECK_ENTRIES == 0) RemoteCancellation.current?.check()
                val name = reader.next() ?: break
                try {
                    entries.add(entry(name))
                } catch (e: FsException) {
                    failures++
                    if (problems.size < 5) problems.add(visibleName("$name: ${e.userMessage}"))
                }
            }
        }
    } catch (e: DirectoryReadException) {
        RemoteCancellation.current?.check()
        throw listingError(path, e)
    }
    return Listing(entries, complete = failures == 0,
        note = if (failures > 0) "$failures entr${if (failures == 1) "y" else "ies"} could not be read. " +
            problems.joinToString(". ") else null)
}

// Linux errno values. Android's OsConstants are zero in host unit tests.
private const val EPERM = 1
private const val ENOENT = 2
private const val EACCES = 13

internal fun listingError(path: String, e: DirectoryReadException) = when (e.code) {
    EACCES, EPERM -> FsException(FsError.ACCESS_DENIED, "Android does not allow this app to list $path", e)
    ENOENT -> FsException(FsError.NOT_FOUND, "Not found: $path", e)
    else -> FsException(FsError.IO, "Cannot read directory $path", e)
}

/**
 * readdir(3) with its errors. File.list() drops them. Files.newDirectoryStream reports them
 * but decodes names differently from File.list() when they are not valid UTF-8, and names
 * identify files in bookmarks, journals and drafts.
 */
internal class NativeDirectoryReader(path: String) : DirectoryReader {
    private val error = IntArray(1)
    private var handle = LocalDirectory.open(path, error)

    init { if (handle == 0L) throw DirectoryReadException(error[0]) }

    override fun next(): String? {
        check(handle != 0L) { "Directory closed" }
        val name = LocalDirectory.read(handle, error)
        if (name == null && error[0] != 0) throw DirectoryReadException(error[0])
        return name
    }

    override fun close() {
        if (handle == 0L) return
        val code = LocalDirectory.close(handle.also { handle = 0L })
        if (code != 0) throw DirectoryReadException(code)
    }
}

@androidx.annotation.Keep
internal object LocalDirectory {
    init { System.loadLibrary("filexplorer_pty") }

    /** A handle that [close] must release, or zero with the errno in [error]. */
    @JvmStatic external fun open(path: String, error: IntArray): Long
    /** The next name as File.list() gives it. Null at the end, or with an errno in [error]. */
    @JvmStatic external fun read(handle: Long, error: IntArray): String?
    /** Zero or errno. Releases [handle] in both cases. */
    @JvmStatic external fun close(handle: Long): Int
}
