// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPEngine
import java.io.IOException
import java.util.IdentityHashMap

/** Only selected by the new opening overload. Actual typed local resources, not witness
 * authority. Throwing opaque allocation stays UNKNOWN even if other cleanup succeeds. */
internal class SftpOwnedResources(private val socket: OwnedSshSocket) {
    private enum class Role { SSH, SESSION, SUBSYSTEM, ENGINE, CLIENT }
    private enum class Status { ALLOCATING, CAPTURED, STARTED, CONFIRMED, UNKNOWN }
    private class Entry(val role: Role) {
        var actual: Any? = null
        var close: (() -> Unit)? = null
        var alias: Entry? = null
        var status = Status.ALLOCATING
    }
    data class Facts(val slots: Int, val unknown: Int, val allocating: Int, val fenced: Boolean)
    private val lock = Any()
    private val entries = ArrayList<Entry>(8)
    private val identities = IdentityHashMap<Any, Entry>()
    private var fenced = false
    private var owner: SftpOwnedState? = null
    /** Bind only this ledger's actual final state; no caller boolean grants cleanup. */
    internal fun bindOwner(actual: SftpOwnedState) = synchronized(lock) {
        check(owner == null && actual.resources === this && actual.socket === socket)
        owner = actual
    }
    private var firstFailure: Throwable? = null
    private fun reserve(role: Role): Entry = synchronized(lock) {
        if (fenced || entries.size >= 8 || entries.any { it.role == role }) throw IOException("SFTP resource admission refused")
        Entry(role).also { entries.add(it) }
    }
    private fun <T : Any> allocate(role: Role, producer: () -> T, closer: (T) -> Unit): T {
        val slot = reserve(role)
        try {
            val actual = producer()
            synchronized(lock) {
                slot.actual = actual // BEFORE wrapper/getter/callback, even if close was requested
                val prior = identities[actual]
                if (prior != null) slot.alias = prior
                else { identities[actual] = slot; slot.close = { closer(actual) } }
                slot.status = Status.CAPTURED
            }
            return actual
        } catch (primary: Throwable) {
            synchronized(lock) { slot.status = Status.UNKNOWN; if (firstFailure == null) firstFailure = primary }
            throw primary
        }
    }
    fun ssh(producer: () -> SSHClient): SSHClient = allocate(Role.SSH, producer) { it.close() }
    fun session(producer: () -> Session): Session = allocate(Role.SESSION, producer) { it.close() }
    fun subsystem(producer: () -> Session.Subsystem): Session.Subsystem = allocate(Role.SUBSYSTEM, producer) { it.close() }
    fun engine(producer: () -> OwnedSftpEngine): OwnedSftpEngine = allocate(Role.ENGINE, producer) { it.disposeFromOwner() }
    fun client(engine: OwnedSftpEngine, producer: () -> SFTPClient): SFTPClient {
        synchronized(lock) { check(identities[engine]?.role == Role.ENGINE) }
        val actual = allocate(Role.CLIENT, producer) { /* no duplicate composite close */ }
        val slot = synchronized(lock) { checkNotNull(identities[actual]) }
        try {
            check(actual.sftpEngine === engine) // actual was captured BEFORE this getter
            synchronized(lock) { slot.alias = checkNotNull(identities[engine]); slot.close = null }
        } catch (primary: Throwable) {
            synchronized(lock) { slot.status = Status.UNKNOWN; if (firstFailure == null) firstFailure = primary }
            throw primary
        }
        return actual
    }
    fun facts(): Facts = synchronized(lock) { Facts(entries.size, entries.count { it.status == Status.UNKNOWN },
        entries.count { it.status == Status.ALLOCATING }, fenced) }
    fun primaryFailure(): Throwable? = synchronized(lock) { firstFailure }
    private fun closeEntry(entry: Entry) {
        val alias = synchronized(lock) { entry.alias }
        if (alias != null) { closeEntry(alias); return }
        val action = synchronized(lock) {
            when (entry.status) {
                Status.CONFIRMED -> return // historical known result, never a new confirmation
                Status.CAPTURED -> { entry.status = Status.STARTED; checkNotNull(entry.close) }
                else -> throw IOException("SFTP resource remains held")
            }
        }
        try { action(); synchronized(lock) { entry.status = Status.CONFIRMED } }
        catch (primary: Throwable) {
            synchronized(lock) { entry.status = Status.UNKNOWN; if (firstFailure == null) firstFailure = primary }
            throw primary
        }
    }
    /** Wrapper close before the actual owner cleanup phase cannot dispose a shared channel. */
    fun closeCaptured(actual: Any) {
        val entry = synchronized(lock) {
            if (!fenced || !socket.rawCloseConfirmed()) null
            else identities[actual] ?: throw IOException("SFTP foreign resource")
        }
        if (entry == null) {
            // A library caller can hold its own channel lock here. Revoke and signal
            // the actual owner outside our monitor; never wait for raw close/calls.
            socket.revokeOutput()
            synchronized(lock) { owner }?.requestClose()
            throw IOException("SFTP resource cleanup not admitted")
        }
        closeEntry(entry)
    }
    /** State calls only after constructing/call/output/lost-result settlement. No IO under lock.
     * Failure does not skip OTHER unattempted resources and never retries an uncertain one. */
    fun closeAll() {
        socket.revokeOutput()
        check(socket.rawCloseConfirmed() && socket.nativeOutputCalls() == 0)
        val order = synchronized(lock) {
            fenced = true
            if (entries.any { it.status == Status.ALLOCATING }) {
                val failure = IOException("SFTP allocation producer unsettled")
                if (firstFailure == null) firstFailure = failure
                throw failure
            }
            entries.sortedBy { when (it.role) { Role.ENGINE -> 0; Role.CLIENT -> 1; Role.SUBSYSTEM -> 2; Role.SESSION -> 3; Role.SSH -> 4 } }
        }
        var failed = false
        for (entry in order) {
            try { closeEntry(entry) } catch (_: Throwable) { failed = true }
        }
        if (failed || synchronized(lock) { firstFailure != null }) throw IOException("SFTP resource cleanup held")
    }
}

/** Public/protected SSHJ API only. All future init starts fenced before owner close.
 * The actual reader is interrupted and joined even when engine.close skips those steps.
 * Join establishes this local reader's settlement, never remote process death. */
internal class OwnedSftpEngine(factory: net.schmizz.sshj.connection.channel.direct.SessionFactory,
    private val resources: SftpOwnedResources) : SFTPEngine(factory) {
    private val lifecycle = Any()
    private var starts = 0
    private var started = false
    private var closing = false
    override fun init(version: Int): SFTPEngine {
        synchronized(lifecycle) { check(!closing && !started); started = true; starts++ }
        try { return super.init(version) }
        finally { synchronized(lifecycle) { starts-- } }
    }
    override fun close() = resources.closeCaptured(this)
    internal fun disposeFromOwner() {
        synchronized(lifecycle) { closing = true; check(starts == 0) { "SFTP init producer unsettled" } }
        var failure: Throwable? = null
        try { super.close() } catch (primary: Throwable) { failure = primary }
        // Also covers super.close throwing before interrupt. Never infer settlement from
        // isAlive alone: join is mandatory, and no new init can be admitted after the fence.
        try { settleReaderAfterFence() } catch (primary: Throwable) { if (failure == null) failure = primary }
        failure?.let { throw it }
    }
    /** Joins the same actual reader without retrying any resource close or changing a
     * ledger outcome. Also permits explicit owned-test teardown after releasing input. */
    internal fun settleReaderAfterFence() {
        synchronized(lifecycle) { check(closing && starts == 0) }
        reader.interrupt()
        reader.join(250)
        if (reader.isAlive) throw IOException("SFTP reader settlement held")
    }
}
