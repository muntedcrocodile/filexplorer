// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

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
 * block or reorder user jobs (spec #15, story 20).
 */
interface JobPressure {
    /** Emits true while a user job that touches [connectionId] is queued or running. */
    fun pressure(connectionId: String): Flow<Boolean>
}

/**
 * [JobPressure] from the job queue's snapshots (`JobManager.jobs`). A [JobSnapshot] does not
 * name its locations, so [connectionsOf] supplies them; null means unknown and counts as
 * touching every connection (never starve a job). Until the lead adds a read-only accessor
 * for a job's spec, every active job pressures every connection.
 */
class SnapshotJobPressure(
    private val jobs: StateFlow<List<JobSnapshot>>,
    private val connectionsOf: (JobSnapshot) -> Set<String>? = { null },
) : JobPressure {

    fun isPressured(connectionId: String, snapshots: List<JobSnapshot> = jobs.value): Boolean =
        snapshots.any { it.status in ACTIVE && (connectionsOf(it)?.contains(connectionId) ?: true) }

    override fun pressure(connectionId: String): Flow<Boolean> =
        jobs.map { isPressured(connectionId, it) }.distinctUntilChanged()

    companion object {
        /** Queued, running, or running and waiting on a conflict question. Paused jobs hold nothing. */
        val ACTIVE = setOf(JobStatus.QUEUED, JobStatus.RUNNING, JobStatus.WAITING)
    }
}

/** Remote connection ids named anywhere in a job spec (Location JSON `{"k":"remote","conn":…}`, nested too). */
object JobConnections {
    private const val MAX_DEPTH = 32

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
