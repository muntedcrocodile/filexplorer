// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * Whether user jobs need a remote connection. While a connection is under pressure no thumbnail
 * fetch starts on it and in-flight fetches on it are abandoned, so thumbnails never delay,
 * block or reorder user jobs (ADR-0020). Only jobs bound to that connection count.
 */
class JobPressure(private val jobs: StateFlow<List<JobSnapshot>>) {
    fun isPressured(connectionId: String, snapshots: List<JobSnapshot> = jobs.value): Boolean =
        snapshots.any { it.status in ACTIVE && !it.outOfTime && it.remoteBindings.any { end -> end.connectionId == connectionId } }

    /** Emits true while a user job that touches [connectionId] is queued or running. */
    fun pressure(connectionId: String): Flow<Boolean> =
        jobs.map { isPressured(connectionId, it) }.distinctUntilChanged()

    companion object {
        /**
         * Queued or running. Paused jobs hold nothing; a job waiting on a conflict question waits
         * for the user, and pressure returns (cancelling fetches) the moment it runs again.
         * A cancelled job that ran out of time doesn't count: it has no connection and may never end.
         */
        val ACTIVE = setOf(JobStatus.QUEUED, JobStatus.RUNNING)
    }
}
