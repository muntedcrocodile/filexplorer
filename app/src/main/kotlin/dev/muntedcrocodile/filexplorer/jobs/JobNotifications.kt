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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class JobNotice(val title: String, val text: String, val percent: Int? = null)

/** What the notification shade should show for one job list. Null means no notification of that kind. */
internal data class JobNotices(val progress: JobNotice?, val waiting: JobNotice?, val stopped: JobNotice?)

/** [unseen] names the jobs whose stop the user has not had a chance to see, from [JobWatch]. */
internal fun jobNotices(jobs: List<JobSnapshot>, unseen: Set<String> = emptySet()): JobNotices {
    val running = jobs.filter { it.status == JobStatus.RUNNING }
    val active = running + jobs.filter { it.status == JobStatus.QUEUED }
    val progress = active.firstOrNull()?.let { first ->
        val status = if (first.status == JobStatus.RUNNING) "Running" else "Queued"
        val more = when (active.size) {
            1 -> ""
            2 -> " (1 more job)"
            else -> " (${active.size - 1} more jobs)"
        }
        JobNotice("FileXplorer jobs", "$status$more · ${first.title}",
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
                else -> "Some items failed"
            }
        },
    )
}

/** One line for each job, reason first because job titles can be long. */
private fun notice(jobs: List<JobSnapshot>, title: String, reason: (JobSnapshot) -> String): JobNotice? {
    if (jobs.isEmpty()) return null
    val lines = jobs.take(MAX_LINES).map { "${reason(it)} · ${it.title}" }
    val rest = jobs.size - lines.size
    return JobNotice(title, (lines + listOfNotNull("$rest more".takeIf { rest > 0 })).joinToString("\n"))
}

private const val MAX_LINES = 5

/**
 * Finds jobs that failed, finished with failed items or were paused while the app was not visible.
 * Only the user can pause a job from inside the app, so a pause out of sight is never their choice.
 * The first list is what an earlier process left behind and is not reported.
 */
internal data class JobWatch(private val statuses: Map<String, JobStatus>? = null, val unseen: Set<String> = emptySet()) {
    fun next(jobs: List<JobSnapshot>, visible: Boolean) = JobWatch(
        jobs.associate { it.id to it.status },
        if (visible || statuses == null) emptySet() else jobs.filter {
            it.status in STOPPED && it.question == null && (it.id in unseen || statuses[it.id] != it.status)
        }.map { it.id }.toSet(),
    )

    private companion object {
        val STOPPED = setOf(JobStatus.FAILED, JobStatus.COMPLETED_WITH_ISSUES, JobStatus.PAUSED)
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
    private var started = false

    fun activityStarted() = visibleActivities.update { it + 1 }
    fun activityStopped() = visibleActivities.update { it - 1 }

    /** Jobs start only from the app's screens, so the first activity is early enough. */
    fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        scope.launch {
            JobManager.loaded.first { it }
            var watch = JobWatch()
            combine(JobManager.jobs, visibleActivities) { jobs, activities -> jobs to (activities > 0) }
                .collect { (jobs, visible) ->
                    watch = watch.next(jobs, visible)
                    val notices = jobNotices(jobs, watch.unseen)
                    show(app, WAITING_ID, notices.waiting)
                    show(app, STOPPED_ID, notices.stopped)
                }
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
