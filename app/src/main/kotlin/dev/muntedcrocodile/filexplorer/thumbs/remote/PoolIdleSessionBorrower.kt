// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.remote.ConnectionStore
import dev.muntedcrocodile.filexplorer.remote.SessionPool
import dev.muntedcrocodile.filexplorer.remote.withRemoteCancellation
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** The session operations thumbnails need, as a seam over the store and a prompt-free pool. */
interface ThumbSessions {
    /** D-1: [location]'s fingerprint is present and equals the saved connection's current one. */
    fun matches(location: Location.Remote): Boolean

    /** Blocking. [location]'s file from [offset]; the stream holds its session until closed. */
    fun openInput(location: Location.Remote, offset: Long): InputStream

    /** Drops the connection's thumbnail sessions (identity change or delete). */
    fun invalidate(connectionId: String)
}

/**
 * [ThumbSessions] over a dedicated thumbnail [SessionPool] built with [PromptFreeCredentials].
 * User jobs and browsing use `Remote.pool`; thumbnails never borrow (or hold) those sessions.
 * The pool refuses a location whose fingerprint differs from the current profile before any
 * network I/O, and the credentials refuse secrets of any other identity.
 */
class PoolThumbSessions(private val store: ConnectionStore, private val pool: SessionPool) : ThumbSessions {
    override fun matches(location: Location.Remote) = store.matches(location)

    override fun openInput(location: Location.Remote, offset: Long): InputStream =
        pool.input(location, retry = true) { it.openInput(location.path, offset) }

    override fun invalidate(connectionId: String) = pool.invalidate(connectionId)

    companion object {
        /** Thumbnail sessions close sooner than browsing ones. */
        const val IDLE_MILLIS = 60_000L

        fun create(store: ConnectionStore) =
            PoolThumbSessions(store, SessionPool(store::get, PromptFreeCredentials(store), IDLE_MILLIS))
    }
}

/**
 * Prompt-free borrowing for thumbnails (D-1 safe).
 *
 * - A location with no fingerprint, or one that no longer matches the saved profile, gets null
 *   (Icon) without any network I/O.
 * - A session may be opened, but only with secrets the store already holds for this identity and
 *   a pinned host key ([PromptFreeCredentials]); anything needing the user fails with AUTH, which
 *   becomes null. That connection+identity is then not retried for [REFUSAL_MILLIS] or until
 *   [forget], so a bad saved password is tried once, not once per tile.
 * - One thumbnail fetch per connection at a time: a second waits (cancellably) instead of
 *   returning null, and reuses the idle session the first one returned.
 * - Runs under [withRemoteCancellation]: cancelling the caller aborts the session's I/O.
 */
class PoolIdleSessionBorrower(
    private val sessions: ThumbSessions,
    private val now: () -> Long = System::nanoTime,
) : IdleSessionBorrower {
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val refusedAt = ConcurrentHashMap<String, Long>()

    override suspend fun <T> withIdleSession(target: Location.Remote, block: suspend (RemoteReader) -> T): T? {
        val fingerprint = target.fingerprint ?: return null
        if (!sessions.matches(target)) return null
        val key = target.connectionId + "\u0000" + fingerprint
        if (refused(key)) return null
        return locks.computeIfAbsent(target.connectionId) { Mutex() }.withLock {
            if (!sessions.matches(target) || refused(key)) return@withLock null
            try {
                withRemoteCancellation {
                    block(RemoteReader { path, offset -> sessions.openInput(target.copy(path = path), offset) })
                }
            } catch (e: FsException) {
                // AUTH: the session would need the user. INVALID: the identity changed under us.
                if (e.error != FsError.AUTH && e.error != FsError.INVALID) throw e
                refusedAt[key] = now()
                null
            }
        }
    }

    /** Forgets remembered refusals for [connectionId] (all when null), e.g. on Refresh or after a sign-in. */
    fun forget(connectionId: String? = null) {
        if (connectionId == null) refusedAt.clear()
        else refusedAt.keys.removeIf { it.startsWith(connectionId + "\u0000") }
    }

    private fun refused(key: String): Boolean {
        val at = refusedAt[key] ?: return false
        if (now() - at < TimeUnit.MILLISECONDS.toNanos(REFUSAL_MILLIS)) return true
        refusedAt.remove(key, at)
        return false
    }

    companion object {
        const val REFUSAL_MILLIS = 5 * 60_000L
    }
}
