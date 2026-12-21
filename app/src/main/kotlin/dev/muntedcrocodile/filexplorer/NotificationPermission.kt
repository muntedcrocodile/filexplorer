// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Jobs and Terminal share one automatic prompt, including across process restarts. */
internal object NotificationPermission {
    private const val ASKED = "auto-request-done"
    private val prompt = NotificationPrompt()

    suspend fun request(context: Context, alreadyAsked: () -> Unit = {}, launch: () -> Unit) {
        val app = context.applicationContext
        fun prefs() = app.getSharedPreferences("notification-permission", Context.MODE_PRIVATE)
        prompt.request(
            read = { withContext(Dispatchers.IO) { prefs().getBoolean(ASKED, false) } },
            persist = { withContext(Dispatchers.IO) { prefs().edit().putBoolean(ASKED, true).commit() } },
            alreadyAsked = alreadyAsked,
            launch = launch,
        )
    }
}

internal class NotificationPrompt {
    private val reservation = Mutex()
    private var dispatched = false

    suspend fun request(
        read: suspend () -> Boolean,
        persist: suspend () -> Unit,
        alreadyAsked: () -> Unit = {},
        launch: () -> Unit,
    ) = reservation.withLock {
        if (dispatched || read()) {
            alreadyAsked()
            return@withLock
        }
        // Cancellation while waiting for preferences releases the reservation without consuming it.
        currentCoroutineContext().ensureActive()
        try {
            launch()
        } catch (e: CancellationException) {
            throw e
        } catch (_: IllegalStateException) {
            return@withLock // launcher is no longer registered
        }
        dispatched = true
        // Showing the permission dialog can immediately pause the Activity.
        withContext(NonCancellable) { persist() }
    }
}
