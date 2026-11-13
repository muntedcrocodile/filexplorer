package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Actual canonical resource adapter, not read evidence or an observed operation choice.
 * Concrete acquisition MUST already belong to this SAME retained owner before construction.
 * Synchronous close never blocks/signals and then lies about successful retirement. */
internal abstract class CanonicalContent(
    private val manager: CanonicalIoOwners,
    protected val owner: CanonicalIoOwner,
    private val retired: () -> Unit,
) : AsyncContentClose {
    protected val calls = Mutex()
    @Volatile protected var stopped = false
    @Volatile private var closed = false
    private val release = Any()
    private fun releasedOnce() = synchronized(release) {
        if(!closed) { retired(); closed = true }
    }
    override fun abort() { stopped = true; owner.signalClose() }
    protected fun synchronousClose(): Unit {
        if(!closed) {
            abort()
            throw CanonicalIoException(Failure(FailureCode.IO, "Actual canonical content requires asynchronous close/join"))
        }
    }
    override suspend fun closeAndJoin(): Outcome<Unit> {
        abort()
        // Preserve ORIGINAL Job ancestry for the manager's self/child join refusal.
        // Do not wrap this invocation in a new NonCancellable context first.
        val actual = manager.retire(owner)
        if(actual is Outcome.Failed) return actual
        return withContext(NonCancellable) { calls.withLock {
            releasedOnce()
            Outcome.Success(Unit)
        } }
    }
    /** A failed data call may already have retired its actual owner. Settle that SAME
     * owner and release only positive local bookkeeping; never accumulate dead reader
     * owners or replace the original error/cancellation with a cleanup result. */
    protected suspend fun failed(primary: Throwable): Nothing {
        abort()
        when(val result = manager.retire(owner)) {
            is Outcome.Success -> withContext(NonCancellable) { releasedOnce() }
            is Outcome.Failed -> primary.addSuppressed(ContentCloseException(result.failure))
        }
        throw primary
    }
}

internal class CanonicalReader(manager: CanonicalIoOwners, owner: CanonicalIoOwner,
    limits: ObservedRemoteLimits, retired: () -> Unit,
    private val classify: (Throwable) -> Throwable = { it },
    private val readActual: suspend (ByteArray, Int) -> Int,
) : CanonicalContent(manager, owner, retired), ContentReader {
    // This is only shared payload/RPC arithmetic, NOT observed consent or identity.
    private val budget = ObservedRemoteBudget(limits)
    private var eof = false
    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int = calls.withLock {
        require(offset >= 0 && length >= 0 && offset <= buffer.size - length)
        currentCoroutineContext().ensureActive()
        check(!stopped) { "Canonical reader stopped" }
        if(length == 0) return@withLock 0
        if(eof) return@withLock -1 // Actual earlier EOF; no additional call/counter invented.
        val privateBytes = ByteArray(minOf(length, 32768))
        try {
            val allowed = budget.readRequest(privateBytes.size)
            val count = owner.call {
                val n = readActual(privateBytes, allowed)
                if(n != -1 && n !in 1..allowed)
                    throw CanonicalIoException(Failure(FailureCode.IO, "Invalid actual canonical read count"))
                if(n > 0) budget.data(n)
                n
            }
            if(count == -1) eof = true else privateBytes.copyInto(buffer, offset, 0, count)
            count
        } catch(error: Throwable) { failed(classify(error)) }
        finally { privateBytes.fill(0) } // owner.call joins actual work before returning/throwing.
    }
    override fun close() = synchronousClose()
}

internal class CanonicalWriter(manager: CanonicalIoOwners, owner: CanonicalIoOwner,
    private val maximumPayload: Long, retired: () -> Unit,
    private val writeActual: suspend (ByteArray) -> Unit,
    private val checkpointActual: suspend () -> ObjectEvidence,
    private val classify: (Throwable) -> Throwable = { it },
) : CanonicalContent(manager, owner, retired), ContentWriter {
    init { require(maximumPayload >= 0) }
    private var accepted = 0L
    override suspend fun write(buffer: ByteArray, offset: Int, length: Int) = calls.withLock {
        require(offset >= 0 && length >= 0 && offset <= buffer.size - length)
        currentCoroutineContext().ensureActive(); check(!stopped) { "Canonical writer stopped" }
        if(length == 0) return@withLock
        if(length.toLong() > maximumPayload - accepted) {
            failed(classify(CanonicalIoException(Failure(FailureCode.UNSUPPORTED, "Original canonical upload allowance exhausted"))))
        }
        // Reserve BEFORE any write. Unknown work never refunds/retries this allowance.
        accepted += length
        var position = 0
        while(position < length) {
            val bytes = buffer.copyOfRange(offset + position, offset + minOf(length, position + 32768))
            try { owner.call { writeActual(bytes) }; position += bytes.size }
            catch(error: Throwable) { failed(classify(error)) }
            finally { bytes.fill(0) }
        }
    }
    override suspend fun checkpoint(): ObjectEvidence = calls.withLock {
        currentCoroutineContext().ensureActive(); check(!stopped) { "Canonical writer stopped" }
        try { owner.call { checkpointActual() } }
        catch(error: Throwable) { failed(classify(error)) }
    }
    override fun close() = synchronousClose()
}
