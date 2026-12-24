// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import android.content.Context
import dev.muntedcrocodile.filexplorer.thumbs.remote.JobConnections
import dev.muntedcrocodile.filexplorer.thumbs.remote.RemoteThumbnails
import dev.muntedcrocodile.filexplorer.thumbs.sources.ThumbnailSources
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * App start-up wiring for the thumbnail pipeline (spec #15, GV-5). Call once from
 * `Application.onCreate` after `Remote.register` and `JobManager.start`. Construction does no
 * blocking I/O (the disk cache indexes lazily off the main thread); the D-1 invalidation watcher
 * and staging purge run on IO.
 */
object ThumbnailStartup {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var started = false

    /** Idempotent. Remote auth refusals are not forgotten on Refresh (PM ruling on #18). */
    @Synchronized fun start(context: Context) {
        if (started) return
        started = true
        Thumbnails.init(context)
        Thumbnails.register(ThumbnailSources.local(context))
        Thumbnails.register(ThumbnailSources.document(context))
        val created = RemoteThumbnails.create(context, connectionsOf = JobConnections.fromBindings { it.remoteBindings })
        Thumbnails.register(created.source)
        created.startInvalidation(scope)
    }
}
