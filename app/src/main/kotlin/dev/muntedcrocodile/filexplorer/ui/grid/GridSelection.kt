// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui.grid

import kotlin.math.max
import kotlin.math.min

/** Pure maths for grid drag-extend selection and edge autoscroll (spec #15, GV-3). */
object GridSelection {
    /** Contiguous entry-index range covered by a drag from [anchor] to [current], in either direction. */
    fun dragRange(anchor: Int, current: Int): IntRange = min(anchor, current)..max(anchor, current)

    /**
     * Selection while dragging: [base] (the selection when the drag started, anchor included)
     * plus every entry in [dragRange]. Recomputed from [base] on every move, so moving back
     * towards the anchor deselects again. Costs the length of the range, not the size of [base]:
     * the result reads through to [base], which must not change afterwards, and is [base] itself
     * when the range adds nothing.
     */
    fun <K> dragSelection(base: Set<K>, anchor: Int, current: Int, keyAt: (Int) -> K): Set<K> {
        val added = LinkedHashSet<K>()
        for (i in dragRange(anchor, current)) keyAt(i).let { if (it !in base) added.add(it) }
        return if (added.isEmpty()) base else ExtendedSet(base, added)
    }

    /** [base] and the disjoint [added], in that order, without copying either. */
    private class ExtendedSet<K>(private val base: Set<K>, private val added: Set<K>) : AbstractSet<K>() {
        override val size get() = base.size + added.size
        override fun contains(element: K) = element in added || element in base
        override fun iterator(): Iterator<K> = (base.asSequence() + added.asSequence()).iterator()
    }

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
