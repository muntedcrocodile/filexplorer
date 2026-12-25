// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import android.content.Context
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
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
        wire(
            register = Thumbnails::register,
            local = { ThumbnailSources.local(context) },
            document = { ThumbnailSources.document(context) },
            remote = { connectionsOf ->
                val created = RemoteThumbnails.create(context, connectionsOf)
                Remote(created.source) { created.startInvalidation(scope) }
            },
        )
    }

    internal class Remote(val source: ThumbnailSource, val startInvalidation: () -> Unit)

    /**
     * Registers the sources in priority order (the first whose plan is not NotMine wins), then
     * starts the D-1 watcher. Remote fetches pause only for jobs bound to their own connection.
     */
    internal fun wire(
        register: (ThumbnailSource) -> Unit,
        local: () -> ThumbnailSource,
        document: () -> ThumbnailSource,
        remote: (connectionsOf: (JobSnapshot) -> Set<String>?) -> Remote,
    ) {
        register(local())
        register(document())
        val created = remote(JobConnections.fromBindings { it.remoteBindings })
        register(created.source)
        created.startInvalidation()
    }
}
