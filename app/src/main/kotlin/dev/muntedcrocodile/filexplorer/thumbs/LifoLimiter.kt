// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Admits at most [permits] blocks at once. Waiters are served newest first (LIFO), so while
 * the user scrolls fast the tiles now on screen load before the ones that scrolled away.
 * A cancelled waiter leaves the queue; a permit handed to a waiter that was cancelled at the
 * same moment passes on to the next one.
 */
class LifoLimiter(private val permits: Int) {
    init { require(permits > 0) }

    private val lock = Any()
    private var active = 0
    private val waiters = ArrayDeque<CancellableContinuation<Unit>>()

    suspend fun <T> withPermit(block: suspend () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            release()
        }
    }

    /** Blocks running now; for tests and diagnostics. */
    val running: Int get() = synchronized(lock) { active }

    /** Blocks waiting for a permit; for tests and diagnostics. */
    val queued: Int get() = synchronized(lock) { waiters.size }

    private suspend fun acquire() = suspendCancellableCoroutine { cont ->
        synchronized(lock) {
            if (active < permits) {
                active++
                // If the caller is cancelled before acquire() returns, the permit comes back.
                cont.resume(Unit) { _, _, _ -> release() }
            } else {
                waiters.addLast(cont)
                cont.invokeOnCancellation { synchronized(lock) { waiters.remove(cont) } }
            }
        }
    }

    private fun release() {
        synchronized(lock) {
            val next = waiters.removeLastOrNull()
            if (next == null) {
                active--
            } else {
                // The permit moves to [next]; if it was cancelled before running, hand it on.
                next.resume(Unit) { _, _, _ -> release() }
            }
        }
    }
}
