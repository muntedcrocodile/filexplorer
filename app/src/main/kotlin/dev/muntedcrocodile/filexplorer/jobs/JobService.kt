// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import dev.muntedcrocodile.filexplorer.MainActivity
import dev.muntedcrocodile.filexplorer.R
import dev.muntedcrocodile.filexplorer.ui.Page
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch

/** Main-thread session transitions shared by lifecycle callbacks and the queue controller. */
internal class JobServiceAdapter<T : Any>(private val teardown: (T) -> Unit) {
    private var requested: ForegroundSession? = null
    var running: T? = null
        private set

    fun start(session: ForegroundSession, launch: () -> Unit) {
        requested = session
        try {
            launch()
        } catch (e: Exception) {
            requested = null
            session.unavailable(REFUSED)
            throw e
        }
    }

    fun promoted(service: T, type: Int) {
        val session = requested
        when {
            session == null -> stop(service) // cancelled while Android was starting the service
            type and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC == 0 ->
                stop(service, "Android did not start the transfer service. Resume to retry.")
            else -> {
                running = service
                session.promoted()
            }
        }
    }

    fun idle(session: ForegroundSession) {
        if (requested !== session) return
        requested = null
        running?.let { stop(it) }
    }

    fun timeout(service: T) = stop(service, "Android's background transfer limit was reached. Open the app and resume.")

    fun stop(service: T, reason: String? = null) {
        if (reason != null) requested?.unavailable(reason)
        requested = null
        running = null
        teardown(service)
    }

    fun destroyed(service: T) {
        if (running !== service) return
        running = null
        requested?.unavailable("Foreground service stopped. Open the app and resume.")
        requested = null
    }

    companion object {
        const val REFUSED = "Android refused foreground work. Open the app and resume."
    }
}

/** Keeps the process in the foreground while file jobs run, with a progress notification. */
class JobService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        scope.launch {
            // Android rate-limits notification updates. The queue handles idle shutdown separately.
            @OptIn(kotlinx.coroutines.FlowPreview::class)
            JobManager.jobs.sample(1000).collectLatest { jobs ->
                if (adapter.running !== this@JobService) return@collectLatest
                val notice = jobNotices(jobs).progress ?: return@collectLatest
                if (nm.areNotificationsEnabled()) nm.notify(ID, build(notice))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            JobNotifications.createChannel(this)
            startForeground(ID, build(JobNotice("FileXplorer jobs", "Preparing file jobs")), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            adapter.promoted(this, foregroundServiceType)
        } catch (e: Exception) {
            Log.w("FXJobs", "Foreground promotion refused: ${e.javaClass.simpleName}")
            adapter.stop(this, JobServiceAdapter.REFUSED)
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) = adapter.timeout(this)

    override fun onDestroy() {
        adapter.destroyed(this)
        scope.cancel()
        super.onDestroy()
    }

    private fun build(notice: JobNotice): Notification = Notification.Builder(this, JobNotifications.CHANNEL)
        .setSmallIcon(R.drawable.fx_jobs_notification)
        .setContentTitle(notice.title)
        .setContentText(notice.text)
        .setOngoing(true)
        .setContentIntent(MainActivity.openPage(this, Page.JOBS))
        .apply { if (notice.percent != null) setProgress(100, notice.percent, false) else setProgress(0, 0, true) }
        .build()

    companion object {
        private const val ID = 1001

        private val adapter = JobServiceAdapter<JobService> { service ->
            service.stopForeground(STOP_FOREGROUND_REMOVE)
            service.stopSelf()
        }

        internal fun controller(app: Context) = object : JobForeground {
            private val main = Handler(Looper.getMainLooper())

            override fun start(session: ForegroundSession) {
                main.post {
                    try {
                        adapter.start(session) {
                            checkNotNull(app.startForegroundService(Intent(app, JobService::class.java)))
                        }
                    } catch (e: Exception) {
                        Log.w("FXJobs", "Foreground start refused: ${e.javaClass.simpleName}")
                    }
                }
            }

            override fun stop(session: ForegroundSession) {
                main.post { adapter.idle(session) }
            }
        }
    }
}
