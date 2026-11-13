// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.negativeRetirementContext
import kotlinx.coroutines.*
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.sftp.Response
import java.io.IOException
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resumeWithException

/** LOCAL custody only. No remote close, request outcome, namespace or file evidence. */
internal data class SftpLocalDisposition(
    val phase: Phase,
    val rawClose: OwnedSshSocket.RawClose,
    val admittedCalls: Int,
    val nativeOutputCalls: Int,
    val heldResults: Int,
    val cleanupComplete: Boolean,
) {
    enum class Phase { OPEN, CLOSE_REQUESTED, AWAITING_CALLS, FINALIZING, HELD, RETIRED }
    val retired: Boolean get() = phase == Phase.RETIRED
}

/** Caller retains this registry for the backend lifetime. Capacity is reserved before any
 * socket/connection allocation. UNKNOWN/failed retirement is non-evicting. Registration
 * is pure; the optional diagnostic callback runs outside every registry/IO/state lock. */
internal class SftpOwnedCustody internal constructor(
    private val limit: Int,
    private val sockets: () -> OwnedSshSocket,
    private val unconfirmed: (SftpConnection, SftpLocalDisposition) -> Unit,
) {
    constructor(unconfirmed: (SftpConnection, SftpLocalDisposition) -> Unit = { _, _ -> }) :
        this(64, ::OwnedSshSocket, unconfirmed)
    init { require(limit in 1..64) }
    private val lock = Any()
    private val entries = IdentityHashMap<Reservation, Reservation>()

    internal inner class Reservation {
        internal var actual: SftpConnection? = null
            private set
        fun attach(connection: SftpConnection) = synchronized(lock) {
            check(entries[this] === this && actual == null)
            actual = connection
        }
        fun held(disposition: SftpLocalDisposition) {
            val connection = synchronized(lock) { check(entries[this] === this); checkNotNull(actual) }
            unconfirmed(connection, disposition)
        }
        fun retire() { synchronized(lock) { check(entries.remove(this) === this) } }
    }
    internal sealed interface OpeningAdmission {
        class Admitted(val reservation: SftpOwnedCustody.Reservation) : OpeningAdmission
        data object Full : OpeningAdmission
    }
    internal fun reserveForOpening(): OpeningAdmission = synchronized(lock) {
        if (entries.size >= limit) OpeningAdmission.Full
        else OpeningAdmission.Admitted(Reservation().also { entries[it] = it })
    }
    internal fun reserve(): Reservation = synchronized(lock) {
        if (entries.size >= limit) throw IOException("Owned SFTP custody capacity")
        Reservation().also { entries[it] = it }
    }
    internal fun socket(): OwnedSshSocket = sockets() // no registry lock/callback
    fun connections(): List<SftpConnection> = synchronized(lock) { entries.values.mapNotNull { it.actual } }
    fun reservedCount(): Int = synchronized(lock) { entries.size }
}

/** Owns the actual calls even after coroutine cancellation. No task scope is cancelled by
 * the consumer: late OPEN values remain here until actual local disposal/held refusal.
 * Closing is a request; only awaitRetirement's result describes actual settlement. */
internal class SftpOwnedState(val socket: OwnedSshSocket, internal val resources: SftpOwnedResources? = null) {
    init { resources?.bindOwner(this) } // Pure reference capture, never an early callback.
    private val lock = Any()
    private val settled = CompletableDeferred<SftpLocalDisposition>()
    private var requested = false
    private var rawSettled = false
    private var constructing = true
    private var active = 0
    private var finalizing = false
    private var cleanupComplete = false
    private var failed = false
    private var retired = false
    private var heldNotified = false
    private val lost = IdentityHashMap<AutoCloseable, AutoCloseable>()
    private var cleanup: () -> Unit = {}
    private var onHeld: (SftpLocalDisposition) -> Unit = {}
    private var onRetired: () -> Unit = {}
    private val running = ThreadLocal<Boolean>()
    private val callProducer = ThreadLocal<CoroutineContext?>()
    internal fun callbackContext():CoroutineContext {
        requireAdmittedCall()
        return callProducer.get()?:EmptyCoroutineContext
    }
    fun requireAdmittedCall() { check(running.get() == true) { "Owned SFTP requires registered IO" } }

    fun configured(cleanup: () -> Unit, held: (SftpLocalDisposition) -> Unit, retired: () -> Unit) {
        synchronized(lock) {
            check(constructing)
            this.cleanup = cleanup; onHeld = held; onRetired = retired; constructing = false
        }
        maybeFinalize()
    }
    fun constructionFailed(held: (SftpLocalDisposition) -> Unit, retired: () -> Unit) {
        synchronized(lock) { onHeld = held; onRetired = retired; constructing = false }
        requestClose()
        maybeFinalize() // a registered connection may have been closed during construction
    }
    fun closing(): Boolean = synchronized(lock) { requested }
    fun disposition(): SftpLocalDisposition = synchronized(lock) { snapshot() }
    private fun snapshot() = SftpLocalDisposition(
        when {
            retired -> SftpLocalDisposition.Phase.RETIRED
            failed -> SftpLocalDisposition.Phase.HELD
            finalizing -> SftpLocalDisposition.Phase.FINALIZING
            !requested -> SftpLocalDisposition.Phase.OPEN
            rawSettled && active > 0 -> SftpLocalDisposition.Phase.AWAITING_CALLS
            else -> SftpLocalDisposition.Phase.CLOSE_REQUESTED
        }, socket.rawCloseState(), active, socket.nativeOutputCalls(), lost.size, cleanupComplete)

    /** Atomic revoke precedes scheduling, and never waits for a blocked output monitor. */
    fun requestClose() {
        socket.revokeOutput()
        val start = synchronized(lock) { if (requested) false else { requested = true; true } }
        if (!start) return
        io {
            var error = false
            try { socket.close() } catch (_: Throwable) { error = true }
            synchronized(lock) { rawSettled = true; if (error || !socket.rawCloseConfirmed()) failed = true }
            notifyHeld()
            maybeFinalize()
        }
    }
    suspend fun awaitRetirement(): SftpLocalDisposition { requestClose(); return settled.await() }
    /** Observation only: independent namespace custodian, never an admitted IO call. */
    internal suspend fun observeLocalRetirement(): SftpLocalDisposition = settled.await()

    private fun notifyHeld() {
        val notification = synchronized(lock) {
            if (!failed || constructing || heldNotified) null
            else { heldNotified = true; onHeld to snapshot() }
        }
        // Notification cannot establish authority or retire the canonical member.
        notification?.let { (callback, facts) -> runCatching { callback(facts) } }
    }
    private fun maybeFinalize() {
        val start = synchronized(lock) {
            if (!requested || !rawSettled || constructing || active != 0 || finalizing) false
            else { finalizing = true; true }
        }
        if (!start) return
        CoroutineScope(Dispatchers.IO).launch {
            socket.awaitNativeOutputSettlement()
            if (socket.rawCloseConfirmed()) {
                // Actual resources only, including OPEN produced after cancellation.
                val lostResources = synchronized(lock) { lost.values.toList() }
                for (resource in lostResources) {
                    try { resource.close(); synchronized(lock) { lost.remove(resource) } }
                    catch (_: Exception) { synchronized(lock) { failed = true } }
                }
                try { if (resources != null) resources.closeAll() else cleanup(); synchronized(lock) { cleanupComplete = true } }
                catch (_: Exception) { synchronized(lock) { failed = true } }
                val canRelease = synchronized(lock) { !failed && lost.isEmpty() && cleanupComplete }
                if (canRelease) {
                    try { onRetired(); synchronized(lock) { retired = true } }
                    catch (_: Exception) { synchronized(lock) { failed = true } }
                }
            }
            notifyHeld()
            settled.complete(disposition())
        }
    }
    private fun finish(resource: AutoCloseable? = null) {
        synchronized(lock) {
            check(active > 0)
            if (resource != null) lost[resource] = resource
            active--
        }
        maybeFinalize()
    }
    private inner class Delivery<T>(val value: T) {
        private val handled = AtomicBoolean()
        fun take(): T { check(handled.compareAndSet(false, true)); finish(); return value }
        fun discard() {
            if (!handled.compareAndSet(false, true)) return
            requestClose()
            finish(value as? AutoCloseable) // retained BEFORE the actual-call count drains
        }
    }
    suspend fun <T> call(action: () -> T): T {
        val caller=currentCoroutineContext()
        val canonical=caller[CanonicalProducer]?:CanonicalProducer.onThread()
        val negative=caller.negativeRetirementContext().let{if(canonical==null)it else it+canonical}
        synchronized(lock) {
            if (requested || constructing || socket.outputRevoked()) throw IOException("Owned SFTP closed")
            if (active >= MAX_CALLS) throw IOException("Owned SFTP call capacity")
            active++ // admission before dispatcher queue/Delivery/resource allocation
        }
        val delivery = suspendCancellableCoroutine<Delivery<T>> { continuation ->
            continuation.invokeOnCancellation { requestClose() }
            io {
                if (!continuation.isActive) { finish(); return@io }
                try {
                    running.set(true)
                    val previous=callProducer.get()
                    if(negative===EmptyCoroutineContext)callProducer.remove()else callProducer.set(negative)
                    val result = try { withCanonicalProducerOnThread(canonical){Delivery(action())} }
                    finally { running.remove();if(previous==null)callProducer.remove()else callProducer.set(previous) }
                    continuation.resume(result) { _, discarded, _ -> discarded.discard() }
                } catch (failure: Throwable) {
                    // A framed server STATUS is a completed response; a transport/parser/
                    // timeout failure can leave request bytes UNKNOWN and must revoke.
                    val knownStatus = failure is SFTPException && failure.statusCode !in setOf(
                        Response.StatusCode.UNKNOWN, Response.StatusCode.NO_CONNECTION,
                        Response.StatusCode.CONNECITON_LOST, Response.StatusCode.BAD_MESSAGE)
                    if (!knownStatus || socket.outputRevoked()) requestClose()
                    finish()
                    continuation.resumeWithException(failure)
                }
            }
        }
        return delivery.take()
    }
    companion object {
        const val MAX_CALLS = 32
        private fun io(action: () -> Unit) = Dispatchers.IO.dispatch(EmptyCoroutineContext, Runnable(action))
    }
}
