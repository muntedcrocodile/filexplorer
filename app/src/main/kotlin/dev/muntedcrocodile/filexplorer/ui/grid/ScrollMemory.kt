// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui.grid

import dev.muntedcrocodile.filexplorer.fs.Location

/**
 * Scroll offsets per tab and location (first visible item index, pixel offset), most recent
 * [limit] locations per tab. Holds plain numbers only, never a lazy state that would retain a
 * disposed pane or its entries. Used for the grid alongside AppState's list positions.
 */
class ScrollMemory(private val limit: Int = 50) {
    private val positions = mutableMapOf<String, LinkedHashMap<Location, Pair<Int, Int>>>()

    @Synchronized fun get(tabId: String, location: Location): Pair<Int, Int>? = positions[tabId]?.get(location)

    @Synchronized fun put(tabId: String, location: Location, index: Int, offset: Int) {
        val tab = positions.getOrPut(tabId) { linkedMapOf() }
        tab.remove(location)
        tab[location] = index to offset
        if (tab.size > limit) tab.remove(tab.keys.first())
    }

    @Synchronized fun forget(tabId: String) { positions.remove(tabId) }
}
