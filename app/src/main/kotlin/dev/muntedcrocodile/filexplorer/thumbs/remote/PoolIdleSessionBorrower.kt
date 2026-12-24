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
import dev.muntedcrocodile.filexplorer.thumbs.LifoLimiter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Semaphore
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
import java.util.concurrent.atomic.AtomicBoolean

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

    /** A sign-in attempt starts: forget any earlier attempt's sign-in state. */
    fun beginAttempt(connectionId: String) {}

    /** No idle thumbnail session is open for [location]'s connection: a fetch would sign in. */
    fun needsSignIn(location: Location.Remote): Boolean = false

    /** Blocking. Opens a session for [location] and leaves it idle for the next fetch. */
    fun signIn(location: Location.Remote) {}

    /**
     * A saved secret has been handed to a sign-in for [connectionId] in this attempt and that
     * sign-in has not succeeded yet: the auth phase has started.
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
        pool.input(location, retry = true) {
            // The pool hands over a session only once its sign-in succeeded. WebDAV with an anonymous
            // base folder never reports that itself, so an inline sign-in is settled here.
            credentials?.settled(location.connectionId)
            it.openInput(location.path, offset)
        }

    override fun invalidate(connectionId: String) = pool.invalidate(connectionId)

    override fun beginAttempt(connectionId: String) {
        credentials?.settled(connectionId)
    }

    override fun needsSignIn(location: Location.Remote) = pool.current(location.connectionId) == null

    override fun signIn(location: Location.Remote) =
        pool.use(location, retry = false) { credentials?.settled(location.connectionId) ?: Unit }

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
 *   retryable, but not at once: [ConnectBackoff] fails the connection's other tiles without
 *   connecting for a short while, until Refresh ([refresh]) or a changed credential key.
 * - Sign-in runs on its own, outside the fetch slots, at most [MAX_SIGN_INS] app-wide, bounded
 *   by [signInMillis], and by the shorter [connectMillis] while no secret has gone out, so an
 *   offline server frees its slot soon. Waiting for a slot is bounded by [signInWaitMillis] and
 *   records nothing. Its outcome is keyed on the credential revision and fingerprint captured
 *   when it starts. A tile cancelled (scrolled away,
 *   preempted) before a secret went out cancels it; after that it finishes and its outcome is
 *   recorded, so fast scrolling over a wrong saved password still makes one sign-in.
 * - One thumbnail fetch per connection at a time: others wait (cancellably, newest first)
 *   instead of returning null, and reuse the idle session the first one returned.
 * - Runs under [withRemoteCancellation]: cancelling the caller aborts the session's I/O, and
 *   [RemoteReader.attempt] gives each fetch attempt its own scope, so a fetch deadline aborts a
 *   stalled connect, sign-in or open as well as a stalled read.
 *   [reconnect] (settings change) and [interrupt] (delete, re-point) stop an in-flight fetch
 *   with [SessionChanged].
 * - A [ThumbFetchTimeout] drops the connection's thumbnail sessions, so a dripping session is not reused.
 */
class PoolIdleSessionBorrower(
    private val sessions: ThumbSessions,
    /** Bound on one sign-in, which may outlive the tile that started it. */
    private val signInMillis: Long = RemoteThumbFetcher.DEADLINE_MILLIS,
    /** App-wide cap on concurrent thumbnail sign-ins (one per connection at most anyway). */
    maxSignIns: Int = MAX_SIGN_INS,
    /** Bound on a sign-in that has not handed out a secret yet (DNS, TCP connect, key exchange). */
    private val connectMillis: Long = CONNECT_MILLIS,
    /** Bound on waiting for one of the [maxSignIns] slots. */
    private val signInWaitMillis: Long = SIGN_IN_WAIT_MILLIS,
    private val backoff: ConnectBackoff = ConnectBackoff(),
) : IdleSessionBorrower {
    private class Running(val job: Job) {
        @Volatile var interrupted = false
    }

    /** A sign-in in flight; it is not tied to the tile that started it once a secret went out. */
    private class SignIn(val job: Deferred<Unit>) {
        /** Session settings changed while it ran: its session is dropped and its tile re-queues. */
        @Volatile var stale = false
    }

    private val locks = ConcurrentHashMap<String, LifoLimiter>()
    /** Connection id -> credential key that the server refused. */
    private val refused = ConcurrentHashMap<String, String>()
    private val running = ConcurrentHashMap<String, Running>()
    private val signIns = ConcurrentHashMap<String, SignIn>()
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val signInPermits = Semaphore(maxSignIns)

    override suspend fun <T> withIdleSession(target: Location.Remote, block: suspend (RemoteReader) -> T): T? {
        if (target.fingerprint == null || !sessions.matches(target)) return null
        val id = target.connectionId
        return locks.computeIfAbsent(id) { LifoLimiter(1) }.withPermit {
            // A sign-in a cancelled tile left running decides for this tile too.
            signIns[id]?.let { prior ->
                try {
                    awaitSignIn(id, prior)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Its outcome (a refusal, or nothing) is already recorded; checked below.
                }
            }
            if (!sessions.matches(target)) return@withPermit null
            val key = sessions.credentialKey(target) ?: return@withPermit null
            if (refused[id] == key || !sessions.canSignIn(target)) return@withPermit null
            if (sessions.needsSignIn(target)) {
                backoff.check(id, key)
                // The sign-in records its own outcome, under the key it started with.
                val signIn = startSignIn(target)
                try {
                    awaitSignIn(id, signIn)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (signIn.stale) throw SessionChanged()
                    if (e is FsException && (e.error == FsError.AUTH || e.error == FsError.INVALID)) return@withPermit null
                    throw e
                }
                if (signIn.stale) throw SessionChanged()
            }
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
                // The idle session died while this fetch waited, so pool.input signed in again
                // inline. Cancelled once its secret went out: the outcome is unknown, so refuse.
                if (sessions.signingIn(id)) refused[id] = key
                throw e
            } catch (e: SessionChanged) {
                if (sessions.signingIn(id)) refused[id] = key
                throw e
            } catch (e: FsException) {
                // INVALID: the identity changed under us (an edit raced matches()). Not a refusal:
                // the key may already be the new one.
                if (e.error == FsError.INVALID) return@withPermit null
                // AUTH: the server refused what is saved, or sign-in would need the user.
                if (e.error == FsError.AUTH) {
                    refused[id] = key
                    return@withPermit null
                }
                // The server answered about the file itself: the sign-in got through.
                if (e.error !in FILE_ERRORS) recordFailure(id, key, e)
                throw e
            } catch (e: ThumbFetchTimeout) {
                recordFailure(id, key, e)
                sessions.invalidate(id)
                throw e
            } catch (e: Exception) {
                recordFailure(id, key, e)
                throw e
            }
        }
    }

    /**
     * Opens [target]'s session in the background, bounded by [signInMillis], at most
     * [MAX_SIGN_INS] at once app-wide. Its outcome is recorded whoever is still waiting, under
     * the credential key captured as it starts (so a later edit never inherits it): success
     * leaves the session idle for the next fetch; a failure once a secret went out (including a
     * timeout or a late cancel) is a refusal; any other failure starts the [ConnectBackoff].
     */
    private fun startSignIn(target: Location.Remote): SignIn {
        val id = target.connectionId
        lateinit var self: SignIn
        val job = background.async(start = CoroutineStart.LAZY) {
            var permit = false
            try {
                // Set only after acquire returned: a wait that times out or is cancelled holds nothing.
                withTimeoutOrNull(signInWaitMillis) { signInPermits.acquire(); permit = true }
                if (!permit) throw ThumbFetchTimeout()
                var key: String? = null
                try {
                    withTimeout(signInMillis) {
                        sessions.beginAttempt(id)
                        key = sessions.credentialKey(target)
                            ?: throw FsException(FsError.INVALID, "The connection no longer exists")
                        connectBounded(id) {
                            withRemoteCancellation {
                                try {
                                    sessions.signIn(target)
                                } catch (e: Exception) {
                                    currentCoroutineContext().ensureActive() // aborted by a deadline: report the timeout
                                    throw e
                                }
                            }
                        }
                    }
                    backoff.forget(id)
                } catch (e: Throwable) {
                    val timedOut = e is TimeoutCancellationException
                    if (timedOut) sessions.invalidate(id)
                    val failure = if (timedOut) ThumbFetchTimeout(e) else e
                    key?.let { recordSignInFailure(id, it, failure, self.stale) }
                    throw failure
                }
            } finally {
                if (permit) signInPermits.release()
                signIns.remove(id, self)
                if (self.stale) sessions.invalidate(id)
            }
        }
        self = SignIn(job)
        signIns[id] = self
        job.start()
        return self
    }

    /**
     * Runs a sign-in, stopping it with [ThumbFetchTimeout] when it has handed out no secret after
     * [connectMillis]. (WebDAV hands its password out before connecting; its own transport
     * timeout and [signInMillis] bound it instead.)
     */
    private suspend fun connectBounded(id: String, signIn: suspend () -> Unit) = coroutineScope {
        val stopped = AtomicBoolean()
        val work = async { signIn() }
        val watchdog = launch {
            delay(connectMillis)
            if (!sessions.signingIn(id)) {
                stopped.set(true)
                work.cancel(CancellationException("Connecting took too long"))
            }
        }
        try {
            work.await()
        } catch (e: CancellationException) {
            ensureActive()
            if (stopped.get()) throw ThumbFetchTimeout(e)
            throw e
        } finally {
            watchdog.cancel()
        }
    }

    /** The user pressed Refresh: unreachable servers may be tried again. Refusals stay. */
    fun refresh() = backoff.clear()

    /**
     * Waits for [signIn]. A caller cancelled before any secret went out cancels it; after that the
     * sign-in finishes on its own, so its outcome is known before the next attempt.
     */
    private suspend fun awaitSignIn(id: String, signIn: SignIn) {
        try {
            signIn.job.await()
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) {
                if (!sessions.signingIn(id)) signIn.job.cancel()
                throw e
            }
            // The sign-in itself was cancelled (interrupt, invalidate): no session, try later.
            throw SessionChanged()
        }
    }

    /**
     * Session settings changed without changing the identity (host key, CA, signing …). Drops
     * the connection's sessions and stops its in-flight fetch, which re-queues. A sign-in that
     * has already sent its secret is left to finish so its real outcome is recorded (no false
     * refusal, no second send of the same secret); its session is dropped afterwards. One that
     * has not is cancelled.
     */
    fun reconnect(connectionId: String) {
        backoff.forget(connectionId)
        val signIn = signIns[connectionId]
        if (signIn != null && sessions.signingIn(connectionId)) {
            signIn.stale = true
        } else {
            signIn?.job?.cancel(CancellationException("Connection settings changed"))
            sessions.invalidate(connectionId)
        }
        stopFetch(connectionId)
    }

    /** Stops [connectionId]'s in-flight fetch and sign-in, if any (delete or re-point); the fetch re-queues. */
    fun interrupt(connectionId: String) {
        signIns[connectionId]?.job?.cancel(CancellationException("Connection changed"))
        stopFetch(connectionId)
    }

    private fun stopFetch(connectionId: String) {
        running[connectionId]?.let {
            it.interrupted = true
            it.job.cancel(CancellationException("Connection settings changed"))
        }
    }

    /** Drops state for a deleted or re-pointed connection (its credential key changes anyway). */
    fun forget(connectionId: String) {
        refused.remove(connectionId)
        backoff.forget(connectionId)
    }

    /** After a fetch failed: an inline re-sign-in that sent its secret was refused; one that never connected backs off. */
    private fun recordFailure(id: String, key: String, e: Exception) {
        if (beforeAuth(e)) backoff.failed(id, key, e)
        else if (sessions.signingIn(id)) refused[id] = key
    }

    /** After a background sign-in that started with [key] failed. */
    private fun recordSignInFailure(id: String, key: String, e: Throwable, stale: Boolean) {
        val error = (e as? FsException)?.error
        when {
            error == FsError.INVALID -> Unit // the identity changed under the sign-in: never a refusal
            error == FsError.AUTH || (sessions.signingIn(id) && !beforeAuth(e)) -> refused[id] = key
            e is Exception && e !is CancellationException && !stale -> backoff.failed(id, key, e)
        }
    }

    companion object {
        /** App-wide concurrent thumbnail sign-ins. */
        const val MAX_SIGN_INS = 2

        /** A little over the transports' own 15 s connect timeouts. */
        const val CONNECT_MILLIS = 20_000L

        const val SIGN_IN_WAIT_MILLIS = 60_000L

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
