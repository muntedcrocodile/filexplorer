// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import android.content.Context
import dev.muntedcrocodile.filexplorer.thumbs.remote.RemoteThumbnails
import dev.muntedcrocodile.filexplorer.thumbs.sources.AndroidThumbDecoders
import dev.muntedcrocodile.filexplorer.thumbs.sources.DocumentThumbnailSource
import dev.muntedcrocodile.filexplorer.thumbs.sources.LocalThumbnailSource
import dev.muntedcrocodile.filexplorer.thumbs.sources.ResolverDocumentAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * App start-up wiring for the thumbnail pipeline. Call once from
 * `Application.onCreate` after `Remote.register` and `JobManager.start`. Construction does no
 * blocking I/O (the disk cache indexes lazily off the main thread); the invalidation watcher
 * and staging purge run on IO.
 */
object ThumbnailStartup {
    private var started = false

    /** Idempotent. Remote auth refusals are not forgotten on Refresh (ADR-0020). */
    @Synchronized fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        val decoders = AndroidThumbDecoders(app)
        val remote = RemoteThumbnails(app)
        val pipeline = Thumbnails.init(app, ThumbLoaders(
            local = LocalThumbnailSource(decoders)::load,
            document = DocumentThumbnailSource(ResolverDocumentAccess(app.contentResolver), decoders)::load,
            remote = remote.source::load,
            onRefresh = remote::refresh,
        ))
        remote.startInvalidation(pipeline, CoroutineScope(SupervisorJob() + Dispatchers.IO))
    }
}
