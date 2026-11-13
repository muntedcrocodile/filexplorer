package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Lifecycle implementation, not a legacy reader adapter. Concrete acquisition MUST adopt
 * actual resources into this object before further suspension, and actual closure must join
 * all its work. Construct through a reserved backend slot before invoking retain/open. */
abstract class OwnedObservedReadOwner(request: ObservedReadRequest,
    private val backendId: String, private val registry: OwnedIoRegistry,
    private val slot: OwnedIoRegistry.Slot) : OwnedObservedRead {
    private val request = request.owned()
    final override val id = ObservedReadId(UUID.randomUUID().toString())
    private val lock = Any()
    private val calls = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var current = ObservedReadSnapshot(id, this.request, ObservedReadState.OPENING)
    private var task: Deferred<*>? = null
    private var stopped = false
    private var started = false
    private var poisoned = false
    private var closeFailure: Failure? = null
    private var before: DirectoryEntry? = null
    private class Operation(val owner:OwnedObservedReadOwner):AbstractCoroutineContextElement(Key),NegativeRetirementContext {
        companion object Key:CoroutineContext.Key<Operation>
    }
    init {
        require(this.request.maxObservedBytes > 0 && this.request.offsetBytes == 0L)
        registry.attach(slot) { val state = snapshot(); OwnedIoCustodyFact(slot.id, backendId,
            OwnedIoOperation.READ, null, state, state.request.source, null, state.request.source.location,
            state.state, if (state.state == ObservedReadState.CLOSE_FAILED) state.failure else null) }
    }
    protected open fun classifyFailure(error: Exception): Failure = when (error) {
        is StorageFailure -> error.failure
        is SecurityException -> Failure(FailureCode.DENIED, "Owned read access denied")
        is java.io.FileNotFoundException, is java.nio.file.NoSuchFileException -> Failure(FailureCode.NOT_FOUND, "Owned read object missing")
        is java.nio.file.AccessDeniedException -> Failure(FailureCode.DENIED, "Owned read access denied")
        is android.os.OperationCanceledException -> Failure(FailureCode.CANCELLED, "Owned provider read cancelled")
        is android.system.ErrnoException -> Failure(when (error.errno) {
            android.system.OsConstants.EACCES, android.system.OsConstants.EPERM -> FailureCode.DENIED
            android.system.OsConstants.ENOENT -> FailureCode.NOT_FOUND
            android.system.OsConstants.ELOOP -> FailureCode.UNSUPPORTED
            else -> FailureCode.IO
        }, "Owned read syscall refused")
        else -> failed("Owned read operation failed")
    }
    protected abstract suspend fun acquire(): DirectoryEntry
    protected abstract suspend fun readActual(buffer: ByteArray, length: Int): Int
    protected abstract suspend fun inspectAfter(): DirectoryEntry
    protected abstract fun abortActual()
    protected abstract suspend fun closeActualAndJoin()
    /** Pure issuer bookkeeping after actual joined closure AND registry release.
     * Overrides must retain the SAME holder in an inspectable recovery index if their
     * publication throws, including after a tentative removal. No IO/authority here. */
    protected open fun closedConfirmed() {}
    final override fun snapshot(): ObservedReadSnapshot = synchronized(lock) { current.copy(request = request.owned()) }
    private fun failed(message: String) = Failure(FailureCode.IO, message)
    private fun change(block: (ObservedReadSnapshot) -> ObservedReadSnapshot) = synchronized(lock) { current = block(current) }
    /** Must be called before any acquisition. Callback cannot start a task reentrantly. */
    suspend fun open(retain: (OwnedObservedRead) -> Unit): Outcome<Unit> {
        try {
            retain(this)
            calls.withLock {
                synchronized(lock) { check(!started && !stopped); started = true }
                perform {
                    val entry = acquire()
                    observedPathMismatch(entry, request.source)?.let { throw StorageFailure(it) }
                    synchronized(lock) { if (stopped) throw StorageFailure(Failure(FailureCode.CANCELLED, "Owned opening stopped")) }
                    before = entry
                    change { it.copy(state = if (stopped) ObservedReadState.CLOSING else ObservedReadState.OPEN) }
                }
            }
            return Outcome.Success(Unit)
        } catch (cancel: CancellationException) {
            abort(); withContext(NonCancellable) { closeAndJoin() }; throw cancel
        } catch (error: Exception) {
            val reason = classifyFailure(error)
            change { it.copy(failure = reason) }
            withContext(NonCancellable) { closeAndJoin() }
            return Outcome.Failed(reason)
        }
    }
    private suspend fun <T> perform(action: suspend () -> T): T {
        val negative=currentCoroutineContext().negativeRetirementContext()
        val actual = synchronized(lock) {
            check(!stopped)
            scope.async(context=negative+Operation(this),start = CoroutineStart.LAZY) { synchronized(lock) { check(!stopped) }; action() }.also { task = it }
        }
        try { actual.start(); return actual.await() }
        catch (cancel: CancellationException) { abort(); throw cancel }
        finally { withContext(NonCancellable) { actual.join() }; synchronized(lock) { if (task === actual) task = null } }
    }
    final override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int = calls.withLock {
        require(offset >= 0 && length >= 0 && offset <= buffer.size - length)
        synchronized(lock) { check(!stopped && !poisoned && current.state == ObservedReadState.OPEN) }
        if (length == 0) return@withLock 0
        if (snapshot().eofObserved) return@withLock -1 // Existing EOF fact; no new IO/call/permission.
        val remaining = request.maxObservedBytes - snapshot().observedBytes
        if (remaining <= 0) throw IOException("Observed read budget exhausted; EOF unknown")
        val privateBuffer = ByteArray(minOf(length.toLong(), remaining, 32768L).toInt())
        try {
            val count = perform {
                change { it.copy(readCalls = Math.addExact(it.readCalls, 1)) }
                val n = readActual(privateBuffer, privateBuffer.size)
                if (n != -1 && n !in 1..privateBuffer.size) throw IOException("Invalid owned read count")
                change { it.copy(observedBytes = it.observedBytes + maxOf(n, 0), eofObserved = n == -1) }
                n
            }
            currentCoroutineContext().ensureActive()
            synchronized(lock) { check(!stopped) }
            if (count > 0) privateBuffer.copyInto(buffer, offset, 0, count)
            count
        } catch (error: Exception) {
            synchronized(lock) { poisoned = true }
            change { it.copy(failure = failed("Owned read failed; allowance cannot be retried")) }
            throw error
        }
    }
    final override suspend fun finish(): Outcome<ObservedReadReceipt> = calls.withLock {
        synchronized(lock) { if (stopped || poisoned || current.state != ObservedReadState.OPEN)
            return@withLock Outcome.Failed(current.failure ?: failed("Owned reader not available for finish")) }
        try {
            val after = perform { inspectAfter() }
            val state = snapshot()
            synchronized(lock) { check(!stopped) }
            observedPathMismatch(after, request.source, state.readCalls > 0)?.let { throw StorageFailure(it) }
            val checks = listOf(ObservedReadCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_READ,
                ObservedReadCheck.ACTUAL_ELIGIBILITY_ON_OWNED_READER, ObservedReadCheck.ORIGINAL_AVAILABLE_FACTS_AFTER_READ) +
                if (state.readCalls > 0) listOf(ObservedReadCheck.READ_ACCESS_TIME_MAY_CHANGE) else emptyList()
            val receipt = ObservedReadReceipt(id, request, before, after, state.observedBytes, state.readCalls, state.eofObserved, checks)
            change { it.copy(state = ObservedReadState.FINISHED, receipt = receipt) }
            Outcome.Success(receipt)
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) { synchronized(lock) { poisoned = true }; val reason = classifyFailure(error)
            change { it.copy(failure = reason) }; Outcome.Failed(reason) }
    }
    private fun requestStop(cancelActual:Boolean) {
        val actual=synchronized(lock) {
            if (current.state in setOf(ObservedReadState.CLOSED, ObservedReadState.CLOSE_FAILED)) return
            stopped = true; if (current.state !in setOf(ObservedReadState.CLOSED, ObservedReadState.CLOSE_FAILED)) current = current.copy(state = ObservedReadState.CLOSING)
            task
        }
        try { abortActual() } catch (_: Exception) { synchronized(lock) { closeFailure = failed("Owned read abort closure unconfirmed") } }
        // The SAME independently registered task must also observe cooperative stop.
        // Signalling a resource alone does not cancel an acquire/read suspension. This
        // remains signal-only: perform/closeAndJoin still join actual settlement.
        if(cancelActual)actual?.cancel()
    }
    final override fun abort()=requestStop(true)
    final override suspend fun closeAndJoin(): Outcome<Unit> {
        // Check the ORIGINAL caller before NC or cancelling this task. The immutable
        // denial marker survives NC and structured children; it grants no IO authority.
        val caller=currentCoroutineContext()
        if(caller[Operation]?.owner===this||ownsJob(caller[Job])){
            requestStop(false)
            return Outcome.Failed(failed("Cannot join this observed owner's own operation"))
        }
        return withContext(NonCancellable) {
        abort()
        calls.withLock {
            val state = snapshot()
            if (state.state == ObservedReadState.CLOSED) return@withLock Outcome.Success(Unit)
            if (state.state == ObservedReadState.CLOSE_FAILED) return@withLock Outcome.Failed(state.failure!!)
            try {
                synchronized(lock) { task }?.join()
                closeActualAndJoin()
                synchronized(lock) { closeFailure }?.let { throw StorageFailure(it) }
                scope.cancel(); scope.coroutineContext[Job]!!.join()
                change { it.copy(state = ObservedReadState.CLOSED) }; registry.closed(slot)
                try { closedConfirmed() }
                catch(primary:Throwable) {
                    // Even a non-Exception publication fault must not leave CLOSED as
                    // a later successful no-op. The actual issuer keeps its recovery
                    // record; registry release did not acknowledge that publication.
                    val failure=failed("Owned read custody publication remains unconfirmed")
                    change { it.copy(state=ObservedReadState.CLOSE_FAILED,failure=failure) }
                    throw primary
                }
                Outcome.Success(Unit)
            } catch (_: Exception) {
                val failure = failed("Owned read closure remains unconfirmed")
                change { it.copy(state = ObservedReadState.CLOSE_FAILED, failure = failure) }
                Outcome.Failed(failure)
            }
        }
        }
    }
    private fun ownsJob(caller:Job?):Boolean{
        if(caller==null)return false
        val original=synchronized(lock){task}?:return false
        val pending=java.util.ArrayDeque<Job>();val seen=java.util.IdentityHashMap<Job,Unit>()
        pending.add(original)
        while(pending.isNotEmpty()){
            val actual=pending.removeFirst();if(actual===caller)return true
            if(seen.put(actual,Unit)!=null)continue
            if(seen.size>=1024)return true // Refuse uncertain ancestry, never guess safe retirement.
            val children=actual.children.iterator()
            while(children.hasNext()){if(pending.size>=1024)return true;pending.add(children.next())}
        }
        return false
    }
}
