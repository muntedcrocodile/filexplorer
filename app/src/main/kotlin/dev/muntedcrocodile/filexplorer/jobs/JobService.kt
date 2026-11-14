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
import android.os.IBinder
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
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "File jobs", NotificationManager.IMPORTANCE_LOW))
        try {
            startForeground(ID, build("Preparing file jobs", null), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (e: Exception) {
            Log.w("FXJobs", "Foreground start refused: ${e.javaClass.simpleName}")
        }
        scope.launch {
            // Android rate-limits notification updates; one per second is plenty.
            @OptIn(kotlinx.coroutines.FlowPreview::class)
            JobManager.jobs.sample(1000).collectLatest { jobs ->
                val active = jobs.filter { !it.status.finished }
                if (active.isEmpty()) {
                    stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return@collectLatest
                }
                val first = active.first()
                val pct = first.bytesTotal?.takeIf { it > 0 }?.let { (first.bytesDone * 100 / it).toInt() }
                val text = "${first.title} · ${first.status.name.lowercase().replace('_', ' ')}" +
                    if (active.size > 1) " (+${active.size - 1} more)" else ""
                nm.notify(ID, build(text, pct))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_NOT_STICKY

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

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
        fun ensureRunning(context: Context) {
            runCatching { context.startForegroundService(Intent(context, JobService::class.java)) }
                .onFailure { Log.w("FXJobs", "Cannot start job service: ${it.javaClass.simpleName}") }
        }
        fun stopIfIdle(context: Context) { /* the service stops itself when no job is active */ }
    }
}
