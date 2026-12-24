// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.remote.ConnectionStore
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.SessionPool
import dev.muntedcrocodile.filexplorer.remote.SftpAuth
import dev.muntedcrocodile.filexplorer.remote.withRemoteCancellation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.InputStream
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import java.util.concurrent.ConcurrentHashMap

/** The session operations thumbnails need, as a seam over the store and a prompt-free pool. */
interface ThumbSessions {
    /** D-1: [location]'s fingerprint is present and equals the saved connection's current one. */
    fun matches(location: Location.Remote): Boolean

    /**
     * Identity of what a sign-in would send right now: the endpoint fingerprint and the store's
     * credential revision. Null when the connection no longer exists. Any credential edit,
     * sign-in or forget changes it.
     */
    fun credentialKey(location: Location.Remote): String?

    /**
     * Whether a thumbnail session can exist without asking: an idle thumbnail session is open, or
     * the store holds the secret the connection's sign-in method needs (and, for SFTP, a pinned
     * host key). False means "would need the user"; checked before any network I/O.
     */
    fun canSignIn(location: Location.Remote): Boolean

    /** Blocking. [location]'s file from [offset]; the stream holds its session until closed. */
    fun openInput(location: Location.Remote, offset: Long): InputStream

    /** Drops the connection's thumbnail sessions (identity or settings change, delete, timeout). */
    fun invalidate(connectionId: String)

    /** A fetch attempt starts: forget any earlier attempt's sign-in state. */
    fun beginAttempt(connectionId: String) {}

    /**
     * A saved secret has been handed to a sign-in for [connectionId] in this attempt and neither
     * the sign-in nor a file open has succeeded yet: the auth phase has started.
     */
    fun signingIn(connectionId: String): Boolean = false
}

/**
 * [ThumbSessions] over a dedicated thumbnail [SessionPool] built with [PromptFreeCredentials].
 * User jobs and browsing use `Remote.pool`; thumbnails never borrow (or hold) those sessions.
 * The pool refuses a location whose fingerprint differs from the current profile before any
 * network I/O, and the credentials refuse secrets of any other identity.
 */
class PoolThumbSessions(
    private val store: ConnectionStore,
    private val pool: SessionPool,
    private val credentials: PromptFreeCredentials? = null,
) : ThumbSessions {
    override fun matches(location: Location.Remote) = store.matches(location)

    override fun credentialKey(location: Location.Remote): String? {
        val c = store.get(location.connectionId) ?: return null
        return try {
            "${c.fingerprint}#${store.snapshot(c).revision}"
        } catch (e: FsException) {
            null
        }
    }

    override fun canSignIn(location: Location.Remote): Boolean {
        if (pool.current(location.connectionId) != null) return true
        val c = store.get(location.connectionId) ?: return false
        val s = try { store.secrets(c) } catch (e: FsException) { return false }
        return when (c.protocol) {
            Protocol.SFTP -> c.hostKey != null && when (c.sftpAuth) {
                SftpAuth.PASSWORD -> s.password != null
                SftpAuth.KEY -> s.privateKey != null
            }
            Protocol.SMB, Protocol.WEBDAV -> s.password != null
        }
    }

    override fun openInput(location: Location.Remote, offset: Long): InputStream =
        pool.input(location, retry = true) { it.openInput(location.path, offset) }
            .also { credentials?.settled(location.connectionId) }

    override fun invalidate(connectionId: String) = pool.invalidate(connectionId)

    override fun beginAttempt(connectionId: String) {
        credentials?.settled(connectionId)
    }

    override fun signingIn(connectionId: String) = credentials?.signingIn(connectionId) == true

    companion object {
        /** Thumbnail sessions close sooner than browsing ones. */
        const val IDLE_MILLIS = 60_000L

        fun create(store: ConnectionStore): PoolThumbSessions {
            val credentials = PromptFreeCredentials(store)
            return PoolThumbSessions(store, SessionPool(store::get, credentials, IDLE_MILLIS), credentials)
        }
    }
}

/**
 * Prompt-free borrowing for thumbnails (D-1 safe).
 *
 * - A location with no fingerprint, or one that no longer matches the saved profile, gets null
 *   (Icon) without any network I/O; so does a connection with nothing usable saved
 *   ([ThumbSessions.canSignIn]).
 * - A session may be opened, but only with secrets the store already holds for this identity and
 *   a pinned host key ([PromptFreeCredentials]). When the server refuses them (AUTH), or the
 *   attempt fails in any way once a secret has been handed to the sign-in (a disconnect after
 *   a wrong password, MaxAuthTries, an account lockout reported as a connection error, a
 *   timeout), that connection gets no further sign-in attempt until its credential key changes
 *   (credential edit, sign-in, forget, or endpoint change). No timer, and Refresh does not reset
 *   it, so a rejected secret is never retried on its own (no lockout or fail2ban from
 *   thumbnails). A failure before the auth phase (DNS, TCP connect, TLS handshake) stays
 *   retryable.
 * - One thumbnail fetch per connection at a time: a second waits (cancellably) instead of
 *   returning null, and reuses the idle session the first one returned.
 * - Runs under [withRemoteCancellation]: cancelling the caller aborts the session's I/O, and
 *   [RemoteReader.attempt] gives each fetch attempt its own scope, so a fetch deadline aborts a
 *   stalled connect, sign-in or open as well as a stalled read.
 *   [interrupt] stops an in-flight fetch (settings change) with [SessionChanged].
 * - A [ThumbFetchTimeout] drops the connection's thumbnail sessions, so a dripping session is not reused.
 */
class PoolIdleSessionBorrower(private val sessions: ThumbSessions) : IdleSessionBorrower {
    private class Running(val job: Job) {
        @Volatile var interrupted = false
    }

    private val locks = ConcurrentHashMap<String, Mutex>()
    /** Connection id -> credential key that the server refused. */
    private val refused = ConcurrentHashMap<String, String>()
    private val running = ConcurrentHashMap<String, Running>()

    override suspend fun <T> withIdleSession(target: Location.Remote, block: suspend (RemoteReader) -> T): T? {
        if (target.fingerprint == null || !sessions.matches(target)) return null
        val id = target.connectionId
        return locks.computeIfAbsent(id) { Mutex() }.withLock {
            if (!sessions.matches(target)) return@withLock null
            val key = sessions.credentialKey(target) ?: return@withLock null
            if (refused[id] == key || !sessions.canSignIn(target)) return@withLock null
            sessions.beginAttempt(id)
            try {
                interruptible(id) {
                    withRemoteCancellation {
                        block(object : RemoteReader {
                            override fun openInput(path: String, offset: Long) =
                                sessions.openInput(target.copy(path = path), offset)

                            override suspend fun <T> attempt(block: suspend () -> T): T = withRemoteCancellation(block)
                        })
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SessionChanged) {
                throw e
            } catch (e: FsException) {
                // AUTH: the server refused what is saved, or sign-in would need the user.
                // INVALID: the identity changed under us.
                if (e.error == FsError.AUTH || e.error == FsError.INVALID) {
                    refused[id] = key
                    return@withLock null
                }
                // The server answered about the file itself: the sign-in got through.
                if (e.error !in FILE_ERRORS) refuseIfSigningIn(id, key, e)
                throw e
            } catch (e: ThumbFetchTimeout) {
                refuseIfSigningIn(id, key, e)
                sessions.invalidate(id)
                throw e
            } catch (e: Exception) {
                refuseIfSigningIn(id, key, e)
                throw e
            }
        }
    }

    /** A failure once a secret went to the sign-in is a refusal, unless it is plainly pre-auth. */
    private fun refuseIfSigningIn(id: String, key: String, e: Throwable) {
        if (sessions.signingIn(id) && !beforeAuth(e)) refused[id] = key
    }

    /** Stops [connectionId]'s in-flight fetch, if any; it re-queues ([SessionChanged]). */
    fun interrupt(connectionId: String) {
        running[connectionId]?.let {
            it.interrupted = true
            it.job.cancel(CancellationException("Connection settings changed"))
        }
    }

    /** Drops state for a deleted or re-pointed connection (its credential key changes anyway). */
    fun forget(connectionId: String) {
        refused.remove(connectionId)
    }

    companion object {
        private val FILE_ERRORS = setOf(FsError.NOT_FOUND, FsError.NOT_DIRECTORY, FsError.IS_DIRECTORY)

        /**
         * The failure happened before any credential could reach the server: name lookup, TCP
         * connect or the TLS handshake. (WebDAV hands out its password before connecting.)
         */
        fun beforeAuth(e: Throwable): Boolean {
            var t: Throwable? = e
            var depth = 0
            while (t != null && depth++ < 16) {
                when (t) {
                    is UnknownHostException, is ConnectException, is NoRouteToHostException,
                    is PortUnreachableException, is SSLHandshakeException, is SSLPeerUnverifiedException,
                    is CertificateException -> return true
                    is SocketTimeoutException -> if (t.message?.contains("connect", ignoreCase = true) == true) return true
                }
                t = t.cause?.takeIf { it !== t }
            }
            return false
        }
    }

    private suspend fun <T> interruptible(id: String, block: suspend () -> T): T = coroutineScope {
        val work = async { block() }
        val entry = Running(work)
        running[id] = entry
        try {
            work.await()
        } catch (e: CancellationException) {
            ensureActive()
            if (entry.interrupted) throw SessionChanged()
            throw e
        } finally {
            running.remove(id, entry)
        }
    }
}
