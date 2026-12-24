// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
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
            assertTrue(status, status.startsWith("Finished") && status.contains("1 skipped (${Search.TIMED_OUT})"))
        } finally {
            session.close()
            Dispatchers.resetMain()
            dir.deleteRecursively()
        }
    }
}
