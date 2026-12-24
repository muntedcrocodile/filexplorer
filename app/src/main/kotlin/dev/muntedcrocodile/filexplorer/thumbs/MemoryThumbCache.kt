// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import android.graphics.Bitmap

/** In-memory LRU of decoded thumbnails, bounded by bitmap bytes rather than entry count. */
class MemoryThumbCache(val maxBytes: Long, private val sizeOf: (Bitmap) -> Int) {
    private val values = HashMap<ThumbKey, Bitmap>()
    /** Key -> byte size, in access order (eldest first). */
    private val order = LinkedHashMap<ThumbKey, Int>(64, 0.75f, true)
    private var used = 0L

    @Synchronized fun get(key: ThumbKey): Bitmap? {
        order[key] ?: return null
        return values[key]
    }

    /** Like [get] without refreshing recency. */
    @Synchronized fun peek(key: ThumbKey): Bitmap? = values[key]

    @Synchronized fun put(key: ThumbKey, bitmap: Bitmap) {
        val size = sizeOf(bitmap).coerceAtLeast(1)
        remove(key)
        if (size > maxBytes) return
        values[key] = bitmap
        order[key] = size
        used += size
        trim()
    }

    @Synchronized fun remove(key: ThumbKey) {
        val size = order.remove(key) ?: return
        values.remove(key)
        used -= size
    }

    @Synchronized fun removeScope(scope: String) {
        order.keys.filter { it.scope == scope }.forEach(::remove)
    }

    @Synchronized fun clear() { values.clear(); order.clear(); used = 0 }

    @Synchronized fun usedBytes(): Long = used

    /** Keys, least recently used first. */
    @Synchronized fun keys(): List<ThumbKey> = order.keys.toList()

    private fun trim() {
        val it = order.entries.iterator()
        while (used > maxBytes && it.hasNext()) {
            val eldest = it.next()
            it.remove()
            values.remove(eldest.key)
            used -= eldest.value
        }
    }

    companion object {
        /** Hard ceiling on the memory cache, whatever the heap. */
        const val CAP_BYTES = 48L * 1024 * 1024

        /** min(maxMemory / 8, 48 MiB). */
        fun budget(maxMemory: Long): Long = minOf(maxMemory / 8, CAP_BYTES)
    }
}
