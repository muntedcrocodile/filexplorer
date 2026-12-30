// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.search

import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.fs.Failure
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class SearchRunTest {
    /** Files named bad.txt open but fail on the second read, as many under /proc do. */
    private class FailingReads(private val dir: File, private val beforeFailing: () -> Unit = {}) : FileSystem by JavaIoFileSystem {
        override fun handles(location: Location) = location is Location.Local && location.path.startsWith(dir.path)
        override fun openInput(location: Location, offset: Long): InputStream {
            val input = JavaIoFileSystem.openInput(location, offset)
            if (location.name != "bad.txt") return input
            return object : InputStream() {
                private var reads = 0
                override fun read(): Int = throw UnsupportedOperationException()
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (reads++ == 0) return input.read(b, off, 1)
                    beforeFailing()
                    throw IOException("read failed: EIO (I/O error)")
                }
                override fun close() = input.close()
            }
        }
    }

    @Test fun theDepthLimitNamesTheFolderThatWasNotSearched() {
        val dir = tree()
        try {
            FileSystems.register(FailingReads(dir))
            val query = SearchQuery(Location.Local(dir.path), "d.txt", mode = MatchMode.GLOB, maxDepth = 1)
            val events = runBlocking { Search.run(query).toList() }
            assertEquals(listOf("sub"), events.filterIsInstance<SearchEvent.Problem>().map { it.location.name })
            assertEquals(0, events.filterIsInstance<SearchEvent.Finished>().single().matches)
        } finally { dir.deleteRecursively() }
    }

    private fun tree(): File = Files.createTempDirectory("search-run").toFile().apply {
        for (name in listOf("a.txt", "bad.txt", "c.txt", "sub/d.txt")) File(this, name).apply { parentFile!!.mkdirs(); writeText("needle\n") }
    }

    @Test fun aFileThatFailsWhileReadIsReportedAndTheSearchGoesOn() {
        val dir = tree()
        try {
            FileSystems.register(FailingReads(dir))
            val events = runBlocking { Search.run(SearchQuery(Location.Local(dir.path), "", content = "needle")).toList() }
            assertEquals(listOf("a.txt", "c.txt", "sub/d.txt"), events.filterIsInstance<SearchEvent.Match>().map { it.relative })
            assertEquals(listOf("bad.txt" to Failure.STORAGE.text("bad.txt")), events.filterIsInstance<SearchEvent.Problem>().map { it.location.name to it.message })
            assertEquals(3, events.filterIsInstance<SearchEvent.Finished>().single().matches)
        } finally { dir.deleteRecursively() }
    }

    @Test fun aFolderThatFailsWhileListedIsReportedAndTheSearchGoesOn() {
        val dir = tree()
        try {
            FileSystems.register(object : FileSystem by JavaIoFileSystem {
                override fun handles(location: Location) = location is Location.Local && location.path.startsWith(dir.path)
                override fun list(dir: Location): Listing =
                    if (dir.name == "sub") throw IOException("readdir failed: EIO (I/O error)") else JavaIoFileSystem.list(dir)
            })
            val events = runBlocking { Search.run(SearchQuery(Location.Local(dir.path), "c")).toList() }
            assertEquals(listOf("c.txt"), events.filterIsInstance<SearchEvent.Match>().map { it.relative })
            assertEquals(listOf("sub" to Failure.STORAGE.text("sub")), events.filterIsInstance<SearchEvent.Problem>().map { it.location.name to it.message })
        } finally { dir.deleteRecursively() }
    }

    @Test fun missingFilterFactsAreReportedOnlyForCandidates() {
        val dir = tree()
        try {
            FileSystems.register(object : FileSystem by JavaIoFileSystem {
                override fun handles(location: Location) = location is Location.Local && location.path.startsWith(dir.path)
                override fun list(dir: Location) = JavaIoFileSystem.list(dir).let { listing ->
                    listing.copy(entries = listing.entries.map { it.copy(size = null, modified = null) })
                }
            })
            val query = SearchQuery(Location.Local(dir.path), "a.txt", type = TypeFilter.FILES)
            for (q in listOf(query.copy(minSize = 1), query.copy(modifiedBefore = 50))) {
                val events = runBlocking { Search.run(q).toList() }
                assertEquals(listOf("a.txt"), events.filterIsInstance<SearchEvent.Problem>().map { it.location.name })
                assertEquals(0, events.filterIsInstance<SearchEvent.Finished>().single().matches)
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun foldersThatFailOrAreIncompleteAreReported() {
        val dir = tree()
        try {
            val root = Location.Local(dir.path)
            fun problems(listing: (Location) -> Listing): List<Pair<Location, String>> {
                FileSystems.register(object : FileSystem by JavaIoFileSystem {
                    override fun handles(location: Location) = location is Location.Local && location.path.startsWith(dir.path)
                    override fun list(dir: Location): Listing = listing(dir)
                })
                return runBlocking { Search.run(SearchQuery(root, "a")).toList() }
                    .filterIsInstance<SearchEvent.Problem>().map { it.location to it.message }
            }
            val sub = Location.Local("${dir.path}/sub")
            val denied = FsException(FsError.ACCESS_DENIED, "Not allowed here.")
            assertEquals(listOf(root to "Not allowed here."), problems { throw denied })
            assertEquals(listOf(sub to "Not allowed here."), problems { if (it == sub) throw denied else JavaIoFileSystem.list(it) })
            assertEquals(listOf(sub to "2 entries could not be read"),
                problems { JavaIoFileSystem.list(it).run { if (it == sub) copy(complete = false, note = "2 entries could not be read") else this } })
        } finally { dir.deleteRecursively() }
    }

    @Test fun contentSearchReportsMalformedUtf8WithoutZeroBytes() {
        val dir = tree()
        try {
            FileSystems.register(FailingReads(dir))
            File(dir, "export.txt").writeText("café", Charsets.ISO_8859_1)
            val query = SearchQuery(Location.Local(dir.path), "export", content = "café")
            val events = runBlocking { Search.run(query).toList() }
            assertEquals(listOf("export.txt"), events.filterIsInstance<SearchEvent.Problem>().map { it.location.name })
        } finally { dir.deleteRecursively() }
    }

    @Test fun contentSearchReportsAnExportItCannotReadAsText() {
        val dir = tree()
        try {
            FileSystems.register(FailingReads(dir))
            File(dir, "export.txt").writeText("needle", Charsets.UTF_16)
            val query = SearchQuery(Location.Local(dir.path), "export", content = "needle")
            val events = runBlocking { Search.run(query).toList() }
            assertEquals(listOf("export.txt"), events.filterIsInstance<SearchEvent.Problem>().map { it.location.name })
        } finally { dir.deleteRecursively() }
    }

    @Test fun aReadThatFailsBecauseOfStopIsNotReported() {
        val dir = tree()
        try {
            val events = ArrayList<SearchEvent>()
            runBlocking {
                var job: Job? = null
                FileSystems.register(FailingReads(dir) { job!!.cancel() })
                job = launch { Search.run(SearchQuery(Location.Local(dir.path), "", content = "needle")).collect { events.add(it) } }
                job.join()
            }
            assertEquals(listOf("a.txt"), events.map { (it as SearchEvent.Match).relative })
        } finally { dir.deleteRecursively() }
    }
}
