package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Actual once-only catalog-bound MANAGED disposal owner. No path input or archive permit. */
class ManagedInputDisposition internal constructor(private val session: ManagedContentCatalogSession,
    private val producer: ManagedInputProducer,
    private val dispositionTicket: Any,
    closeActual: (Long) -> Int = NativePrivateIo::closeSlot0) {
    private val lock = Any()
    private var state = PrivateDispositionState.OPENING
    private var outcome: Outcome<Unit>? = null
    private var scopeJob: CompletableJob? = null
    private var actual: Deferred<Unit>? = null
    private var stopped = false
    private var primaryFailure: Throwable? = null // Actual original, never exported as diagnostics.
    internal val directory = PrivateIoResource(session.member.gate, closeActual = closeActual)
    private class Marker(val owner: ManagedInputDisposition) : AbstractCoroutineContextElement(Key) { companion object Key : CoroutineContext.Key<Marker> }
    init { session.member.gate.retainManagedDisposition(this) }
    fun snapshot(): PrivateDispositionSnapshot = synchronized(lock) { PrivateDispositionSnapshot(state, (outcome as? Outcome.Failed)?.failure) }
    internal suspend fun start(retain: (ManagedInputDisposition) -> Unit): Outcome<Unit> {
        val negative = currentCoroutineContext().negativeRetirementContext()
        try {
            retain(this)
            synchronized(lock) { check(!stopped && actual == null) }
            val job = SupervisorJob(); synchronized(lock) { scopeJob = job }
            val scope = CoroutineScope(job + Dispatchers.IO)
            val task = scope.async(negative + Marker(this), start = CoroutineStart.LAZY) {
                try {
                    synchronized(session.member.gate.monitor) {
                        session.validateOriginal(); check(producer.disposition === this@ManagedInputDisposition && producer.frozenForDisposal && !producer.disposed)
                        session.member.gate.reserve(directory)
                        synchronized(lock) { check(!stopped); state = PrivateDispositionState.DISPOSING }
                        nativeResult(NativePrivateIo.managedDispose0(session.native, producer.resource.token, session.member.resource.token, directory.token, producer.consumer?.native ?: 0L))
                    }
                    val closed = directory.closeNow()
                    if (closed is Outcome.Failed) throw StorageFailure(closed.failure)
                    synchronized(session.member.gate.monitor) {
                        nativeResult(NativePrivateIo.managedDisposed0(session.native, producer.resource.token))
                        nativeResult(NativePrivateIo.managedRetired0(session.native, producer.resource.token))
                        session.dispositionConfirmed(producer, this@ManagedInputDisposition)
                        session.member.gate.retireManagedDisposition(this@ManagedInputDisposition)
                        synchronized(lock) { state = PrivateDispositionState.DISPOSED; outcome = Outcome.Success(Unit) }
                    }
                } catch (primary: Throwable) {
                    directory.closeNow() // Once only; settle actual sync FD without erasing primary.
                    unknown(primary)
                    if (primary is CancellationException) throw primary
                }
            }
            synchronized(lock) { actual = task }
            task.start(); task.await()
            return synchronized(lock) { outcome ?: Outcome.Failed(Failure(FailureCode.IO, "Managed disposition result unconfirmed")) }
        } catch (primary: Throwable) {
            // Callback/opaque builder failure occurs before task execution too. Keep
            // the same actual opening discoverable rather than leaving OPENING facts.
            if (synchronized(lock) { actual == null }) unknown(primary)
            withContext(NonCancellable) {
                val closed = closeAndJoin()
                if (closed is Outcome.Failed) primary.addSuppressed(java.io.IOException("Original managed disposition requires attention"))
            }
            throw primary
        }
    }
    private fun unknown(primary: Throwable) = synchronized(lock) {
        if (primaryFailure == null) primaryFailure = primary
        state = PrivateDispositionState.UNKNOWN
        if (outcome !is Outcome.Failed) outcome = Outcome.Failed(Failure(FailureCode.IO, "Actual managed input disposition remains unconfirmed; no retry"))
    }
    suspend fun closeAndJoin(): Outcome<Unit> {
        if (currentCoroutineContext()[Marker]?.owner === this)
            return Outcome.Failed(Failure(FailureCode.IO, "Cannot join managed disposition from itself"))
        return withContext(NonCancellable + Dispatchers.IO) {
            val task = synchronized(lock) { stopped = true; actual }
            // Do not cancel/replay an in-flight unlink/fsync. Join the exact mutation.
            task?.join()
            synchronized(lock) { scopeJob }?.let { it.cancel(); it.join() }
            synchronized(lock) { outcome ?: Outcome.Failed(Failure(FailureCode.IO, "Managed disposition opening/return remains unconfirmed")) }
        }
    }
}
