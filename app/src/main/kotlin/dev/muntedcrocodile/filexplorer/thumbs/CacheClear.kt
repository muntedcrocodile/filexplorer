// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Bytes shown by View's "Editor & cache" section. */
data class CacheUsage(val staging: Long, val thumbnails: Long)

/**
 * View's Clear cache: one button clears both the staging copies made for other apps and the
 * thumbnail caches, then reports what is left. The callbacks block, so they always run on the IO
 * dispatcher, never the caller's. The thumbnail clear runs even when the staging clear fails.
 */
object CacheClear {
    suspend fun run(
        clear: Boolean,
        clearStaging: () -> Unit,
        stagingSize: () -> Long,
        clearThumbnails: () -> Unit = Thumbnails::clearAll,
        thumbnailBytes: () -> Long = Thumbnails::usedBytes,
    ): CacheUsage = withContext(Dispatchers.IO) {
        if (clear) {
            try { clearStaging() } finally { clearThumbnails() }
        }
        CacheUsage(stagingSize(), thumbnailBytes())
    }
}
