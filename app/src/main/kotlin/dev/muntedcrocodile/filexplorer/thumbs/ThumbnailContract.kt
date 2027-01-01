// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import android.graphics.Bitmap
import dev.muntedcrocodile.filexplorer.fs.Location

/*
 * Shared contract for the thumbnail pipeline (ADR-0020). The core owns caching, dedupe,
 * scheduling and cancellation; [thumbPlan] decides and the sources decode.
 * The UI only renders [ThumbState].
 */

/** What a tile or list row shows for one entry. */
sealed interface ThumbState {
    /** A load is queued or running. */
    data object Loading : ThumbState

    /** Decoded thumbnail, already sized for the request (never full resolution). */
    data class Ready(val bitmap: Bitmap) : ThumbState

    /** No preview by policy or type (folder, symlink, over the remote cap, unsupported); not an error. */
    data class Icon(val reason: String) : ThumbState, ThumbPlan

    /** A load was attempted and failed; shown as the type icon marked "!", retried only on Refresh. */
    data class Failed(val reason: String) : ThumbState
}

/**
 * Cache identity. A changed [size] or [modified] (or [version], e.g. a WebDAV etag) misses the cache.
 * [scope] groups entries for bulk invalidation: the remote connection id for remote locations,
 * [SCOPE_LOCAL] or [SCOPE_DOCUMENT] otherwise.
 */
data class ThumbKey(
    val scope: String,
    /** Canonical location identity (stable string form of the entry's location). */
    val identity: String,
    val size: Long?,
    val modified: Long?,
    val version: String?,
    /** Requested edge in pixels (grid tile or list-row slot). */
    val px: Int,
) {
    companion object {
        const val SCOPE_LOCAL = "local"
        const val SCOPE_DOCUMENT = "document"
    }
}

/**
 * Produces thumbnails for some location kinds. Implementations never write, never prompt
 * (credentials, host keys, consent), open only regular files, and bound every read.
 */
interface ThumbnailSource {
    fun owns(location: Location): Boolean

    /**
     * Decodes a thumbnail whose shorter edge is at least the requested px (callers crop to fill) and whose
     * longer edge is bounded. Cooperatively cancellable. Returns null for "no preview after all"
     * (becomes [ThumbState.Icon]); throws for failure (becomes [ThumbState.Failed]).
     */
    suspend fun load(load: ThumbLoad): Bitmap?
}
