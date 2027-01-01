// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import java.io.Closeable
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Whether the connection was lost, also if a later failure hides that. */
internal fun Throwable.lostConnection(): Boolean = (this is FsException && error == FsError.DISCONNECTED) ||
    cause?.lostConnection() == true || suppressed.any { it.lostConnection() }

/**
 * At most one idle session per profile. A borrower owns its socket exclusively until
 * release, so cancellation can interrupt I/O without breaking another operation.
 * No network operation or user prompt holds the pool monitor.
 */
class SessionPool(
    private val lookup: (String) -> Connection?,
    private val credentials: RemoteCredentials,
    private val idleMillis: Long = 3 * 60_000L,
    scheduleReaper: Boolean = true,
    private val opener: ((Connection) -> ProtocolSession)? = null,
) {
    private class Slot(val connection: Connection, val session: ProtocolSession) {
        var lastUsed = System.nanoTime()
        @Volatile var retired = false
    }

    private val idle = mutableMapOf<String, Slot>()
    private val active = mutableSetOf<Slot>()
    private val opening = mutableMapOf<RemoteCancellation, Connection>()
    private var stopped = false
    private val reaper = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "remote-idle").apply { isDaemon = true } }

    init {
        val period = (idleMillis / 4).coerceIn(1_000, 30_000)
        if (scheduleReaper) reaper.scheduleWithFixedDelay({ closeIdle() }, period, period, TimeUnit.MILLISECONDS)
    }

    fun connection(id: String): Connection =
        lookup(id) ?: throw FsException(FsError.NOT_FOUND, "This saved connection no longer exists")

    private fun checked(location: Location.Remote): Connection {
        val conn = connection(location.connectionId)
        if (location.fingerprint != conn.fingerprint) throw FsException(FsError.INVALID,
            "This remote address is unavailable. Reopen the saved connection and select the location again.")
        if (conn.protocol == Protocol.SMB) SmbSession.smbPath(location.path)
        return conn
    }

    /** Opens a fresh session outside the pool. Caller owns it. */
    fun openSession(conn: Connection, creds: RemoteCredentials = credentials): ProtocolSession = when (conn.protocol) {
        Protocol.SFTP -> {
            val sockets = RemoteSockets()
            val hook = RemoteCancellation.current?.onCancel(sockets::close)
            try { SftpSession(conn, Ssh.connect(conn, creds, sockets)) }
            catch (e: Throwable) { sockets.close(); throw e }
            finally { hook?.close() }
        }
        Protocol.SMB -> LocalNetwork.connecting(conn) { SmbSession.open(conn, creds) }
        Protocol.WEBDAV -> {
            // WebDAV asks for the password before it connects.
            val login = OneAttempt(creds.forAttempt())
            LocalNetwork.connecting(conn) { WebDavSession.open(conn, login) }
        }
    }

    private fun Slot.dispose() { runCatching { session.close() } }

    private fun acquire(location: Location.Remote): Slot {
        RemoteCancellation.current?.check()
        val setup = RemoteCancellation(parent = RemoteCancellation.current)
        val old: Slot?
        val conn: Connection
        synchronized(this) {
            check(!stopped)
            conn = checked(location)
            old = idle.remove(conn.id)
            if (old != null && old.connection.sessionGeneration === conn.sessionGeneration && old.session.alive) {
                active.add(old)
                return old
            }
            opening[setup] = conn
        }
        old?.dispose()
        val hook = RemoteCancellation.current?.onCancel(setup::cancel)
        try {
            val session = setup.run { opener?.invoke(conn) ?: openSession(conn) }
            val slot = Slot(conn, session)
            try {
                synchronized(this) {
                    if (opening.remove(setup) == null || conn.sessionGeneration !== checked(location).sessionGeneration) {
                        throw FsException(FsError.DISCONNECTED, "Connection changed during sign-in")
                    }
                    setup.check()
                    active.add(slot)
                }
                return slot
            } catch (e: Throwable) {
                slot.dispose()
                throw e
            }
        } finally {
            hook?.close()
            synchronized(this) { opening.remove(setup) }
        }
    }

    /** Owns [shelter], if any, which decides what may abort the session instead of the job's scope. */
    private inner class Lease(val slot: Slot, private val shelter: RemoteCancellation?) : Closeable {
        private val released = AtomicBoolean()
        private val cancellation = shelter ?: RemoteCancellation.current
        private val hook = cancellation?.onCancel {
            // Fence late callbacks from an earlier borrower before returning a slot to idle.
            synchronized(this) {
                if (!released.get()) {
                    slot.retired = true
                    slot.session.abort()
                }
            }
        }

        fun check() = cancellation?.check()

        /** Nested calls and waits see the shelter too, so they are not refused halfway. */
        fun <T> run(block: (Lease) -> T): T = if (shelter == null) block(this) else shelter.run { block(this) }

        override fun close() {
            synchronized(this) { if (!released.compareAndSet(false, true)) return }
            hook?.close()
            shelter?.leave()
            val discard = synchronized(this@SessionPool) {
                active.remove(slot)
                if (slot.retired || !slot.session.alive || idle.containsKey(slot.connection.id)) true
                else {
                    slot.lastUsed = System.nanoTime()
                    idle[slot.connection.id] = slot
                    false
                }
            }
            if (discard) slot.dispose()
        }
    }

    @Synchronized fun current(id: String): ProtocolSession? = idle[id]?.session?.takeIf { it.alive }

    /** Without a session nothing has been sent, so a job can wait here for the permission and go on. */
    private fun acquireOrWait(location: Location.Remote): Slot {
        while (true) {
            try {
                return acquire(location)
            } catch (e: FsException) {
                val pause = e.cause as? LocalNetworkPause ?: throw e
                if (RemoteCancellation.current?.waitedFor(pause) != true) throw e
            }
        }
    }

    private fun openLease(location: Location.Remote, critical: Boolean): Lease {
        val scope = RemoteCancellation.current
        // After Cancel only the job's cleanup still gets here. Its sign-in is sheltered as well.
        val cleanup = if (scope?.unwinding == true) scope.shelter() else null
        val slot = try {
            if (cleanup == null) acquireOrWait(location) else cleanup.run { acquire(location) }
        } catch (e: Throwable) {
            cleanup?.leave()
            throw e
        }
        try {
            return Lease(slot, cleanup ?: if (critical) scope?.shelter() else null)
        } catch (e: Throwable) {
            Lease(slot, null).close()
            throw e
        }
    }

    private fun <T> borrow(
        location: Location.Remote, retry: Boolean, critical: Boolean = false, reconnect: () -> Boolean = { true }, block: (Lease) -> T,
    ): T {
        var mayRetry = retry
        while (true) {
            val lease = openLease(location, critical)
            try {
                lease.check()
                return lease.run(block)
            } catch (e: Throwable) {
                val disconnected = e is FsException && e.error == FsError.DISCONNECTED
                // A publisher's own error can hide the loss, and the session may not know yet that it is dead.
                if (e.lostConnection()) lease.slot.retired = true
                lease.close()
                if (e is FsException && e.cause is WebDavSession.RecoveryRequired) throw e
                lease.check()
                // A block would stop the next connection too, and the user may just have refused.
                if (!mayRetry || !disconnected || (e as FsException).cause is LocalNetworkPause || !reconnect()) {
                    // WebDAV also connects in the middle of a session.
                    throw (e as? FsException)?.let { LocalNetwork.blocked(lease.slot.connection, it) } ?: e
                }
                mayRetry = false
            }
        }
    }

    /** Cancelling a job does not abort a [critical] use, which must finish or undo its own steps. */
    fun <T> use(location: Location.Remote, retry: Boolean = true, critical: Boolean = false, block: (ProtocolSession) -> T): T =
        borrow(location, retry, critical) { lease -> block(lease.slot.session).also { lease.close() } }

    /** With [retry], a lost connection is opened again once, if [reconnect] still allows it by then. */
    fun input(
        location: Location.Remote, retry: Boolean, reconnect: () -> Boolean = { true }, open: (ProtocolSession) -> InputStream,
    ): InputStream =
        borrow(location, retry, reconnect = reconnect) { lease ->
            object : FilterInputStream(open(lease.slot.session)) {
                private val closed = AtomicBoolean()
                override fun close() {
                    if (closed.compareAndSet(false, true)) lease.use { super.close() }
                }
            }
        }

    fun output(location: Location.Remote, open: (ProtocolSession) -> OutputStream): OutputStream =
        borrow(location, false) { lease ->
            object : FilterOutputStream(open(lease.slot.session)) {
                private val closed = AtomicBoolean()
                override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
                override fun close() {
                    if (closed.compareAndSet(false, true)) lease.use { out.close() }
                }
            }
        }

    fun invalidate(id: String) = retire(id)

    /** A post-publication callback must leave borrowers of the new profile alone. */
    internal fun invalidate(previous: Connection) = retire(previous.id, previous.sessionGeneration)

    private fun retire(id: String? = null, generation: Any? = null) {
        fun matches(conn: Connection) = (id == null || conn.id == id) &&
            (generation == null || conn.sessionGeneration === generation)
        val detached: List<Slot>
        val pending: List<RemoteCancellation>
        synchronized(this) {
            active.filter { matches(it.connection) }.forEach { it.retired = true }
            detached = idle.filterValues { matches(it.connection) }.keys.mapNotNull(idle::remove)
            pending = opening.filterValues(::matches).keys.toList()
            pending.forEach(opening::remove)
        }
        pending.forEach { it.cancel() }
        detached.forEach { it.dispose() }
    }

    fun closeIdle() {
        val detached = synchronized(this) {
            val now = System.nanoTime()
            idle.filterValues {
                now - it.lastUsed >= TimeUnit.MILLISECONDS.toNanos(idleMillis) || !it.session.alive
            }.keys.mapNotNull(idle::remove)
        }
        detached.forEach { it.dispose() }
    }

    fun closeAll() = retire()

    fun shutdown() {
        synchronized(this) { stopped = true }
        closeAll()
        reaper.shutdownNow()
    }
}
