// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import android.graphics.Bitmap
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.thumbs.RefreshableThumbnailSource
import dev.muntedcrocodile.filexplorer.thumbs.SelfLimitingThumbnailSource
import dev.muntedcrocodile.filexplorer.thumbs.ThumbLoad

/**
 * Thumbnails for [Location.Remote] files (SFTP, SMB, WebDAV). Self-limiting: a fetch waiting for its connection,
 * for a user job or for a stalled server must not hold one of the core's shared load permits, or local thumbnails
 * would stall too.
 */
class RemoteThumbnailSource(
    private val fetcher: RemoteThumbFetcher<Bitmap>,
    /** Durable note of cached scopes for the endpoint-change wipe at start; written before a fetch can cache. */
    private val scopes: RemoteThumbScopes,
    /** The location's fingerprint is the saved connection's current one. */
    private val matches: (Location.Remote) -> Boolean,
    private val refresh: () -> Unit = {},
) : SelfLimitingThumbnailSource, RefreshableThumbnailSource {
    override fun onRefresh() = refresh()

    override fun owns(location: Location) = location is Location.Remote

    override suspend fun load(load: ThumbLoad): Bitmap? {
        // Only a tile for the current endpoint can be cached, so only that identity is recorded.
        val remote = load.location as Location.Remote
        if (matches(remote)) scopes.record(remote)
        return fetcher.fetch(load)
    }
}
