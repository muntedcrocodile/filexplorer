// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import android.graphics.Bitmap

/** In-memory LRU of decoded thumbnails, bounded by bitmap bytes rather than entry count. */
class MemoryThumbCache(val maxBytes: Long, private val sizeOf: (Bitmap) -> Int) {
    private class Kept(val bitmap: Bitmap, val size: Int)

    /** Least recently used first. Not in access order, because [peek] must not count as a use. */
    private val kept = LinkedHashMap<ThumbKey, Kept>()
    private var used = 0L

    @Synchronized fun get(key: ThumbKey): Bitmap? {
        val found = kept.remove(key) ?: return null
        kept[key] = found
        return found.bitmap
    }

    /** Like [get] without refreshing recency. */
    @Synchronized fun peek(key: ThumbKey): Bitmap? = kept[key]?.bitmap

    @Synchronized fun put(key: ThumbKey, bitmap: Bitmap) {
        val size = sizeOf(bitmap).coerceAtLeast(1)
        remove(key)
        if (size > maxBytes) return
        kept[key] = Kept(bitmap, size)
        used += size
        while (used > maxBytes) remove(kept.keys.first())
    }

    @Synchronized fun remove(key: ThumbKey) {
        used -= kept.remove(key)?.size ?: 0
    }

    @Synchronized fun removeScope(scope: String) {
        kept.keys.filter { it.scope == scope }.forEach(::remove)
    }

    @Synchronized fun clear() { kept.clear(); used = 0 }

    @Synchronized fun usedBytes(): Long = used

    /** Keys, least recently used first. */
    @Synchronized fun keys(): List<ThumbKey> = kept.keys.toList()

    companion object {
        /** Hard ceiling on the memory cache, whatever the heap. */
        const val CAP_BYTES = 48L * 1024 * 1024

        /** min(maxMemory / 8, 48 MiB). */
        fun budget(maxMemory: Long): Long = minOf(maxMemory / 8, CAP_BYTES)
    }
}
