// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import android.graphics.Bitmap
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.thumbs.NoThumbnailYet
import dev.muntedcrocodile.filexplorer.thumbs.RefreshableThumbnailSource
import dev.muntedcrocodile.filexplorer.thumbs.SelfLimitingThumbnailSource
import dev.muntedcrocodile.filexplorer.thumbs.SourcePlan
import dev.muntedcrocodile.filexplorer.thumbs.ThumbKey

/**
 * GV-4 remote thumbnails (SFTP, SMB, WebDAV). Android and session pieces sit behind [fetcher]'s
 * seams. Self-limiting: a fetch waiting for its connection, for a user job or for a stalled
 * server must not hold one of the core's shared load permits, or local thumbnails would stall too.
 */
class RemoteThumbnailSource(
    private val fetcher: RemoteThumbFetcher<Bitmap>,
    /** Content version for the cache key: the server's etag when it reports one (WebDAV). */
    private val versionOf: (Entry) -> String? = { it.etag },
    /** Durable note of cached scopes for the D-1 wipe at start; written before a fetch can cache. */
    private val scopes: RemoteThumbScopes? = null,
    /** D-1: the location's fingerprint is the saved connection's current one. */
    private val matches: (Location.Remote) -> Boolean = { true },
    private val refresh: () -> Unit = {},
) : SelfLimitingThumbnailSource, RefreshableThumbnailSource {

    override fun onRefresh() = refresh()

    override fun plan(entry: Entry): SourcePlan = fetcher.policy.plan(entry)

    override fun keyOf(entry: Entry, px: Int): ThumbKey {
        val remote = entry.location as? Location.Remote
            ?: throw IllegalArgumentException("Not a remote location")
        return ThumbKey(
            scope = remote.connectionId,
            identity = identity(remote),
            size = entry.size,
            modified = entry.modified,
            version = versionOf(entry),
            px = px,
        )
    }

    override suspend fun load(entry: Entry, px: Int): Bitmap? {
        // Only a tile for the current endpoint can be cached, so only that identity is recorded.
        val remote = entry.location as? Location.Remote
        if (scopes != null && remote != null && plan(entry) == SourcePlan.Try && matches(remote)) scopes.record(remote)
        var noSession = false
        val bitmap = fetcher.fetch(entry, px) { noSession = true }
        // Not "no preview" for good: the user may sign in or fix the credentials, then Refresh.
        if (bitmap == null && noSession) throw NoThumbnailYet()
        return bitmap
    }

    companion object {
        /**
         * Connection id, endpoint fingerprint (D-1) and path. A changed endpoint never hits the
         * old endpoint's thumbnails, even before [RemoteThumbInvalidation] wipes them. The label is
         * display-only and not part of it.
         */
        fun identity(remote: Location.Remote) =
            "remote\u0000${remote.connectionId}\u0000${remote.fingerprint.orEmpty()}\u0000${remote.path}"
    }
}
