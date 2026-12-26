// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.workspace

import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewModeTest {
    private val a = Location.Local("/a")
    private val b = Location.Local("/b")

    private fun <T> withStore(block: (WorkspaceStore) -> T): T {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            return block(WorkspaceStore(scope) { _, _ -> Listing(emptyList()) })
        } finally { scope.cancel() }
    }

    private fun WorkspaceStore.mode(id: String) = state.value.tab(id)!!.overrides.effectiveViewMode

    @Test fun viewModeRoundTripsThroughTabJson() {
        val tab = Tab(id = "t", location = a, overrides = ViewOverrides(sortKey = SortKey.SIZE, viewMode = ViewMode.GRID))
        val json = JSONObject(tab.toJson().toString())
        assertEquals("GRID", json.getJSONObject("overrides").getString("viewMode"))
        val back = Tab.fromJson(json)
        assertEquals(ViewMode.GRID, back.overrides.viewMode)
        assertEquals(tab, back)
        // LIST is stored as "inherit": no key at all.
        assertFalse(ViewOverrides().toJson().has("viewMode"))
    }

    @Test fun legacyAndUnknownJsonLoadAsList() {
        val legacy = JSONObject("""{"id":"t","location":{"k":"local","path":"/a"},"back":[],"forward":[],"overrides":{"sortKey":"SIZE"}}""")
        assertNull(Tab.fromJson(legacy).overrides.viewMode)
        assertEquals(ViewMode.LIST, Tab.fromJson(legacy).overrides.effectiveViewMode)
        val noOverrides = JSONObject("""{"id":"t","location":{"k":"local","path":"/a"}}""")
        assertEquals(ViewMode.LIST, Tab.fromJson(noOverrides).overrides.effectiveViewMode)
        assertEquals(ViewMode.LIST, ViewOverrides.fromJson(JSONObject("""{"viewMode":"MOSAIC"}""")).effectiveViewMode)
    }

    @Test fun viewModeIsNotASettingDefaultOrPreset() {
        val grid = ViewOverrides(viewMode = ViewMode.GRID)
        assertEquals(ViewSettings(), grid.resolve(ViewSettings()))
        assertNull(ViewOverrides.diff(ViewSettings(), ViewSettings(sortKey = SortKey.SIZE)).viewMode)
        // A grid-only tab has no metadata overrides for the View screen.
        assertTrue(grid.isEmpty)
        assertFalse(grid.copy(sortKey = SortKey.SIZE).isEmpty)
    }

    @Test fun setViewModeChangesOnlyTheTargetTab() = withStore { store ->
        val first = store.openTab(a)
        val second = store.openTab(b)
        store.setViewMode(second, ViewMode.GRID)
        assertEquals(ViewMode.LIST, store.mode(first))
        assertEquals(ViewMode.GRID, store.mode(second))
        store.setViewMode(second, ViewMode.LIST)
        assertNull(store.state.value.tab(second)!!.overrides.viewMode)
    }

    @Test fun sortAndViewSettingChangesKeepGrid() = withStore { store ->
        val id = store.openTab(a)
        store.setViewMode(id, ViewMode.GRID)
        val current = store.state.value.let { it.settingsFor(it.tab(id)!!) }
        store.setTabSettings(id, current.copy(sortKey = SortKey.MODIFIED, ascending = false))
        assertEquals(ViewMode.GRID, store.mode(id))
        assertEquals(SortKey.MODIFIED, store.state.value.tab(id)!!.overrides.sortKey)
        // Back to the defaults keeps the mode too.
        store.setTabSettings(id, ViewSettings())
        assertEquals(ViewMode.GRID, store.mode(id))
        // Global default changes never touch it.
        store.setDefaults(ViewSettings(utc = true))
        assertEquals(ViewMode.GRID, store.mode(id))
    }

    @Test fun aGridAloneOverridesTheDefaults() {
        assertEquals(false, ViewOverrides(viewMode = ViewMode.GRID).isEmpty)
        assertEquals(true, ViewOverrides(viewMode = ViewMode.LIST).isEmpty)
        assertEquals(true, ViewOverrides().isEmpty)
    }

    @Test fun resetOverridesReturnsToList() = withStore { store ->
        val id = store.openTab(a)
        store.setViewMode(id, ViewMode.GRID)
        store.setTabSettings(id, ViewSettings(sortKey = SortKey.SIZE))
        store.resetOverrides(id)
        assertEquals(ViewMode.LIST, store.mode(id))
        assertEquals(ViewOverrides(), store.state.value.tab(id)!!.overrides)
    }
}
