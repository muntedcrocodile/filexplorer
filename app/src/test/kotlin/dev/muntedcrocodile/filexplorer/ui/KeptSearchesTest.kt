// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.search.SearchEvent
import dev.muntedcrocodile.filexplorer.search.SearchQuery
import dev.muntedcrocodile.filexplorer.workspace.ViewSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class KeptSearchesTest {
    private val data = Location.Local("/data")
    private val server = Location.Remote("nas", "/", "sftp://nas", "f1")

    private val started = ArrayList<SearchSession>()

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun reset() {
        AppState.overlays.clear()
        listOf("a", "b").forEach(AppState::closed)
        // A search that was only cancelled can still use the main dispatcher from its own thread.
        runBlocking { started.forEach { it.close(); it.scope().coroutineContext.job.cancelAndJoin() } }
        Dispatchers.resetMain()
    }

    private fun SearchSession.scope() =
        javaClass.getDeclaredField("scope").apply { isAccessible = true }.get(this) as CoroutineScope

    private fun matches(count: Int) = List(count) { i ->
        Location.Local("/data/$i").let { SearchEvent.Match(Entry(it, it.name, EntryType.FILE), it.name, data) }
    }

    /** A search in [root] that has found [count] entries and goes on until it is stopped. */
    private fun search(root: Location = data, count: Int = 3, form: SearchForm = SearchForm("x")): SearchSession {
        val session = SearchSession { flow { matches(count).forEach { emit(it) }; emit(SearchEvent.Progress(count, "end", count)); awaitCancellation() } }
            .also(started::add)
        session.start(SearchQuery(root, form.pattern), ViewSettings(), form)
        val end = System.nanoTime() + 5_000_000_000
        while (session.status?.endsWith("end") != true && System.nanoTime() < end) Thread.sleep(1)
        assertEquals(count, session.results.size)
        return session
    }

    @Test fun resultsAndFormAreThereWhenSearchOpensAgain() {
        val kept = KeptSearches()
        val session = search(form = SearchForm("x", minSize = "1 MB", days = "3"))
        kept.keep("a", session)
        assertFalse(session.running)
        val again = kept.open("a")
        assertEquals(3, again.results.size)
        assertEquals("Stopped: 3 found so far; the rest was not searched", again.status)
        assertEquals(SearchForm("x", minSize = "1 MB", days = "3"), again.form)
        assertEquals(data, again.root)
        assertTrue("another tab", kept.open("b").results.isEmpty())
    }

    @Test fun aSearchThatNeverRanIsNotKept() {
        val kept = KeptSearches()
        val session = kept.open("a")
        kept.keep("a", session)
        assertNotSame(session, kept.open("a"))
        assertNull(session.status)
    }

    @Test fun closingTheTabDropsItsSearch() {
        val session = search()
        AppState.searches.keep("a", session)
        assertSame(session, Overlay.Search(data, "a").session)
        AppState.closed("a")
        assertTrue(session.results.isEmpty())
        assertNotSame(session, Overlay.Search(data, "a").session)
    }

    @Test fun aChangedConnectionDropsWhatWasFoundOnIt() {
        val local = search()
        val inArchive = search(Location.Archive(server, "docs"))
        AppState.searches.keep("a", local)
        AppState.searches.keep("b", inArchive)
        AppState.forgetSearches { it == "other" }
        assertEquals(3, inArchive.results.size)
        // Also when it is on screen, where it can search again.
        AppState.push(Overlay.Search(server, "b"))
        AppState.forgetSearches { it == "nas" }
        assertTrue(inArchive.results.isEmpty())
        assertNull(inArchive.status)
        assertEquals(3, local.results.size)
    }

    @Test fun theOldestSearchesGoWhenTogetherTheyHoldTooMuch() {
        val kept = KeptSearches(maxMatches = 7)
        val sessions = listOf("a", "b", "c").associateWith { search() }
        for ((tab, session) in sessions) kept.keep(tab, session)
        assertEquals(listOf(0, 3, 3), sessions.values.map { it.results.size })
        // One search alone stays, however large.
        val large = search(count = 9)
        kept.keep("d", large)
        assertSame(large, kept.open("d"))
        assertEquals(0, sessions.getValue("c").results.size)
    }
}
