// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.search

import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchCostTest {
    private val root = Location.Local("/search-cost-test")

    private fun search(entries: Int, content: String? = null): List<SearchEvent> {
        val listing = Listing(List(entries) { i -> "%06d".format(i).let { Entry(Location.Local("${root.path}/$it"), it, EntryType.FILE) } })
        FileSystems.register(object : FileSystem by JavaIoFileSystem {
            override fun handles(location: Location) = location is Location.Local && location.path.startsWith(root.path)
            override fun list(dir: Location) = listing
            override fun openInput(location: Location, offset: Long) = "needle".byteInputStream()
        })
        return runBlocking { Search.run(SearchQuery(root, "", content = content)).toList() }
    }

    @Test fun matchesPastTheLimitAreOnlyCounted() {
        for ((entries, content) in listOf(50_000 to null, 6_000 to "needle")) {
            val events = search(entries, content)
            assertEquals((0 until Search.MAX_MATCHES).map { "%06d".format(it) }, events.filterIsInstance<SearchEvent.Match>().map { it.relative })
            assertTrue("${events.size}", events.size <= Search.MAX_MATCHES + entries / 200 + 2)
            assertEquals(entries, (events.last() as SearchEvent.Finished).matches)
            // The running count goes on too.
            assertEquals(entries - 1, events.filterIsInstance<SearchEvent.Progress>().last().matches)
        }
    }
}
