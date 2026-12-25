// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.workspace

import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The path bar's list/grid toggle through the workspace store, its saved file and a restart. */
class ViewModePersistenceTest {
    @get:Rule val tmp = TemporaryFolder()

    private val a = Location.Local("/a")
    private val b = Location.Local("/b")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val file by lazy { File(tmp.root, "workspace.json") }

    @After fun stop() = scope.cancel()

    private fun open() = WorkspaceStore(scope, homePath = { "/start" }) { _, _ -> Listing(emptyList()) }.also { it.loadFile(file) }
    private fun WorkspaceStore.mode(id: String) = state.value.tab(id)!!.overrides.effectiveViewMode
    private fun WorkspaceStore.toggle(id: String) = setViewMode(id, mode(id).toggled)

    /** Saved overrides by tab id, once the latest change is on disk. */
    private suspend fun WorkspaceStore.saved(): Map<String, JSONObject> {
        withTimeout(5000) { saveStatus.first { it == SaveStatus.SAVED } }
        val tabs = JSONObject(file.readText()).getJSONArray("tabs")
        return (0 until tabs.length()).map(tabs::getJSONObject).associate { it.getString("id") to it.getJSONObject("overrides") }
    }

    @Test fun theToggleNamesAndSwitchesToTheOtherView() {
        assertEquals("Switch to grid view", ViewMode.LIST.toggleLabel)
        assertEquals(ViewMode.GRID, ViewMode.LIST.toggled)
        assertEquals("Switch to list view", ViewMode.GRID.toggleLabel)
        assertEquals(ViewMode.LIST, ViewMode.GRID.toggled)
    }

    @Test fun togglingOneTabPersistsForThatTabOnlyUntilReset() = runBlocking {
        val store = open()
        val photos = store.openTab(a)
        val work = store.openTab(b)
        store.toggle(photos)
        assertEquals(ViewMode.GRID, store.mode(photos))
        assertEquals(ViewMode.LIST, store.mode(work))
        val saved = store.saved()
        assertEquals("GRID", saved.getValue(photos).getString("viewMode"))
        assertFalse(saved.getValue(work).has("viewMode"))

        val restarted = open()
        assertEquals(ViewMode.GRID, restarted.mode(photos))
        assertEquals(ViewMode.LIST, restarted.mode(work))
        // Browsing in the tab keeps its layout.
        restarted.navigate(photos, b)
        assertEquals(ViewMode.GRID, restarted.mode(photos))

        restarted.toggle(work)
        restarted.resetOverrides(photos)
        assertEquals(ViewMode.LIST, restarted.mode(photos))
        assertEquals(ViewMode.GRID, restarted.mode(work))
        val reset = restarted.saved()
        assertFalse(reset.getValue(photos).has("viewMode"))
        assertEquals("GRID", reset.getValue(work).getString("viewMode"))
    }
}
