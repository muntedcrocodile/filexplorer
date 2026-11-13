package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.IdentityHashMap
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Distinct strict lifecycle, NOT a legacy/observed adapter or concrete identity proof.
 * Reserve the SAME backend READ slot before construction. Hooks must perform genuine held
 * evidence checks and adopt every actual resource before further throwing/suspending work.
 * No backend is enabled by constructing this base. */
abstract class OwnedStrictReadOwner(request: StrictReadRequest, private val backendId: String,
    private val registry: OwnedIoRegistry, private val slot: OwnedIoRegistry.Slot) : OwnedStrictRead {
    private val request = request.owned()
    final override val id = StrictReadId(UUID.randomUUID().toString())
    private val lock = Any()
    private val calls = Mutex()
    private val closure = Mutex()
    private data class State(val phase: StrictReadState = StrictReadState.OPENING, val bytes: Long = 0,
        val calls: Long = 0, val eof: Boolean = false, val receipt: StrictReadReceipt? = null, val failure: Failure? = null)
    private var state = State()
    private var stopped = false; private var started = false; private var poisoned = false
    private var reserved = 0L
    private var scopeJob: CompletableJob? = null
    private var scope: CoroutineScope? = null
    private var task: Deferred<*>? = null
    private var before: DirectoryEntry? = null
    private var firstCloseFailure: Failure? = null
    /** Immutable negative self-join marker, NOT a read/admission permit. Survives a child's
     * NonCancellable Job replacement; never used to authorize resource acquisition. */
    private class OperationOwner(val owner: OwnedStrictReadOwner) : AbstractCoroutineContextElement(Key), NegativeRetirementContext {
        companion object Key : CoroutineContext.Key<OperationOwner>
    }
    private class Resource(val close: (Any) -> Unit) {
        @Volatile var actual: Any? = null
        var allocationFailure: Throwable? = null // Original opaque failure, never exposed as user text.
        var attempted = false; var confirmed = false
    }
    private val resources = ArrayList<Resource>()
    init {
        require(this.request.maxObservedBytes > 0 && this.request.offsetBytes == 0L)
        require(slot.operation == OwnedIoOperation.READ) { "Strict owners consume the shared READ allowance" }
        // No scope/job/task/resource is allocated before this strong actual-owner attachment.
        registry.attach(slot) {
            val s = snapshot()
            OwnedIoCustodyFact(slot.id, backendId, OwnedIoOperation.READ, null, null, null, null,
                s.request.source.location, s.state.custodyPhase(),
                if (s.state == StrictReadState.CLOSE_FAILED) s.failure else null, strictRead = s)
        }
    }
    protected abstract suspend fun acquireStrict(): DirectoryEntry
    protected abstract suspend fun readStrictActual(buffer: ByteArray, length: Int): Int
    protected abstract suspend fun inspectStrictAfter(): DirectoryEntry
    /** Signal only. Must not race a raw close with actual IO or retry a reused descriptor. */
    protected abstract fun signalStrictAbort()
    /** Optional actual extra owned work; throwing means join unconfirmed, no FD cleanup. */
    protected open suspend fun joinAdditionalStrictWork() {}

    /** Return the actual object directly before subsequent work. A throwing opaque
     * opener remains UNKNOWN: missing delivery does not prove no allocation. Close
     * record/function/capacity are reserved BEFORE opener invocation. */
    protected suspend fun <T : Any> ownResource(open: () -> T, close: (T) -> Unit): T {
        check(isOwnedJob(currentCoroutineContext()[Job], uncertainIsOwned = false)) { "Resources require actual owned operation" }
        @Suppress("UNCHECKED_CAST") val record = Resource { close(it as T) }
        synchronized(lock) {
            check(!stopped); require(resources.size < 64) { "Strict resource capacity reached" }; resources += record
        }
        try {
            val actual = checkNotNull(open())
            record.actual = actual // immediate actual capture, even if cancellation already won
            return actual
        } catch (primary: Throwable) {
            synchronized(lock) {
                record.allocationFailure = primary
                if (firstCloseFailure == null) firstCloseFailure = failure("Strict resource allocation remains unconfirmed")
                poisoned = true
                state = state.copy(failure = firstCloseFailure)
            }
            throw primary
        }
    }
    final override fun snapshot(): StrictReadSnapshot = synchronized(lock) {
        val s = state
        StrictReadSnapshot(id, request, s.phase, s.bytes, s.calls, s.eof, s.receipt, s.failure)
    }
    private fun failure(message: String) = Failure(FailureCode.IO, message)
    private fun classify(error: Exception): Failure = when (error) {
        is StorageFailure -> error.failure.copy(location = null)
        is SecurityException, is java.nio.file.AccessDeniedException -> Failure(FailureCode.DENIED, "Strict read access denied")
        is java.io.FileNotFoundException, is java.nio.file.NoSuchFileException -> Failure(FailureCode.NOT_FOUND, "Strict read object missing")
        else -> failure("Strict read operation failed")
    }
    private fun changed(message: String): Nothing = throw StorageFailure(Failure(FailureCode.CHANGED, message))
    private fun validate(entry: DirectoryEntry) {
        val expected = request.source.expected; val actual = entry.evidence
        if (entry.location != request.source.location) changed("Original strict location changed")
        if (actual.objectToken == null || actual.revisionToken == null)
            throw StorageFailure(Failure(FailureCode.UNSUPPORTED, "Genuine original strict evidence unavailable"))
        if (actual.objectToken != expected.objectToken || actual.revisionToken != expected.revisionToken) changed("Original strict identity/revision changed")
        if (expected.sizeBytes !is Metadata.Unknown && expected.sizeBytes != actual.sizeBytes) changed("Original strict size fact changed")
        if (expected.modified !is Metadata.Unknown && expected.modified != actual.modified) changed("Original strict modification fact changed")
        if (entry.metadata.type.valueOrNull() != EntryType.REGULAR_FILE)
            throw StorageFailure(Failure(FailureCode.UNSUPPORTED, "Strict reader requires an actual ordinary file"))
    }
    private fun isOwnedJob(caller: Job?, uncertainIsOwned: Boolean = true): Boolean {
        if (caller == null) return false
        val root = synchronized(lock) { scopeJob } ?: return false
        val pending = java.util.ArrayDeque<Job>(); val seen = IdentityHashMap<Job, Unit>()
        pending += root
        while (pending.isNotEmpty()) {
            val value = pending.removeFirst()
            if (value === caller) return true
            if (seen.put(value, Unit) != null) continue
            // Refuse on an unexpectedly large/unprovable owned ancestry, never allow self-join.
            if (seen.size > 1024) return uncertainIsOwned
            for (child in value.children) { if (pending.size >= 1024) return uncertainIsOwned; pending += child }
        }
        return false
    }
    private suspend fun <T> perform(action: suspend () -> T): T {
        val negative = currentCoroutineContext().negativeRetirementContext()
        val actual = synchronized(lock) {
            check(!stopped)
            if (scope == null) {
                val job = SupervisorJob(); scopeJob = job // capture before CoroutineScope builder
                scope = CoroutineScope(job + Dispatchers.IO)
            }
            scope!!.async(context = negative + OperationOwner(this), start = CoroutineStart.LAZY) {
                currentCoroutineContext().ensureActive(); synchronized(lock) { check(!stopped) }; action()
            }.also { task = it } // actual child retained before start/dispatch/await
        }
        try { actual.start(); return actual.await() }
        catch (cancel: CancellationException) { abort(); throw cancel }
        finally { withContext(NonCancellable) { actual.join() }; synchronized(lock) { if (task === actual) task = null } }
    }
    suspend fun open(retain: (OwnedStrictRead) -> Unit): Outcome<Unit> {
        var callbackFailure: Throwable? = null
        try {
            currentCoroutineContext().ensureActive()
            synchronized(lock) { check(!started && !stopped); started = true }
            try { retain(this) } catch (error: Throwable) { callbackFailure = error; throw error }
            // No call mutex or scope/job/task/acquisition during callback: reentrant close is safe.
            calls.withLock {
                perform {
                    val entry = acquireStrict(); validate(entry)
                    val bounded = StrictReadReceipt(id, request, entry, null, 0, 0, false,
                        listOf(StrictReadCheck.ORIGINAL_EVIDENCE_BEFORE_READ, StrictReadCheck.ACTUAL_FILE_ON_OWNED_READER)).before!!
                    synchronized(lock) {
                        requireUsable()
                        before = bounded; state = state.copy(phase = StrictReadState.OPEN)
                    }
                }
            }
            return Outcome.Success(Unit)
        } catch (primary: Throwable) {
            withContext(NonCancellable) { try { closeAndJoin() } catch (_: Throwable) { /* actual slot remains retained */ } }
            callbackFailure?.let { throw it }
            // Consumer failures/cancellation are never replaced by cleanup or classification.
            if (primary is CancellationException) throw primary
            if (primary !is Exception) throw primary
            return Outcome.Failed(classify(primary))
        }
    }
    final override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        try { return calls.withLock {
            require(offset >= 0 && length >= 0 && offset <= buffer.size - length)
            synchronized(lock) { check(!stopped && !poisoned && state.phase == StrictReadState.OPEN) }
            if (length == 0) return@withLock 0
            if (snapshot().eofObserved) return@withLock -1 // retained actual EOF, no new call/credit
            val allowed = synchronized(lock) {
                val left = request.maxObservedBytes - reserved
                if (left <= 0) throw IOException("Strict byte allowance exhausted; EOF unknown")
                minOf(length.toLong(), left, 32768L).toInt().also { reserved = Math.addExact(reserved, it.toLong()) }
            }
            try {
                val owned = ByteArray(allowed)
                val count = perform {
                    synchronized(lock) { state = state.copy(calls = Math.addExact(state.calls, 1)) }
                    val n = readStrictActual(owned, allowed)
                    if (n != -1 && n !in 1..allowed) throw IOException("Invalid strict read count")
                    synchronized(lock) {
                        state = state.copy(bytes = Math.addExact(state.bytes, maxOf(n, 0).toLong()), eof = n == -1)
                        reserved -= allowed - maxOf(n, 0) // ONLY accountable short/EOF work refunds unused reservation
                    }; n
                }
                currentCoroutineContext().ensureActive()
                synchronized(lock) { requireUsable() }
                if (count > 0) owned.copyInto(buffer, offset, 0, count)
                count
            } catch (error: Throwable) {
                synchronized(lock) { poisoned = true; state = state.copy(failure = failure("Strict read failed; allowance cannot be retried")) }; throw error
            }
        } } catch (cancel: CancellationException) {
            withContext(NonCancellable) { try { closeAndJoin() } catch (_: Throwable) {} }; throw cancel
        }
    }
    final override suspend fun finish(): Outcome<StrictReadReceipt> {
        try { return calls.withLock {
            synchronized(lock) {
                if (stopped || poisoned || state.phase != StrictReadState.OPEN)
                    return@withLock Outcome.Failed(state.failure ?: failure("Strict reader cannot finish"))
            }
            try {
                val after = perform { inspectStrictAfter() }; validate(after)
                synchronized(lock) {
                    requireUsable()
                    val receipt = StrictReadReceipt(id, request, before, after, state.bytes, state.calls, state.eof, StrictReadCheck.entries)
                    state = state.copy(phase = StrictReadState.FINISHED, receipt = receipt); Outcome.Success(receipt)
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { val reason = classify(error); synchronized(lock) { poisoned = true; state = state.copy(failure = reason) }; Outcome.Failed(reason) }
        } } catch (cancel: CancellationException) {
            withContext(NonCancellable) { try { closeAndJoin() } catch (_: Throwable) {} }; throw cancel
        }
    }
    /** Called under lock before publishing a successful acquisition/read/receipt. An
     * opaque allocation cannot become healthy merely because a hook swallowed it. */
    private fun requireUsable() {
        check(!stopped)
        if (poisoned || firstCloseFailure != null)
            throw StorageFailure(firstCloseFailure ?: state.failure ?: failure("Strict resource custody unconfirmed"))
    }
    final override fun abort() {
        val job = synchronized(lock) {
            if (state.phase in setOf(StrictReadState.CLOSED, StrictReadState.CLOSE_FAILED)) return
            stopped = true; state = state.copy(phase = StrictReadState.CLOSING); scopeJob
        }
        job?.cancel()
        try { signalStrictAbort() } catch (_: Throwable) {
            synchronized(lock) { if (firstCloseFailure == null) firstCloseFailure = failure("Strict abort/join unconfirmed") }
        }
    }
    final override suspend fun closeAndJoin(): Outcome<Unit> {
        // MUST precede NonCancellable: its Job would erase the actual caller's ancestry.
        val caller = currentCoroutineContext()
        if (caller[OperationOwner]?.owner === this || isOwnedJob(caller[Job]))
            return Outcome.Failed(failure("Cannot join this strict owner's operation or structured child from itself"))
        return withContext(NonCancellable) {
            abort()
            closure.withLock {
                synchronized(lock) {
                    if (state.phase == StrictReadState.CLOSED) return@withLock Outcome.Success(Unit)
                    if (state.phase == StrictReadState.CLOSE_FAILED) return@withLock Outcome.Failed(state.failure!!)
                }
                val joined = try {
                    synchronized(lock) { scopeJob }?.join() // exact work settles BEFORE call locks/resources
                    joinAdditionalStrictWork()
                    true
                } catch (_: Throwable) { synchronized(lock) { if (firstCloseFailure == null) firstCloseFailure = failure("Strict actual work join unconfirmed") }; false }
                calls.withLock {
                    if (joined) {
                        for (record in synchronized(lock) { resources.asReversed().toList() }) {
                            val actual = record.actual ?: continue
                            if (record.attempted) continue
                            record.attempted = true
                            try { record.close(actual); record.confirmed = true }
                            catch (_: Throwable) { synchronized(lock) { if (firstCloseFailure == null) firstCloseFailure = failure("Strict resource close unconfirmed") } }
                        }
                    }
                    val reason = synchronized(lock) {
                        if (firstCloseFailure == null && resources.any { it.actual == null || !it.confirmed })
                            firstCloseFailure = failure("Strict resource settlement remains unconfirmed")
                        firstCloseFailure
                    }
                    if (reason != null) {
                        synchronized(lock) { state = state.copy(phase = StrictReadState.CLOSE_FAILED, failure = reason) }
                        return@withLock Outcome.Failed(reason)
                    }
                    try {
                        synchronized(lock) { state = state.copy(phase = StrictReadState.CLOSED) }; registry.closed(slot)
                        Outcome.Success(Unit)
                    } catch (_: Throwable) {
                        val failed = failure("Strict registry release unconfirmed")
                        synchronized(lock) { firstCloseFailure = failed; state = state.copy(phase = StrictReadState.CLOSE_FAILED, failure = failed) }
                        Outcome.Failed(failed)
                    }
                }
            }
        }
    }
}
