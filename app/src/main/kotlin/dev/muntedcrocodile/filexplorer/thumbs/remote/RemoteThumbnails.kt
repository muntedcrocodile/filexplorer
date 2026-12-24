// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import android.content.Context
import dev.muntedcrocodile.filexplorer.jobs.JobManager
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.thumbs.ThumbnailSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Assembles the remote thumbnail source. Call after `Remote.register`, `JobManager.start` and
 * `Thumbnails.init`; the caller registers the source and starts invalidation:
 *
 * ```
 * val remote = RemoteThumbnails.create(context)
 * Thumbnails.register(remote.source)
 * remote.startInvalidation(appScope)
 * ```
 */
class RemoteThumbnails private constructor(
    val source: ThumbnailSource,
    private val invalidation: RemoteThumbInvalidation,
    private val temp: PrivateTempFiles,
) {
    /**
     * Starts the D-1 wipe: reconciles the disk cache against the saved connections first (deletes
     * and re-points the process missed), then follows changes; settings changes that need new
     * sessions stop in-flight reads. Also removes staging files a killed process left behind.
     * Everything runs off the main thread.
     */
    fun startInvalidation(scope: CoroutineScope): Job {
        scope.launch(Dispatchers.IO) { temp.purge() }
        return invalidation.start(scope)
    }

    companion object {
        /**
         * [connectionsOf] names the remote connections a job touches; the default (unknown) lets any
         * queued or running job pause all remote thumbnails. After TD-9:
         * `connectionsOf = JobConnections.fromBindings { it.remoteBindings }`.
         */
        fun create(
            context: Context,
            connectionsOf: (JobSnapshot) -> Set<String>? = { null },
        ): RemoteThumbnails {
            val app = context.applicationContext
            val store = Remote.store
            val sessions = PoolThumbSessions.create(store)
            val borrower = PoolIdleSessionBorrower(sessions)
            val temp = PrivateTempFiles.under(app.cacheDir)
            val fetcher = RemoteThumbFetcher(
                policy = RemoteThumbPolicy(),
                borrower = borrower,
                limiter = RemoteThumbLimiter(),
                pressure = SnapshotJobPressure(JobManager.jobs, connectionsOf),
                decoders = AndroidRemoteDecoders(app),
                temp = temp,
            )
            val scopes = RemoteThumbScopes.under(app.cacheDir)
            val disk = RemoteThumbDiskScopes.under(app.cacheDir)
            val invalidation = RemoteThumbInvalidation(
                connections = store.connections,
                scopes = scopes,
                wipe = { id ->
                    sessions.invalidate(id)
                    borrower.interrupt(id)
                    borrower.forget(id)
                    disk.wipe(id)
                },
                wipeAll = disk::wipeAll,
                reconnect = { id ->
                    sessions.invalidate(id)
                    borrower.interrupt(id)
                },
            )
            return RemoteThumbnails(RemoteThumbnailSource(fetcher, scopes = scopes, matches = store::matches), invalidation, temp)
        }
    }
}
