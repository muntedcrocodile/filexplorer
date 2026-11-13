package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

enum class PrivateDispositionState { OPENING, DISPOSING, DISPOSED, UNKNOWN }
data class PrivateDispositionSnapshot(val state: PrivateDispositionState, val failure: Failure?)
/** Actual once-only ARCHIVE disposal owner. No path input, managed authority or replay. */
class PrivateContentDisposition internal constructor(private val producer: PrivateContentProducer,
    private val namespace: PrivateContentNamespace,
    closeActual: (Long) -> Int = NativePrivateIo::closeSlot0) {
    private val lock = Any()
    private var state = PrivateDispositionState.OPENING
    private var outcome: Outcome<Unit>? = null
    private var scopeJob: CompletableJob? = null
    private var actual: Deferred<Unit>? = null
    private var stopped = false
    private var primaryFailure: Throwable? = null // Actual original, never exported as diagnostics.
    internal val directory = PrivateIoResource(namespace.member.gate, closeActual = closeActual)
    private class Marker(val owner: PrivateContentDisposition) : AbstractCoroutineContextElement(Key) { companion object Key : CoroutineContext.Key<Marker> }
    init { namespace.member.gate.retainDisposition(this) }
    fun snapshot(): PrivateDispositionSnapshot = synchronized(lock) { PrivateDispositionSnapshot(state, (outcome as? Outcome.Failed)?.failure) }
    internal suspend fun start(retain: (PrivateContentDisposition) -> Unit): Outcome<Unit> {
        val negative = currentCoroutineContext().negativeRetirementContext()
        try {
            retain(this)
            synchronized(lock) { check(!stopped && actual == null) }
            val job = SupervisorJob(); synchronized(lock) { scopeJob = job }
            val scope = CoroutineScope(job + Dispatchers.IO)
            val task = scope.async(negative + Marker(this), start = CoroutineStart.LAZY) {
                try {
                    val frozen = producer.freezeAndJoin()
                    if (frozen is Outcome.Failed) throw StorageFailure(frozen.failure)
                    synchronized(namespace.member.gate.monitor) {
                        namespace.validate(); namespace.member.gate.reserve(directory)
                        synchronized(lock) { check(!stopped); state = PrivateDispositionState.DISPOSING }
                        nativeResult(NativePrivateIo.contentDispose0(producer.resource.token, namespace.member.resource.token, directory.token))
                    }
                    val closed = directory.closeNow()
                    if (closed is Outcome.Failed) throw StorageFailure(closed.failure)
                    synchronized(namespace.member.gate.monitor) {
                        nativeResult(NativePrivateIo.contentDisposed0(producer.resource.token))
                        nativeResult(NativePrivateIo.contentRetired0(producer.resource.token))
                        producer.dispositionConfirmed(this@PrivateContentDisposition)
                        namespace.member.gate.retireDisposition(this@PrivateContentDisposition)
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
            return synchronized(lock) { outcome ?: Outcome.Failed(Failure(FailureCode.IO, "Private disposition result unconfirmed")) }
        } catch (primary: Throwable) {
            // Callback/opaque builder failure occurs before task execution too. Keep
            // the same actual opening discoverable rather than leaving OPENING facts.
            if (synchronized(lock) { actual == null }) unknown(primary)
            withContext(NonCancellable) {
                val closed = closeAndJoin()
                if (closed is Outcome.Failed) primary.addSuppressed(java.io.IOException("Original private disposition requires attention"))
            }
            throw primary
        }
    }
    private fun unknown(primary: Throwable) = synchronized(lock) {
        if (primaryFailure == null) primaryFailure = primary
        state = PrivateDispositionState.UNKNOWN
        if (outcome !is Outcome.Failed) outcome = Outcome.Failed(Failure(FailureCode.IO, "Actual private output disposition remains unconfirmed; no retry"))
    }
    suspend fun closeAndJoin(): Outcome<Unit> {
        if (currentCoroutineContext()[Marker]?.owner === this)
            return Outcome.Failed(Failure(FailureCode.IO, "Cannot join private disposition from itself"))
        return withContext(NonCancellable + Dispatchers.IO) {
            val task = synchronized(lock) { stopped = true; actual }
            // Do not cancel/replay an in-flight unlink/fsync. Join the exact mutation.
            task?.join()
            synchronized(lock) { scopeJob }?.let { it.cancel(); it.join() }
            synchronized(lock) { outcome ?: Outcome.Failed(Failure(FailureCode.IO, "Private disposition opening/return remains unconfirmed")) }
        }
    }
}
