// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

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

/**
 * Foreground service that keeps the process (and its shells) alive while at least one
 * shell runs. It owns no sessions: [TerminalRegistry] does. The notification shows the
 * count and offers "End all shells"; if the user denied notifications the service still runs.
 */
class TerminalService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Terminal sessions", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while local shells are running"
                setShowBadge(false)
            },
        )
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_EXIT_ALL) {
            // Must still satisfy the startForeground contract of startForegroundService.
            show(TerminalRegistry.liveCount.value.coerceAtLeast(1))
            Handler(Looper.getMainLooper()).post { TerminalRegistry.closeAll() }
            return START_NOT_STICKY
        }
        val live = TerminalRegistry.liveCount.value
        if (live <= 0) {
            show(1) // startForegroundService requires startForeground even when stopping at once
            stop()
        } else {
            show(live)
        }
        return START_NOT_STICKY
    }

    private fun show(count: Int) {
        try {
            startForeground(NOTIFICATION_ID, notification(count), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } catch (e: RuntimeException) {
            Log.w(TAG, "startForeground failed: ${e.javaClass.simpleName}")
        }
    }

    private fun stop() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun notification(count: Int): Notification {
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val exitAll = PendingIntent.getForegroundService(
            this, 1, Intent(this, TerminalService::class.java).setAction(ACTION_EXIT_ALL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.fx_terminal_notification)
            .setContentTitle(if (count == 1) "1 terminal session running" else "$count terminal sessions running")
            .setContentText("Shells keep running while you use other apps")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .apply { if (open != null) setContentIntent(open) }
            .addAction(Notification.Action.Builder(null, "End all shells", exitAll).build())
            .build()
    }

    companion object {
        private const val TAG = "FXTerminal"
        private const val CHANNEL = "terminal_sessions"
        private const val NOTIFICATION_ID = 0x7e41
        private const val ACTION_EXIT_ALL = "dev.muntedcrocodile.filexplorer.terminal.EXIT_ALL"
        private var instance: TerminalService? = null

        /** Starts, updates or stops the service for [live] running shells. Main thread. */
        internal fun sync(context: Context, live: Int) {
            val running = instance
            when {
                live > 0 && running != null -> running.show(live)
                live > 0 -> try {
                    context.startForegroundService(Intent(context, TerminalService::class.java))
                } catch (e: RuntimeException) {
                    // e.g. ForegroundServiceStartNotAllowedException from the background.
                    Log.w(TAG, "cannot start terminal service: ${e.javaClass.simpleName}")
                }
                running != null -> running.stop()
            }
        }
    }
}
