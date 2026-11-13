package dev.muntedcrocodile.filexplorer.remote

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import dev.muntedcrocodile.filexplorer.storage.*
import dev.muntedcrocodile.filexplorer.core.*

/** Private structured join around blocking protocol calls. Cancellation signals transport
 * abort, then waits actual task completion including known-result capture. No detached callback. */
internal suspend fun <T> observedIo(abort: () -> Unit, action: suspend () -> T): T {
    currentCoroutineContext().ensureActive()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val caller=currentCoroutineContext()
    val negative=caller.negativeRetirementContext() + (caller[CanonicalProducer] ?: CanonicalProducer.onThread() ?: kotlin.coroutines.EmptyCoroutineContext)
    val task = scope.async(context=negative) { action() }
    try { return task.await() }
    catch (e: CancellationException) { runCatching(abort); throw e }
    finally { withContext(NonCancellable) { task.join(); scope.cancel() } }
}
/** Serializes a live remote writer; successful close/join is sticky and requires real closure.
 * Failed closure is retained and retry never pretends success. No output pathname deletion. */
internal abstract class RemoteObservedWriter : ObservedPathStreamWriter {
    private val mutex = Mutex()
    @Volatile private var stopped = false
    @Volatile private var finished = false
    private var joined = false
    private var closeFailure: Throwable? = null
    @Volatile private var abortFailure: Throwable? = null
    protected var effectAcknowledged = false
    protected open fun classify(error: Exception): Failure = safeFailure(error, true)
    private suspend fun <T> call(action: suspend () -> T): T = try { observedIo(::abort, action) }
        catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) {
            val failure = classify(error)
            throw SftpIoException(if (effectAcknowledged) Failure(FailureCode.AMBIGUOUS_OUTCOME, "Observed remote effect acknowledged; subsequent operation failed; retain output") else failure)
        }
    protected open fun closedConfirmed() {}
    protected abstract fun abortTransport()
    protected abstract suspend fun writeOwned(buffer: ByteArray, offset: Int, length: Int)
    protected abstract suspend fun finishOwned(): ObservedPathMutationReceipt
    protected abstract suspend fun closeOwned()
    override suspend fun write(buffer: ByteArray, offset: Int, length: Int) = mutex.withLock {
        checkBounds(buffer, offset, length); check(!stopped && !finished) { "Observed writer stopped" }
        call { writeOwned(buffer, offset, length) }
    }
    override suspend fun finish(): ObservedPathMutationReceipt = mutex.withLock {
        check(!stopped && !finished) { "Observed writer stopped" }
        call { finishOwned().also { finished = true } }
    }
    override fun abort() {
        stopped = true
        if (!finished) try { abortTransport() } catch (failure: Throwable) { abortFailure = failure; throw failure }
    }
    override suspend fun closeAndJoin() = withContext(NonCancellable) { mutex.withLock {
        closeFailure?.let { throw IllegalStateException("Observed writer closure unconfirmed") }
        if (!joined) {
            stopped = true
            try { closeOwned(); abortFailure?.let { throw IllegalStateException("Observed transport abort closure unconfirmed") }; closedConfirmed(); joined = true }
            catch (failure: Throwable) { closeFailure = failure; throw failure }
        }
    } }
}
