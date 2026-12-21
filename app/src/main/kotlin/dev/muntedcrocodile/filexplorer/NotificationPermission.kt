// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Jobs and Terminal share one automatic prompt, including across process restarts. */
internal object NotificationPermission {
    private const val ASKED = "auto-request-done"

    suspend fun claim(context: Context): Boolean = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("notification-permission", Context.MODE_PRIVATE)
        claim({ prefs.getBoolean(ASKED, false) }, { prefs.edit().putBoolean(ASKED, true).commit() })
    }

    @Synchronized
    internal fun claim(alreadyAsked: () -> Boolean, persist: () -> Boolean): Boolean =
        !alreadyAsked() && persist()
}
