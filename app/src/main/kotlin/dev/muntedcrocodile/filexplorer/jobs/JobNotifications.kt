// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import dev.muntedcrocodile.filexplorer.MainActivity
import dev.muntedcrocodile.filexplorer.R
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.ui.Page
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class JobNotice(val title: String, val text: String, val percent: Int? = null)

/** What the notification shade should show for one job list. Null means no notification of that kind. */
internal data class JobNotices(val progress: JobNotice?, val waiting: JobNotice?, val stopped: JobNotice?)

/** [unseen] names the jobs whose stop the user has not had a chance to see, from [JobWatch]. */
internal fun jobNotices(jobs: List<JobSnapshot>, unseen: Set<String> = emptySet()): JobNotices {
    val running = jobs.filter { it.running }
    val active = running + jobs.filter { it.status == JobStatus.QUEUED }
    val progress = active.firstOrNull()?.let { first ->
        val status = if (first.status == JobStatus.RUNNING) "Running" else "Queued"
        val more = when (active.size) {
            1 -> ""
            2 -> " (1 more job)"
            else -> " (${active.size - 1} more jobs)"
        }
        JobNotice("FileXplorer jobs", "$status$more · ${visibleName(first.title)}",
            first.bytesTotal?.takeIf { it > 0 }?.let { (first.bytesDone * 100 / it).toInt() })
    }
    val waiting = jobs.filter { it.question != null }
    val stopped = jobs.filter { it.id in unseen }
    return JobNotices(
        progress,
        notice(waiting, if (waiting.size == 1) "File job needs your choice" else "${waiting.size} file jobs need your choice") {
            "\"${visibleName(it.question!!.existing.name)}\" already exists"
        },
        notice(stopped, if (stopped.size != 1) "${stopped.size} file jobs need attention" else when (stopped[0].status) {
            JobStatus.FAILED -> "File job failed"
            JobStatus.PAUSED -> "File job paused"
            else -> "File job completed with problems"
        }) {
            when (it.status) {
                JobStatus.FAILED -> it.error ?: "Failed"
                JobStatus.PAUSED -> it.current ?: "Paused"
                else -> if (it.results.any { result -> result.outcome == ItemOutcome.FAILED }) "Some items failed"
                    else "Some originals were kept"
            }
        },
    )
}

/** One line for each job, reason first because job titles can be long. */
private fun notice(jobs: List<JobSnapshot>, title: String, reason: (JobSnapshot) -> String): JobNotice? {
    if (jobs.isEmpty()) return null
    val lines = jobs.take(MAX_LINES).map { visibleName("${reason(it)} · ${it.title}") }
    val rest = jobs.size - lines.size
    return JobNotice(title, (lines + listOfNotNull("$rest more".takeIf { rest > 0 })).joinToString("\n"))
}

private const val MAX_LINES = 5

/**
 * Finds jobs that failed, finished with failed items or were paused while the app was not visible.
 * A pause out of sight is normally the system's. One the user made just before leaving counts too,
 * because a job does not record who paused it.
 */
internal data class JobWatch(private val statuses: Map<String, JobStatus> = emptyMap(), val unseen: Set<String> = emptySet()) {
    fun next(jobs: List<JobSnapshot>, visible: Boolean) = JobWatch(
        jobs.associate { it.id to it.status },
        if (visible) emptySet() else jobs.filter {
            it.status in STOPPED && it.question == null && (it.id in unseen || statuses[it.id] != it.status)
        }.map { it.id }.toSet(),
    )

    private companion object {
        val STOPPED = setOf(JobStatus.FAILED, JobStatus.COMPLETED_WITH_ISSUES, JobStatus.PAUSED)
    }
}

/**
 * Calls [onChange] with each job list, the stops in it that nobody has seen, and whether the app is
 * visible. What an earlier process left behind is not news, so the list as loaded is where it starts.
 */
internal fun CoroutineScope.watchStops(
    loaded: Flow<Boolean>, jobs: StateFlow<List<JobSnapshot>>, visible: Flow<Boolean>,
    onChange: (jobs: List<JobSnapshot>, unseen: Set<String>, visible: Boolean) -> Unit,
): Job {
    // Unconfined, so that it is read as soon as it loads: later it could already hold a pause made since.
    val asLoaded = async(Dispatchers.Unconfined) {
        loaded.first { it }
        jobs.value
    }
    return launch {
        var watch = JobWatch().next(asLoaded.await().filterNot { it.pausedOnLoad }, visible = true)
        combine(jobs, visible) { list, seen -> list to seen }.collect { (list, seen) ->
            watch = watch.next(list, seen)
            onChange(list, watch.unseen, seen)
        }
    }
}

/** Notifications that must outlive [JobService], which exists only while a job runs. Main thread. */
internal object JobNotifications {
    const val CHANNEL = "jobs"
    private const val WAITING_ID = 1002
    private const val STOPPED_ID = 1003

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val visibleActivities = MutableStateFlow(0)
    private val shown = mutableMapOf<Int, JobNotice?>()

    fun activityStarted() = visibleActivities.update { it + 1 }
    fun activityStopped() = visibleActivities.update { it - 1 }

    /** Call right after [JobManager.start]: recovered jobs can stop in a process that never shows an activity. */
    fun start(app: Context) {
        scope.watchStops(JobManager.loaded, JobManager.jobs, visibleActivities.map { it > 0 }) { jobs, unseen, visible ->
            val notices = jobNotices(jobs, unseen)
            show(app, WAITING_ID, notices.waiting)
            // An earlier process may have reported a stop that nobody has seen yet. Keep it until then.
            if (notices.stopped != null || visible || STOPPED_ID in shown) show(app, STOPPED_ID, notices.stopped)
        }
    }

    private fun show(app: Context, id: Int, notice: JobNotice?) {
        // The first call also clears what an earlier process left in the shade.
        if (id in shown && shown[id] == notice) return
        val nm = app.getSystemService(NotificationManager::class.java)
        when {
            notice == null -> nm.cancel(id)
            nm.areNotificationsEnabled() -> {
                createChannel(app)
                nm.notify(id, build(app, notice))
            }
            else -> return // Not shown: try again on the next change, in case permission is given.
        }
        shown[id] = notice
    }

    fun createChannel(context: Context) = context.getSystemService(NotificationManager::class.java)
        .createNotificationChannel(NotificationChannel(CHANNEL, "File jobs", NotificationManager.IMPORTANCE_LOW))

    // Not auto-cancelled: opening the app does not answer the question.
    private fun build(app: Context, notice: JobNotice): Notification = Notification.Builder(app, CHANNEL)
        .setSmallIcon(R.drawable.fx_jobs_notification)
        .setContentTitle(notice.title)
        .setContentText(notice.text)
        .setStyle(Notification.BigTextStyle().bigText(notice.text))
        .setOnlyAlertOnce(true)
        .setContentIntent(MainActivity.openPage(app, Page.JOBS))
        .build()
}
