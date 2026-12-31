// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.search.MatchMode
import dev.muntedcrocodile.filexplorer.search.Search
import java.nio.file.Files
import dev.muntedcrocodile.filexplorer.search.SearchEvent
import dev.muntedcrocodile.filexplorer.search.SearchQuery
import dev.muntedcrocodile.filexplorer.workspace.ViewSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SearchSessionTest {
    @Test fun stoppedSearchCannotOverwriteReplacementStatus() = runBlocking {
        Dispatchers.setMain(coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher)
        val session = SearchSession { q ->
            flow {
                if (q.pattern == "slow") awaitCancellation()
                emit(SearchEvent.Finished(10, 0, 0))
            }
        }
        try {
            val query = SearchQuery(Location.Local("/"), "slow")
            session.start(query, ViewSettings())
            assertTrue(session.running)
            yield()
            session.stop()
            assertFalse(session.running)
            assertTrue(session.status!!.startsWith("Stopped"))
            session.start(query.copy(pattern = "fast"), ViewSettings())
            withTimeout(5000) { while (session.running) delay(1) }
            assertTrue(session.status!!.startsWith("Finished"))
        } finally {
            session.close()
            Dispatchers.resetMain()
        }
    }

    @Test fun unsupportedSyntaxIsAnErrorNotAnEmptyResult() = runBlocking {
        Dispatchers.setMain(coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher)
        FileSystems.register(JavaIoFileSystem)
        val dir = Files.createTempDirectory("search-error").toFile()
        val session = SearchSession()
        try {
            val all = SearchQuery(Location.Local(dir.absolutePath), "")
            session.start(all.copy(pattern = "(", mode = MatchMode.REGEX), ViewSettings())
            withTimeout(5000) { while (session.running) delay(1) }
            assertTrue(session.failed)
            assertTrue(session.status!!, session.status!!.startsWith("Invalid pattern: ") && '\n' !in session.status!!)
            for (q in listOf(all.copy(pattern = "a(?!b)", mode = MatchMode.REGEX), all.copy(pattern = "(a)\\1", mode = MatchMode.REGEX),
                all.copy(content = "(?<=a)b", contentRegex = true))) {
                session.start(q, ViewSettings())
                withTimeout(5000) { while (session.running) delay(1) }
                val status = session.status!!
                assertTrue(status, status.startsWith("Invalid pattern: ") && status.endsWith("(lookaround and backreferences aren't supported)"))
            }
        } finally {
            session.close()
            Dispatchers.resetMain()
            dir.deleteRecursively()
        }
    }

    @Test fun classThatFailsToLoadIsReportedNotThrown() = runBlocking {
        Dispatchers.setMain(coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher)
        var cause: Exception = IllegalStateException("bad pattern")
        val session = SearchSession { flow { throw ExceptionInInitializerError(cause) } }
        try {
            suspend fun status(): String? {
                session.start(SearchQuery(Location.Local("/"), "", content = "text"), ViewSettings())
                withTimeout(5000) { while (session.running) delay(1) }
                return session.status
            }
            // Never the exception's own words.
            val stopped = "Search stopped after a problem: Could not finish this with \"/\". Try again. 0 found so far; the rest was not searched."
            assertEquals(stopped, status())
            assertTrue(session.failed)
            cause = NullPointerException()
            assertEquals(stopped, status())
        } finally {
            session.close()
            Dispatchers.resetMain()
        }
    }

    /** Runs one search over [events] to its end. */
    private fun ended(vararg events: SearchEvent, check: (SearchSession) -> Unit) = runBlocking {
        Dispatchers.setMain(coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher)
        val session = SearchSession { flow { events.forEach { emit(it) } } }
        try {
            session.start(SearchQuery(Location.Local("/data"), "x"), ViewSettings())
            withTimeout(5000) { while (session.running) delay(1) }
            check(session)
        } finally {
            session.close()
            Dispatchers.resetMain()
        }
    }

    @Test fun aStartFolderThatCannotBeReadIsNotASearchWithoutMatches() = ended(
        SearchEvent.Problem(Location.Local("/data"), "Cannot reach nas."), SearchEvent.Finished(0, 0, 0),
    ) {
        assertTrue(it.failed)
        assertEquals("Could not search \"data\". Cannot reach nas.", it.status)
        assertEquals(0, it.problemCount)
    }

    @Test fun onlyArchiveSearchExplainsEncryptedFiles() {
        assertTrue(contentHint(false, archive = true).contains("Extract them and search the copies. If a file opens in the editor"))
        assertFalse(contentHint(false).contains("encrypted"))
    }

    @Test fun largeFilesReadOnlyInPartAreSaid() {
        val part = SearchEvent.CutShort(Location.Local("/data/big.log"))
        ended(part, SearchEvent.Finished(2, 0, 0)) {
            assertEquals("Finished: 2 checked, 0 found, 1 large file searched only in its first 8 MiB", it.status)
        }
        val other = SearchEvent.CutShort(Location.Local("/data/other.log"))
        ended(part, other, SearchEvent.Finished(2, 0, 0)) {
            assertEquals(listOf(part.location, other.location), it.problems.map { problem -> problem.location })
            assertTrue(it.problems.all { problem -> "8 MiB" in problem.message })
        }
        ended(part, part, part, SearchEvent.Finished(3, 0, 0)) {
            assertEquals("Finished: 3 checked, 0 found, 3 large files searched only in their first 8 MiB", it.status)
        }
        assertTrue(contentHint(true).contains("may read ahead"))
        for (remote in listOf(true, false)) assertTrue(contentHint(remote).endsWith("Only the first 8 MiB of each file is searched."))
        assertEquals(8L * 1024 * 1024, Search.CONTENT_LIMIT)
    }

    @Test fun matchesPastTheLimitAreCountedInTheStatus() {
        fun match(i: Int) = Location.Local("/data/$i").let { SearchEvent.Match(Entry(it, it.name, EntryType.FILE), it.name, Location.Local("/data")) }
        ended(match(1), match(2), SearchEvent.Finished(2, 2, 0)) { assertEquals("Finished: 2 checked, 2 found", it.status) }
        ended(match(1), match(2), SearchEvent.Finished(900, 700, 0)) {
            assertEquals("Finished: 900 checked, 700 found (showing first 2)", it.status)
        }
    }

    @Test fun onlyTheStartAndTheEndAreReadOut() = runBlocking {
        Dispatchers.setMain(coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher)
        val session = SearchSession { flow { emit(SearchEvent.Progress(200, "/data", 0)); awaitCancellation() } }
        try {
            session.start(SearchQuery(Location.Local("/data"), "x"), ViewSettings())
            assertTrue(session.announced)
            withTimeout(5000) { while (session.status == "Searching…") delay(1) }
            assertFalse(session.status, session.announced)
            session.stop()
            assertTrue(session.announced)
        } finally {
            session.close()
            Dispatchers.resetMain()
        }
    }

    @Test fun placesThatCouldNotBeSearchedAreKeptWithTheirReason() {
        val problem = SearchEvent.Problem(Location.Local("/data/private"), "Not allowed.")
        ended(problem, SearchEvent.Finished(812, 0, 0)) {
            assertFalse(it.failed)
            assertEquals("Finished: 812 checked, 0 found", it.status)
            assertEquals(listOf(problem), it.problems.toList())
        }
        ended(*Array(SearchSession.MAX_PROBLEMS + 20) { problem }, SearchEvent.Finished(812, 4, 0)) {
            assertEquals(SearchSession.MAX_PROBLEMS, it.problems.size)
            assertEquals(SearchSession.MAX_PROBLEMS + 20, it.problemCount)
        }
        assertEquals("1 place could not be searched", unsearchedPlaces(1))
        assertEquals("3 places could not be searched", unsearchedPlaces(3))
    }

    @Test fun slowRegexFileIsReportedSkippedWithinTheBound() = runBlocking {
        Dispatchers.setMain(coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher)
        FileSystems.register(JavaIoFileSystem)
        val dir = Files.createTempDirectory("search-timeout").toFile()
        java.io.File(dir, "a-hit.txt").writeText("key=value\n")
        java.io.File(dir, "b-slow.txt").writeText("a".repeat(1_000_000))
        // Close to the largest pattern accepted: about a minute on the slow file.
        val session = SearchSession { q -> Search.run(q, regexBudgetNanos = 2_000_000_000) }
        try {
            val started = System.nanoTime()
            session.start(SearchQuery(Location.Local(dir.absolutePath), "", content = "(?:a?b?c?d?e?){350}=", contentRegex = true), ViewSettings())
            withTimeout(30_000) { while (session.running) delay(5) }
            assertTrue(System.nanoTime() - started < 20_000_000_000)
            assertEquals(listOf("a-hit.txt"), session.results.map { it.entry.name })
            val status = session.status!!
            assertTrue(status, status.startsWith("Finished"))
            assertEquals(listOf("b-slow.txt" to Search.TIMED_OUT), session.problems.map { it.location.name to it.message })
            assertEquals(1, session.problemCount)
        } finally {
            session.close()
            Dispatchers.resetMain()
            dir.deleteRecursively()
        }
    }
}
