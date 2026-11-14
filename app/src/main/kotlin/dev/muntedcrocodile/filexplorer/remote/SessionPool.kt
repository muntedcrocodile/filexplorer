// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * One live session per connection, opened on demand, reopened after a lost connection, and
 * closed after [idleMillis] without use (never while a stream is open).
 */
class SessionPool(
    private val lookup: (String) -> Connection?,
    private val credentials: RemoteCredentials,
    private val idleMillis: Long = 3 * 60_000L,
) {
    private class Slot(val session: ProtocolSession) {
        @Volatile var lastUsed = System.currentTimeMillis()
        val users = AtomicInteger()
    }

    private val slots = ConcurrentHashMap<String, Slot>()
    private val locks = ConcurrentHashMap<String, Any>()
    private val reaper = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "remote-idle").apply { isDaemon = true } }

    init {
        val period = (idleMillis / 4).coerceIn(1_000, 30_000)
        reaper.scheduleWithFixedDelay({ closeIdle() }, period, period, TimeUnit.MILLISECONDS)
    }

    fun connection(id: String): Connection =
        lookup(id) ?: throw FsException(FsError.NOT_FOUND, "This saved connection no longer exists")

    /** Opens a fresh session for [conn] outside the pool (used by tests and "Test connection"). */
    fun openSession(conn: Connection, creds: RemoteCredentials = credentials): ProtocolSession = when (conn.protocol) {
        Protocol.SFTP -> SftpSession(conn, Ssh.connect(conn, creds))
        Protocol.SMB -> SmbSession.open(conn, creds)
        Protocol.WEBDAV -> WebDavSession.open(conn, creds)
    }

    private fun acquire(id: String): Slot {
        synchronized(locks.getOrPut(id) { Any() }) {
            val existing = slots[id]
            if (existing != null) {
                if (existing.session.alive) { existing.users.incrementAndGet(); return existing }
                slots.remove(id, existing)
                if (existing.users.get() == 0) runCatching { existing.session.close() }
            }
            val slot = Slot(openSession(connection(id)))
            slot.users.incrementAndGet()
            slots[id] = slot
            return slot
        }
    }

    private fun release(slot: Slot) {
        slot.lastUsed = System.currentTimeMillis()
        slot.users.decrementAndGet()
    }

    private fun drop(id: String, slot: Slot) {
        if (slots.remove(id, slot)) runCatching { slot.session.close() }
    }

    /** The live session if one is open, without connecting. */
    fun current(id: String): ProtocolSession? = slots[id]?.session?.takeIf { it.alive }

    /**
     * Runs [block] on the connection's session. When the connection turns out to be lost and
     * [retry] is true (safe, repeatable operations), reconnects once and runs it again.
     */
    fun <T> use(id: String, retry: Boolean = true, block: (ProtocolSession) -> T): T {
        val slot = acquire(id)
        try {
            return block(slot.session)
        } catch (e: FsException) {
            if (e.error != FsError.DISCONNECTED) throw e
            drop(id, slot)
            if (!retry) throw e
        } finally {
            release(slot)
        }
        val again = acquire(id)
        try {
            return block(again.session)
        } catch (e: FsException) {
            if (e.error == FsError.DISCONNECTED) drop(id, again)
            throw e
        } finally {
            release(again)
        }
    }

    /** Opens a stream that keeps the session from idling out until the stream is closed. */
    fun input(id: String, retry: Boolean, open: (ProtocolSession) -> InputStream): InputStream {
        val slot = acquireFor(id, retry) { open(it) }
        val (s, stream) = slot
        val released = AtomicBoolean()
        return object : FilterInputStream(stream) {
            override fun close() { try { super.close() } finally { if (released.compareAndSet(false, true)) release(s) } }
        }
    }

    fun output(id: String, open: (ProtocolSession) -> OutputStream): OutputStream {
        val (s, stream) = acquireFor(id, retry = false) { open(it) }
        val released = AtomicBoolean()
        return object : FilterOutputStream(stream) {
            override fun write(b: ByteArray, off: Int, len: Int) = stream.write(b, off, len)
            override fun close() { try { stream.close() } finally { if (released.compareAndSet(false, true)) release(s) } }
        }
    }

    private fun <S> acquireFor(id: String, retry: Boolean, open: (ProtocolSession) -> S): Pair<Slot, S> {
        var slot = acquire(id)
        try {
            return slot to open(slot.session)
        } catch (e: FsException) {
            release(slot)
            if (e.error != FsError.DISCONNECTED) throw e
            drop(id, slot)
            if (!retry) throw e
        } catch (e: Throwable) {
            release(slot)
            throw e
        }
        slot = acquire(id)
        try {
            return slot to open(slot.session)
        } catch (e: Throwable) {
            release(slot)
            throw e
        }
    }

    /** Closes the connection's session (after a settings change or deletion). Open streams finish on their own. */
    fun invalidate(id: String) {
        slots.remove(id)?.let { slot -> if (slot.users.get() == 0) runCatching { slot.session.close() } }
    }

    fun closeIdle() {
        val now = System.currentTimeMillis()
        for ((id, slot) in slots) {
            if (slot.users.get() == 0 && now - slot.lastUsed > idleMillis) drop(id, slot)
            else if (!slot.session.alive && slot.users.get() == 0) drop(id, slot)
        }
    }

    fun closeAll() {
        for ((id, slot) in slots) drop(id, slot)
    }

    fun shutdown() {
        closeAll()
        reaper.shutdownNow()
    }
}
