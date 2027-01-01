// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import android.content.Context
import dev.muntedcrocodile.filexplorer.jobs.JobManager
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.thumbs.ThumbnailPipeline
import dev.muntedcrocodile.filexplorer.thumbs.Thumbnails
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File

/** The remote thumbnail parts, wired. Create after `Remote.register` and `JobManager.start`. */
class RemoteThumbnails(private val app: Context) {
    private val store = Remote.store
    private val sessions = PoolThumbSessions.create(store)
    private val borrower = PoolIdleSessionBorrower(sessions)
    private val temp = PrivateTempFiles.under(app.cacheDir)
    private val scopes = RemoteThumbScopes.under(app.cacheDir)

    val source = RemoteThumbnailSource(
        RemoteThumbFetcher(borrower, JobPressure(JobManager.jobs), AndroidRemoteDecoders(app), temp), scopes, store::matches,
    )

    /** The user pressed Refresh. */
    fun refresh() = borrower.refresh()

    /**
     * Starts the endpoint-change wipe of [pipeline]: reconciles the disk cache against the saved connections first (deletes
     * and re-points the process missed), then follows changes; settings changes that need new
     * sessions stop in-flight reads. Also removes staging files a killed process left behind.
     * Everything runs off the main thread.
     */
    fun startInvalidation(pipeline: ThumbnailPipeline, scope: CoroutineScope): Job {
        scope.launch(Dispatchers.IO) { temp.purge() }
        val disk = RemoteThumbDiskScopes(File(app.cacheDir, Thumbnails.DIR), pipeline::clearScope)
        return RemoteThumbInvalidation(
            connections = store.connections,
            scopes = scopes,
            wipe = { id ->
                borrower.interrupt(id)
                sessions.invalidate(id)
                borrower.forget(id)
                disk.wipe(id)
            },
            wipeAll = disk::wipeAll,
            reconnect = borrower::reconnect,
        ).start(scope)
    }
}
