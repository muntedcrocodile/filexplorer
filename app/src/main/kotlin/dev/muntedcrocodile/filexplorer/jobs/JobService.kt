// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import dev.muntedcrocodile.filexplorer.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch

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
                if (running !== this@JobService) return@collectLatest
                val active = jobs.filter { it.status == JobStatus.RUNNING || it.status == JobStatus.QUEUED }
                val first = active.firstOrNull() ?: return@collectLatest
                val pct = first.bytesTotal?.takeIf { it > 0 }?.let { (first.bytesDone * 100 / it).toInt() }
                val text = "${first.title} · ${first.status.name.lowercase()}" +
                    if (active.size > 1) " (+${active.size - 1} more)" else ""
                if (nm.areNotificationsEnabled()) nm.notify(ID, build(text, pct))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "File jobs", NotificationManager.IMPORTANCE_LOW)
            )
            startForeground(ID, build("Preparing file jobs", null), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            if (!confirmDataSync(requested, foregroundServiceType)) {
                stopJobs()
                return START_NOT_STICKY
            }
        } catch (e: Exception) {
            Log.w("FXJobs", "Foreground promotion refused: ${e.javaClass.simpleName}")
            stopJobs("Android refused foreground work. Open the app and resume.")
            return START_NOT_STICKY
        }
        // Even if all jobs were cancelled during start, satisfy Android's promotion contract first.
        running = this
        val session = requested
        if (session == null) stopJobs() else session.promoted()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopJobs("Android's background transfer limit was reached. Open the app and resume.")
    }

    private fun stopJobs(reason: String? = null) {
        if (reason != null) requested?.unavailable(reason)
        requested = null
        running = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (running === this) {
            running = null
            requested?.unavailable("Foreground service stopped. Open the app and resume.")
            requested = null
        }
        scope.cancel()
        super.onDestroy()
    }

    private fun build(text: String, percent: Int?): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_PAGE, "jobs"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("FileXplorer jobs")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .apply { if (percent != null) setProgress(100, percent, false) else setProgress(0, 0, true) }
            .build()
    }

    companion object {
        private const val CHANNEL = "jobs"
        private const val ID = 1001

        // Keep all session transitions on Main alongside Service lifecycle callbacks.
        private var requested: ForegroundSession? = null
        private var running: JobService? = null

        internal fun confirmDataSync(session: ForegroundSession?, type: Int): Boolean {
            if (type and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC != 0) return true
            session?.unavailable("Android did not start the transfer service. Pause and resume to retry.", keepQueued = true)
            return false
        }

        internal fun controller(app: Context) = object : JobForeground {
            private val main = Handler(Looper.getMainLooper())

            override fun start(session: ForegroundSession) {
                main.post {
                    requested = session
                    try {
                        checkNotNull(app.startForegroundService(Intent(app, JobService::class.java)))
                    } catch (e: Exception) {
                        requested = null
                        Log.w("FXJobs", "Foreground start refused: ${e.javaClass.simpleName}")
                        session.unavailable("Android refused foreground work. Open the app and resume.")
                    }
                }
            }

            override fun stop(session: ForegroundSession) {
                main.post {
                    if (requested === session) {
                        requested = null
                        running?.stopJobs()
                    }
                }
            }
        }
    }
}
