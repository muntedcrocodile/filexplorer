// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

/**
 * Whether user jobs need a remote connection. While a connection is under pressure no thumbnail
 * fetch starts on it and in-flight fetches on it are abandoned, so thumbnails never delay,
 * block or reorder user jobs (ADR-0020).
 */
interface JobPressure {
    /** Emits true while a user job that touches [connectionId] is queued or running. */
    fun pressure(connectionId: String): Flow<Boolean>
}

/**
 * [JobPressure] from the job queue's snapshots (`JobManager.jobs`). [connectionsOf] names the
 * remote connections a job touches; null means unknown and counts as touching every connection
 * (never starve a job). The default is unknown: any queued or running job pauses all remote
 * thumbnails. To pause only the connections a job uses, pass
 * `connectionsOf = JobConnections.fromBindings { it.remoteBindings }`.
 */
class SnapshotJobPressure(
    private val jobs: StateFlow<List<JobSnapshot>>,
    private val connectionsOf: (JobSnapshot) -> Set<String>? = { null },
) : JobPressure {

    fun isPressured(connectionId: String, snapshots: List<JobSnapshot> = jobs.value): Boolean =
        snapshots.any { it.status in ACTIVE && !it.outOfTime && (connectionsOf(it)?.contains(connectionId) ?: true) }

    override fun pressure(connectionId: String): Flow<Boolean> =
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

/** Remote connection ids named anywhere in a job spec (Location JSON `{"k":"remote","conn":…}`, nested too). */
object JobConnections {
    private const val MAX_DEPTH = 32

    /** A [SnapshotJobPressure.connectionsOf] from a job's remote bindings (`JobSnapshot.remoteBindings`). */
    fun fromBindings(bindings: (JobSnapshot) -> List<Location.Remote>): (JobSnapshot) -> Set<String>? =
        { job -> bindings(job).mapTo(HashSet()) { it.connectionId } }

    fun inSpec(spec: JSONObject): Set<String> = HashSet<String>().also { collect(spec, it, 0) }

    private fun collect(value: Any?, into: MutableSet<String>, depth: Int) {
        if (depth > MAX_DEPTH) return
        when (value) {
            is JSONObject -> {
                if (value.optString("k") == "remote") value.optString("conn").takeIf { it.isNotEmpty() }?.let(into::add)
                for (key in value.keys()) collect(value.opt(key), into, depth + 1)
            }
            is JSONArray -> for (i in 0 until value.length()) collect(value.opt(i), into, depth + 1)
        }
    }
}
