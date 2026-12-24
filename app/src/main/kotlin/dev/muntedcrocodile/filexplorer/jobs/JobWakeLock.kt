// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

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
