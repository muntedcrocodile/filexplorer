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
import net.schmizz.sshj.common.DisconnectReason
import net.schmizz.sshj.common.SSHException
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

/** The server answered about the file itself, so it accepted the sign-in. */
private val FILE_ERRORS = setOf(FsError.NOT_FOUND, FsError.NOT_DIRECTORY, FsError.IS_DIRECTORY)

/** Which session a [ThumbSessions.signIn] is working with. */
enum class SignInSession { NONE, NEW, REUSED }

/** The session operations thumbnails need, as a seam over the store and a prompt-free pool. */
interface ThumbSessions {
    /** [location]'s fingerprint is present and equals the saved connection's current one. */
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

    /**
     * A fetch of [location] could be the first to send a secret: no idle thumbnail session is open,
     * or the open one has not had its password accepted yet (WebDAV with an anonymous base folder).
     */
    fun needsSignIn(location: Location.Remote): Boolean = false

    /**
     * Blocking. Opens a session for [location] and leaves it idle for the next fetch. A server that
     * did not ask for the password yet gets the chance to on [location]'s own path. [onSession]
     * reports the session once there is one, so a later failure is about that path's lookup, and
     * [SignInSession.NONE] when it turned out to be lost and another is being opened.
     */
    fun signIn(location: Location.Remote, onSession: (SignInSession) -> Unit = {}) {}

    /**
     * A saved secret went out for [connectionId] in this attempt (WebDAV: a request carried it;
     * otherwise it was handed to the sign-in) and nothing has succeeded yet: the auth phase has started.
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
    /** Connection id -> credential key its latest [signIn] ran with. */
    private val signedInWith = ConcurrentHashMap<String, String>()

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
        // As in signIn: no second connection once the password went out and nothing accepted it.
        pool.input(location, retry = true, reconnect = { !signingIn(location.connectionId) }) { it.openInput(location.path, offset) }
            .also { credentials?.settled(location.connectionId) }

    override fun invalidate(connectionId: String) = pool.invalidate(connectionId)

    override fun beginAttempt(connectionId: String) {
        credentials?.settled(connectionId)
    }

    override fun needsSignIn(location: Location.Remote) =
        pool.current(location.connectionId) == null || credentials?.unproven(location.connectionId) == true

    override fun signIn(location: Location.Remote, onSession: (SignInSession) -> Unit) {
        val id = location.connectionId
        // An idle session whose password was never accepted may hold one the user has since replaced.
        val key = credentialKey(location)
        if (key != null && signedInWith.put(id, key) != key) pool.invalidate(id)
        val reused = pool.current(id) != null
        try {
            openAndProve(location) { onSession(if (reused) SignInSession.REUSED else SignInSession.NEW) }
        } catch (e: FsException) {
            // The server may have closed the idle session: reconnect once. Never after the password
            // went out, or a server that drops the connection on a wrong one would get it twice.
            // An unreachable server is not asked again either.
            if (!reused || e.error != FsError.DISCONNECTED || credentials?.signingIn(id) == true ||
                PoolIdleSessionBorrower.beforeAuth(e)) throw e
            onSession(SignInSession.NONE)
            openAndProve(location) { onSession(SignInSession.NEW) }
        }
    }

    private fun openAndProve(location: Location.Remote, onOpen: () -> Unit) {
        val id = location.connectionId
        pool.use(location, retry = false) { session ->
            onOpen()
            // WebDAV sends the password only when a path asks for it. Let that happen here, where a
            // scrolled-away tile cannot cut it short, and not in the tile's own fetch.
            if (credentials?.unproven(id) == true) {
                try {
                    session.stat(location.path)
                } catch (e: FsException) {
                    // The server answered about the file itself: the password, if sent, got through.
                    if (e.error in FILE_ERRORS) credentials.settled(id)
                    throw e
                }
            }
        }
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
 * Prompt-free borrowing for thumbnails.
 *
 * - A location with no fingerprint, or one that no longer matches the saved profile, gets null
 *   (Icon) without any network I/O; so does a connection with nothing usable saved
 *   ([ThumbSessions.canSignIn]).
 * - A session may be opened, but only with secrets the store already holds for this identity and
 *   a pinned host key ([PromptFreeCredentials]). When the server refuses the sign-in (AUTH), or the
 *   attempt fails in any way once a secret has gone out (a disconnect after a wrong password,
 *   MaxAuthTries, an account lockout reported as a connection error, a timeout), that connection
 *   gets no further sign-in attempt until its credential key changes (credential edit, sign-in,
 *   forget, or endpoint change). No timer, and Refresh does not reset it, so a rejected secret is
 *   never retried on its own (no lockout or fail2ban from thumbnails). A failure before
 *   the auth phase (DNS, TCP connect, a bad certificate or host key) stays retryable, but not at once:
 *   [ConnectBackoff] fails the connection's other tiles without connecting for a short while,
 *   until Refresh ([refresh]) or a changed credential key. The same goes for a WebDAV lookup on
 *   a session that is already open, but only when the server cannot be reached or stops
 *   answering: an answer about one path says nothing about the others.
 * - Sign-in runs on its own, outside the fetch slots, at most [MAX_SIGN_INS] app-wide, bounded
 *   by [signInMillis], and by the shorter [connectMillis] unless a secret is then waiting for its
 *   answer, so an offline or silent server frees its slot soon. Waiting for a slot is bounded by
 *   [signInWaitMillis] and records nothing. Its outcome is keyed on the credential
 *   revision and fingerprint captured when it starts. A tile cancelled (scrolled away,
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
    /**
     * Bound on a sign-in with no secret waiting for an answer: DNS, TCP connect, key exchange, and
     * for WebDAV the requests it sends before the server asks for the password.
     */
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
                    if (e is FsException && (e.error == FsError.INVALID || e.error == FsError.AUTH && !beforeAuth(e))) return@withPermit null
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
                // AUTH: the server refused what is saved, or sign-in would need the user. Not a
                // certificate or host key failure, which comes before anything is sent.
                if (e.error == FsError.AUTH && (sessions.signingIn(id) || !beforeAuth(e))) {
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
     * timeout or a late cancel) is a refusal; other failures may start the [ConnectBackoff].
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
                var session = SignInSession.NONE
                try {
                    withTimeout(signInMillis) {
                        sessions.beginAttempt(id)
                        key = sessions.credentialKey(target)
                            ?: throw FsException(FsError.INVALID, "The connection no longer exists")
                        connectBounded(id) {
                            withRemoteCancellation {
                                try {
                                    sessions.signIn(target) { session = it }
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
                    key?.let { recordSignInFailure(id, it, failure, self.stale, session) }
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
     * Runs a sign-in, stopping it with [ThumbFetchTimeout] when no secret is waiting for its answer
     * after [connectMillis]. That holds for WebDAV too, up to the request that carries the
     * password: until then no password is at stake.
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

    /** After a fetch failed: an inline re-sign-in that sent its secret was refused; an unreachable server backs off. */
    private fun recordFailure(id: String, key: String, e: Exception) {
        // The secret first: a server may take it, drop the connection and refuse the next one.
        if (sessions.signingIn(id)) refused[id] = key
        else if (beforeAuth(e)) backoff.failed(id, key, e)
    }

    /**
     * After a background sign-in that started with [key] failed. When no session could be opened,
     * no tile of the connection can load, whatever the reason. Once there was a [session], only the
     * lookup of one tile's path failed, which holds the others back only if the server is not there.
     * Silence on a reused session doesn't show that: the network may have dropped its connection,
     * and the next tile opens a new one.
     */
    private fun recordSignInFailure(id: String, key: String, e: Throwable, stale: Boolean, session: SignInSession) {
        val error = (e as? FsException)?.error
        when {
            error == FsError.INVALID -> Unit // the identity changed under the sign-in: never a refusal
            // A certificate or host key failure is an AUTH error too, but comes before anything is sent.
            sessions.signingIn(id) || (error == FsError.AUTH && !beforeAuth(e)) -> refused[id] = key
            e !is Exception || e is CancellationException || stale -> Unit
            session == SignInSession.NONE || beforeAuth(e) ||
                (e is ThumbFetchTimeout && session == SignInSession.NEW) -> backoff.failed(id, key, e)
        }
    }

    companion object {
        /** App-wide concurrent thumbnail sign-ins. */
        const val MAX_SIGN_INS = 2

        /** A little over the transports' own 15 s connect timeouts. */
        const val CONNECT_MILLIS = 20_000L

        const val SIGN_IN_WAIT_MILLIS = 60_000L

        /**
         * The server could not be reached or is not the expected one: name lookup, TCP connect, the
         * TLS handshake or the check of the SSH host key failed. An
         * earlier request of the same attempt may still have carried the password, so check
         * [ThumbSessions.signingIn] first.
         */
        fun beforeAuth(e: Throwable): Boolean {
            var t: Throwable? = e
            var depth = 0
            while (t != null && depth++ < 16) {
                when (t) {
                    is UnknownHostException, is ConnectException, is NoRouteToHostException,
                    is PortUnreachableException, is SSLHandshakeException, is SSLPeerUnverifiedException,
                    is CertificateException -> return true
                    is SSHException -> if (t.disconnectReason == DisconnectReason.HOST_KEY_NOT_VERIFIABLE) return true
                    is SocketTimeoutException -> if (t.message?.contains("connect", ignoreCase = true) == true) return true
                }
                t = t.cause?.takeIf { it !== t }
            }
            return false
        }
    }

    private suspend fun <T> interruptible(id: String, block: suspend () -> T): T = coroutineScope {
        // Starts at await, once stopFetch can find it.
        val work = async(start = CoroutineStart.LAZY) { block() }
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
