// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

/** Bytes shown by View's "Editor & cache" section. */
data class CacheUsage(val staging: Long, val thumbnails: Long)

/**
 * View's Clear cache: one button clears both the staging copies made for other apps and the
 * thumbnail caches, then reports what is left. Blocking I/O; call on IO. The thumbnail clear runs
 * even when the staging clear fails.
 */
object CacheClear {
    fun run(
        clear: Boolean,
        clearStaging: () -> Unit,
        stagingSize: () -> Long,
        clearThumbnails: () -> Unit = Thumbnails::clearAll,
        thumbnailBytes: () -> Long = Thumbnails::usedBytes,
    ): CacheUsage {
        if (clear) {
            try { clearStaging() } finally { clearThumbnails() }
        }
        return CacheUsage(stagingSize(), thumbnailBytes())
    }
}
