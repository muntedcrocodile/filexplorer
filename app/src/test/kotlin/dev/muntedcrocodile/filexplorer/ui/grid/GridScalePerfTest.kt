// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui.grid

import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.thumbs.stableKey
import dev.muntedcrocodile.filexplorer.ui.effectiveSelection
import dev.muntedcrocodile.filexplorer.workspace.SortKey
import dev.muntedcrocodile.filexplorer.workspace.Sorting
import dev.muntedcrocodile.filexplorer.workspace.ViewSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Costs of the per-listing, per-frame and per-gesture paths at 10k and 50k entries (report only). */
class GridScalePerfTest {
    private val sizes = listOf(10_000, 50_000)
    private val settings = ViewSettings()

    @Test fun listingAndSelectionCosts() {
        for (n in sizes) {
            val entries = syntheticListing(n)
            for (key in listOf(SortKey.NAME, SortKey.SIZE, SortKey.MODIFIED, SortKey.EXTENSION)) {
                PerfProbe.measure("sort $key n=$n") { Sorting.sort(entries, settings.copy(sortKey = key)) }
            }
            val sorted = Sorting.sort(entries, settings)
            assertEquals(n, sorted.size)
            val one = setOf(sorted[n / 2].location)
            val all: Set<Location> = sorted.mapTo(mutableSetOf()) { it.location }
            val most = all - sorted.subList(105, 115).map { it.location }.toSet()
            PerfProbe.measure("effectiveSelection, 1 selected n=$n") { effectiveSelection(sorted, one) }
            PerfProbe.measure("effectiveSelection, all selected n=$n") { effectiveSelection(sorted, all) }
            PerfProbe.measure("selection set rebuild, all selected n=$n") { sorted.mapTo(mutableSetOf()) { it.location } }
            PerfProbe.measure("selection equality, equal copies n=$n") { all == all.toMutableSet() }
            PerfProbe.measure("toggle one with all selected n=$n") { all - sorted[5].location }
            PerfProbe.measure("drag step over 40, all selected n=$n") { GridSelection.dragSelection(all, 100, 140) { sorted[it].location } }
            PerfProbe.measure("drag step over 40, all but 10 selected n=$n") { GridSelection.dragSelection(most, 100, 140) { sorted[it].location } }
            PerfProbe.measure("drag step over n/2, 1 selected n=$n") { GridSelection.dragSelection(one, 0, n / 2) { sorted[it].location } }
            PerfProbe.measure("before: drag step copying the selection, all n=$n") {
                LinkedHashSet<Location>(all.size + 41).apply { addAll(all); for (i in 100..140) add(sorted[i].location) }
            }
        }
    }

    @Test fun perTileCosts() {
        val sorted = Sorting.sort(syntheticListing(10_000), settings)
        val window = sorted.subList(4_000, 4_000 + LAZY_WINDOW)
        PerfProbe.measure("before: item keys as JSON, one $LAZY_WINDOW-key lazy window", runs = 25, warmup = 40) {
            window.map { it.location.toJson().toString() }
        }
        PerfProbe.measure("caption meta line, per tile", per = window.size, runs = 25, warmup = 40) { window.map { metaLine(it, settings) } }
        var calls = 0
        PerfProbe.measure("before: caption search without layout, per tile", per = window.size, runs = 25, warmup = 40) {
            calls = 0
            window.map { e -> NameTruncation.truncate(e.name, e.isDirectory) { calls++; it.length <= 26 } }
        }
        PerfProbe.note("text layouts per new tile, plain search: %.2f".format(calls / window.size.toDouble()))
        val direct = PerfProbe.measure("item keys now, one $LAZY_WINDOW-key lazy window", runs = 25, warmup = 40) {
            window.map { stableKey(it.location) }
        }
        assertTrue("local keys copy no strings: ${direct.bytes} bytes", direct.bytes < 20_000)
        PerfProbe.measure("captions now, first time, per tile", per = window.size, runs = 25, warmup = 40) {
            calls = 0
            val fitter = CaptionFitter(2, { 13 }) { text, _ -> calls++; text.length <= 26 }
            window.map { e -> fitter.caption(e.name, e.isDirectory) }
        }
        PerfProbe.note("text layouts per new tile now: %.2f".format(calls / window.size.toDouble()))
        assertTrue("$calls layouts", calls <= 3 * window.size)
        val memory = ScrollMemory()
        PerfProbe.measure("ScrollMemory put+get", per = 1000) {
            repeat(1000) { memory.put("t", sorted[it].location, it, 0); memory.get("t", sorted[it].location) }
        }
    }

    private companion object {
        /** Compose foundation 1.12 LazyGrid: a 90-item sliding window with 200 extra items each side. */
        const val LAZY_WINDOW = 490
    }
}
