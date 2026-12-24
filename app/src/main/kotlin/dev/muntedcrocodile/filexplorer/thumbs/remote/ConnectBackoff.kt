// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.fs.FsException
import java.util.concurrent.ConcurrentHashMap

/**
 * Remembers, for [millis], connections that could not be opened, or whose server could not be
 * reached, with no secret sent, so the other tiles of a folder on an offline server fail at once
 * instead of each holding a sign-in slot for another connect timeout. Refresh ([clear]) or a
 * changed credential key ends it early. This is not about credentials: refused sign-ins are kept apart and never time out.
 */
class ConnectBackoff(
    private val millis: Long = BACKOFF_MILLIS,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private class Failure(val key: String, val at: Long, val cause: Exception)

    private val failures = ConcurrentHashMap<String, Failure>()

    /** [connectionId] could not be used with the settings and credentials of [key]. */
    fun failed(connectionId: String, key: String, cause: Exception) {
        failures[connectionId] = Failure(key, now(), cause)
    }

    /** Throws the remembered failure again while it is recent and [key] is unchanged. */
    fun check(connectionId: String, key: String) {
        val failure = failures[connectionId] ?: return
        if (failure.key != key || now() - failure.at >= millis) {
            failures.remove(connectionId, failure)
            return
        }
        // A new exception each time: several tiles must not share one mutable stack trace.
        val cause = failure.cause
        throw if (cause is FsException) FsException(cause.error, cause.userMessage, cause) else ThumbFetchTimeout(cause)
    }

    fun forget(connectionId: String) {
        failures.remove(connectionId)
    }

    /** Refresh: try every server again. */
    fun clear() = failures.clear()

    companion object {
        /** Short, so a server that comes back shows thumbnails for newly scrolled tiles without Refresh. */
        const val BACKOFF_MILLIS = 30_000L
    }
}
