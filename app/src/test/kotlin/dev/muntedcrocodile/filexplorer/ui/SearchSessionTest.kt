// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.fs.Location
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
}
