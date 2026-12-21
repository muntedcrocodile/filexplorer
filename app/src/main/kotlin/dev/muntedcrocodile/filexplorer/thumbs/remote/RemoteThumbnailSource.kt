// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import android.graphics.Bitmap
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.thumbs.SourcePlan
import dev.muntedcrocodile.filexplorer.thumbs.ThumbKey
import dev.muntedcrocodile.filexplorer.thumbs.ThumbnailSource

/**
 * GV-4 remote thumbnails (SFTP, SMB, WebDAV). Phase 2 supplies the session-pool borrower,
 * D-1 identity and `JobManager.jobs`-based pressure; everything Android sits behind [fetcher]'s seams.
 */
class RemoteThumbnailSource(
    private val fetcher: RemoteThumbFetcher<Bitmap>,
    /** Content version for the cache key, e.g. a WebDAV etag. TODO(phase 2): Entry carries no etag yet. */
    private val versionOf: (Entry) -> String? = { null },
) : ThumbnailSource {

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

    override suspend fun load(entry: Entry, px: Int): Bitmap? = fetcher.fetch(entry, px)

    companion object {
        /** Connection id + path. TODO(phase 2, after TD-6 #13): add `Location.Remote.fingerprint` so a changed endpoint never hits old thumbnails. */
        fun identity(remote: Location.Remote) = "remote\u0000${remote.connectionId}\u0000${remote.path}"
    }
}
