// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.search

import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Name patterns get content search's repeat cap, Stop checks and time budget. */
class NameSearchTest {
    private fun events(q: SearchQuery) = runBlocking {
        withTimeout(30_000) { Search.run(q, nameBudgetNanos = 100_000_000).toList() }
    }

    @Test fun catastrophicNamePatternsAreSkippedNotUnmatched() {
        FileSystems.register(JavaIoFileSystem)
        val dir = Files.createTempDirectory("names").toFile()
        try {
            val long = "a".repeat(200)
            File(dir, long).writeText("x")
            File(dir, "x=y").writeText("x")
            val root = Location.Local(dir.absolutePath)
            for ((mode, pattern) in listOf(MatchMode.REGEX to ".*.*.*.*.*.*=", MatchMode.GLOB to "*a*a*a*a*a*a*a*a*b")) {
                val all = events(SearchQuery(root, pattern, mode))
                val skipped = all.filterIsInstance<SearchEvent.Problem>()
                assertEquals(pattern, listOf(Search.TIMED_OUT), skipped.map { it.message })
                assertTrue(pattern, (skipped.single().location as Location.Local).path.endsWith("/" + long))
                assertFalse(pattern, all.filterIsInstance<SearchEvent.Match>().any { it.entry.name == long })
            }
            // The regex still matches names it can decide in time.
            val found = events(SearchQuery(root, ".*.*.*.*.*.*=", MatchMode.REGEX)).filterIsInstance<SearchEvent.Match>()
            assertEquals(listOf("x=y"), found.map { it.entry.name })
        } finally { dir.deleteRecursively() }
    }

    @Test fun namePatternsHaveTheRepeatCap() {
        for (bad in listOf("(?:(?=)){2000000000}b", "(?x)a{2000, 2000}")) {
            assertThrows(bad, IllegalArgumentException::class.java) {
                Search.nameMatcher(SearchQuery(Location.Local("/"), bad, MatchMode.REGEX))
            }
        }
        val glob = Search.nameMatcher(SearchQuery(Location.Local("/"), "*.t?t", MatchMode.GLOB))
        assertTrue(glob("notes.txt")); assertFalse(glob("notes.txt.bak"))
    }
}
