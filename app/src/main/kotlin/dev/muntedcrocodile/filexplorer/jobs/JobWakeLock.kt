// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import android.content.Context
import android.os.PowerManager

/** Keeps the CPU running while the screen is off. Only the queue's owner thread calls it. */
internal interface JobWakeLock {
    /** Holds the one lock for at most [timeoutMillis] from now. Calling again extends the time. */
    fun acquire(timeoutMillis: Long)
    fun release()

    object None : JobWakeLock {
        override fun acquire(timeoutMillis: Long) = Unit
        override fun release() = Unit
    }
}

internal class PartialWakeLock(private val app: Context) : JobWakeLock {
    // Not reference counted: one release undoes every acquire, also after Android's own timeout.
    private val lock by lazy {
        app.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FileXplorer:jobs")
            .apply { setReferenceCounted(false) }
    }

    override fun acquire(timeoutMillis: Long) = lock.acquire(timeoutMillis)
    override fun release() = lock.release()
}
