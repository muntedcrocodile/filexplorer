// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui.grid

import kotlin.math.max
import kotlin.math.min

/** Where the grid placed its item [index] (headers included), in px. */
data class TileBounds(val index: Int, val left: Int, val top: Int, val width: Int, val height: Int)

/** Pure maths for grid drag-extend selection and edge autoscroll (spec #15, GV-3). */
object GridSelection {
    /** Contiguous entry-index range covered by a drag from [anchor] to [current], in either direction. */
    fun dragRange(anchor: Int, current: Int): IntRange = min(anchor, current)..max(anchor, current)

    /**
     * Selection while dragging: [base] (the selection when the drag started, anchor included)
     * plus every entry in [dragRange]. Recomputed from [base] on every move, so moving back
     * towards the anchor deselects again.
     */
    fun <K> dragSelection(base: Set<K>, anchor: Int, current: Int, keyAt: (Int) -> K): Set<K> {
        val range = dragRange(anchor, current)
        val out = LinkedHashSet<K>(base.size + range.last - range.first + 1)
        out.addAll(base)
        for (i in range) out.add(keyAt(i))
        return out
    }

    /**
     * Entry index of the item containing ([x], [y]), or null for gaps, headers and empty space.
     * Header items precede entries, so entry index = item index - ([itemCount] - [entryCount]).
     */
    fun entryAt(x: Float, y: Float, itemCount: Int, entryCount: Int, visible: Sequence<TileBounds>): Int? {
        val headers = itemCount - entryCount
        val hit = visible.firstOrNull {
            it.index >= headers && x >= it.left && x < it.left + it.width && y >= it.top && y < it.top + it.height
        }
        return hit?.let { it.index - headers }
    }

    /** [pointerY] moved to the nearest pixel row inside a viewport of [viewportHeight] px. */
    fun clampToViewport(pointerY: Float, viewportHeight: Float): Float =
        pointerY.coerceIn(0f, max(0f, viewportHeight - 1f))

    /**
     * Autoscroll velocity in px per second for a pointer at [pointerY] in a viewport of
     * [viewportHeight] px: 0 outside the [edge] zones, rising linearly to [maxSpeed] at (and past)
     * the edge; negative scrolls up, positive scrolls down. Non-decreasing in [pointerY].
     */
    fun autoscrollSpeed(pointerY: Float, viewportHeight: Float, edge: Float, maxSpeed: Float): Float {
        if (viewportHeight <= 0f || edge <= 0f || maxSpeed <= 0f) return 0f
        val zone = min(edge, viewportHeight / 2f)
        return when {
            pointerY < zone -> -maxSpeed * ((zone - pointerY) / zone).coerceIn(0f, 1f)
            pointerY > viewportHeight - zone -> maxSpeed * ((pointerY - (viewportHeight - zone)) / zone).coerceIn(0f, 1f)
            else -> 0f
        }
    }
}
