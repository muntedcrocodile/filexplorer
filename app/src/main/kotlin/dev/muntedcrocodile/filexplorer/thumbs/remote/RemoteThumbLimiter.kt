// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/**
 * App-wide admission for remote thumbnail fetches: at most [permits] at once (owner-approved 2).
 * Waiters are served newest first (LIFO), so the tiles the user just scrolled to load before
 * ones that have scrolled away. Waiting is cancellable and a cancelled waiter never holds a permit.
 * Job priority is enforced by the caller through [JobPressure] (see [RemoteThumbFetcher]).
 */
class RemoteThumbLimiter(val permits: Int = RemoteThumbPolicy.MAX_PARALLEL) {
    init { require(permits > 0) }

    private class Waiter { val granted = CompletableDeferred<Unit>() }

    private val lock = Any()
    private var running = 0
    private val waiters = ArrayDeque<Waiter>()

    /** Fetches holding a permit. */
    val active: Int get() = synchronized(lock) { running }

    /** Fetches waiting for a permit. */
    val waiting: Int get() = synchronized(lock) { waiters.size }

    suspend fun acquire() {
        val waiter = Waiter()
        synchronized(lock) {
            if (running < permits) { running++; return }
            waiters.addLast(waiter)
        }
        try {
            waiter.granted.await()
        } catch (e: CancellationException) {
            synchronized(lock) {
                // Already granted: hand the permit on.
                if (!waiters.remove(waiter)) releaseLocked()
            }
            throw e
        }
    }

    fun release() = synchronized(lock) { releaseLocked() }

    private fun releaseLocked() {
        val next = waiters.removeLastOrNull()
        if (next != null) next.granted.complete(Unit) else running--
        check(running >= 0)
    }

    suspend fun <T> withPermit(block: suspend () -> T): T {
        acquire()
        try { return block() } finally { release() }
    }
}
