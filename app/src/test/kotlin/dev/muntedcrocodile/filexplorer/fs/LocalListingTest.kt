// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.fs

import dev.muntedcrocodile.filexplorer.remote.RemoteCancellation
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class LocalListingTest {
    /** Gives [names], then fails with [failure] or ends. [onNext] sees the 1-based number of each read. */
    private class Reader(
        names: List<String>, private val failure: Int? = null, private val closing: Int? = null,
        private val onNext: (Int) -> Unit = {},
    ) : DirectoryReader {
        private val rest = names.iterator()
        var reads = 0
        var closes = 0

        override fun next(): String? {
            onNext(++reads)
            if (rest.hasNext()) return rest.next()
            failure?.let { throw DirectoryReadException(it) }
            return null
        }

        override fun close() {
            closes++
            closing?.let { throw DirectoryReadException(it) }
        }
    }

    private fun entry(name: String) = Entry(Location.Local("/card/$name"), name, EntryType.FILE)
    private fun list(reader: Reader) = listDirectory("/card", { reader }, ::entry)
    private fun failure(open: () -> DirectoryReader) =
        assertThrows(FsException::class.java) { listDirectory("/card", open, ::entry) }

    @Test fun errorAfterTheFirstNameIsNotAListing() {
        val reader = Reader(listOf("a"), failure = EIO)
        val e = failure { reader }
        assertEquals(FsError.IO, e.error)
        assertEquals("Cannot read directory /card", e.message)
        assertEquals(1, reader.closes)
    }

    @Test fun aNoteShowsHiddenCharactersInNames() {
        val listing = listDirectory("/card", { Reader(listOf("a\u202Eb\nc")) }) {
            throw FsException(FsError.IO, "Cannot read $it")
        }
        assertFalse(listing.complete)
        assertEquals("1 entry could not be read. a\\u202eb\\nc: Cannot read a\\u202eb\\nc", listing.note)
    }

    @Test fun errorBeforeAnyNameIsNotAnEmptyFolder() {
        val reader = Reader(emptyList(), failure = EIO)
        assertEquals(FsError.IO, failure { reader }.error)
        assertEquals(1, reader.closes)
    }

    @Test fun errorWhileOpeningIsNotAListing() {
        assertEquals(FsError.IO, failure { throw DirectoryReadException(EIO) }.error)
    }

    @Test fun errorWhileClosingIsNotAListing() {
        val reader = Reader(listOf("a"), closing = EIO)
        assertEquals(FsError.IO, failure { reader }.error)
        assertEquals(1, reader.closes)
    }

    @Test fun missingReadAccessIsDeniedWhereverItShows() {
        val reader = Reader(emptyList(), failure = EPERM)
        for (e in listOf(failure { throw DirectoryReadException(EACCES) }, failure { reader })) {
            assertEquals(FsError.ACCESS_DENIED, e.error)
            assertEquals("Android does not allow this app to list /card", e.message)
        }
        assertEquals(1, reader.closes)
    }

    @Test fun cancelStopsALargeFolder() {
        val scope = RemoteCancellation()
        val reader = Reader(List(1000) { "f$it" }) { if (it == 300) scope.cancel() }
        assertThrows(CancellationException::class.java) { scope.run { list(reader) } }
        assertEquals(512, reader.reads)
        assertEquals(1, reader.closes)
    }

    @Test fun cancelIsNotReportedAsAReadError() {
        val scope = RemoteCancellation()
        val reader = Reader(listOf("a"), failure = EIO) { if (it == 2) scope.cancel() }
        assertThrows(CancellationException::class.java) { scope.run { list(reader) } }
        assertEquals(1, reader.closes)
    }

    @Test fun eachNameIsLookedUpOnceInFolderOrder() {
        val names = List(600) { "f$it" }.reversed()
        val seen = mutableListOf<String>()
        val reader = Reader(names)
        val listing = listDirectory("/card", { reader }) { seen.add(it); entry(it) }
        assertEquals(names, seen)
        assertEquals(names, listing.entries.map { it.name })
        assertEquals(true, listing.complete)
        assertEquals(1, reader.closes)
    }

    @Test fun anEntryThatCannotBeReadLeavesTheListingIncomplete() {
        val listing = listDirectory("/card", { Reader(listOf("a", "b", "c")) }) {
            if (it == "b") throw FsException(FsError.IO, "I/O error") else entry(it)
        }
        assertEquals(listOf("a", "c"), listing.entries.map { it.name })
        assertFalse(listing.complete)
        assertEquals("1 entry could not be read. b: I/O error", listing.note)
    }

    private companion object {
        const val EPERM = 1
        const val EIO = 5
        const val EACCES = 13
    }
}
