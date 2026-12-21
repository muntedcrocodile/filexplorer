// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import android.graphics.Bitmap
import dev.muntedcrocodile.filexplorer.fs.Entry

/*
 * Shared contract for the GV thumbnail pipeline (spec #15). The core (GV-1) owns caching,
 * dedupe, scheduling and cancellation; sources (GV-2 local/SAF, GV-4 remote) only decide and
 * decode. The UI (GV-3/GV-5) only renders [ThumbState]. Change this file only through the lead.
 */

/** What a tile or list row shows for one entry. */
sealed interface ThumbState {
    /** A load is queued or running. */
    data object Loading : ThumbState

    /** Decoded thumbnail, already sized for the request (never full resolution). */
    data class Ready(val bitmap: Bitmap) : ThumbState

    /** No preview by policy or type (folder, symlink, over the remote cap, unsupported); not an error. */
    data class Icon(val reason: String) : ThumbState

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

/** A source's cheap, synchronous decision for one entry. */
sealed interface SourcePlan {
    /** Not this source's location kind or type; the core asks the next source. */
    data object NotMine : SourcePlan

    /** This source owns the entry but will not try (reason is shown to TalkBack and in details). */
    data class Skip(val reason: String) : SourcePlan

    /** Worth loading. */
    data object Try : SourcePlan
}

/**
 * Produces thumbnails for some location kinds. Implementations never write, never prompt
 * (credentials, host keys, consent), open only regular files, and bound every read.
 */
interface ThumbnailSource {
    /** Must not do I/O. */
    fun plan(entry: Entry): SourcePlan

    /** Cache scope and identity for [entry]; the core adds size/mtime/px. */
    fun keyOf(entry: Entry, px: Int): ThumbKey

    /**
     * Decodes a thumbnail whose shorter edge is at least [px] (callers crop to fill) and whose
     * longer edge is bounded. Cooperatively cancellable. Returns null for "no preview after all"
     * (becomes [ThumbState.Icon]); throws for failure (becomes [ThumbState.Failed]).
     */
    suspend fun load(entry: Entry, px: Int): Bitmap?
}
