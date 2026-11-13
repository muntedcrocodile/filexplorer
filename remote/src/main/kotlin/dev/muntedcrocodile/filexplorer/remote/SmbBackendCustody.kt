package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Typed retirement, not isClosed/abort scheduling. Caller retains the actual c on failure. */
internal suspend fun retireSmb(c: SmbConnection) = withContext(NonCancellable) {
    c.close()
    val result = c.awaitLocalRetirement()
    if (!result.retired || result.rawClose != OwnedSmbSocket.RawClose.CONFIRMED ||
        result.calls != 0 || result.nativeOutputCalls != 0 || result.heldResults != 0 || !result.cleanupComplete)
        smbReject(FailureCode.AMBIGUOUS_OUTCOME, "Owned SMB actual local retirement unconfirmed")
}
/** Same preflight object owns actual connection before connect and survives lost delivery.
 * Unknown construction/retirement never releases the original reservation. */
internal class SmbBackendLease(private val registry: OwnedIoRegistry, private val backendId: String,
    kind: OwnedIoOperation, private val source: ObservedPathSource? = null,
    private val parent: ObservedPathDirectory? = null, private val attribution: Location? = source?.location,
    private val operationId: String? = null) {
    private val closing = Mutex()
    private val slot = when (val result = registry.reserve(kind)) {
        is Outcome.Success -> result.value
        is Outcome.Failed -> throw SmbIoException(result.failure)
    }
    private val resources = java.util.Collections.synchronizedList(ArrayList<AutoCloseable>())
    fun <T : AutoCloseable> track(actual: T): T { resources.add(actual); return actual }
    @Volatile private var phase = ObservedReadState.OPENING
    @Volatile private var failure: Failure? = null
    @Volatile var actual: SmbConnection? = null
        private set
    @Volatile private var canonicalRetirement: (suspend () -> Unit)? = null
    init { registry.attach(slot) { OwnedIoCustodyFact(slot.id, backendId, kind, operationId, null,
        source, parent, attribution, phase, failure) } }
    fun attach(c: SmbConnection) { check(actual == null); actual = c; phase = ObservedReadState.OPEN }
    fun bindCanonicalRetirement(retire: suspend () -> Unit) {
        check(actual == null && canonicalRetirement == null); canonicalRetirement = retire
    }
    fun failed() { failure = Failure(FailureCode.AMBIGUOUS_OUTCOME, "SMB preflight/local retirement remains unconfirmed"); phase = ObservedReadState.CLOSE_FAILED }
    suspend fun close() = withContext(NonCancellable) { closing.withLock {
        if (phase == ObservedReadState.CLOSED) return@withLock
        if (phase == ObservedReadState.CLOSE_FAILED) throw SmbIoException(failure!!)
        phase = ObservedReadState.CLOSING
        try {
            val canonical = canonicalRetirement
            if(canonical != null) canonical()
            else {
                val c = actual ?: run { failed(); throw SmbIoException(failure!!) }
                retireSmb(c)
            }
            resources.clear(); phase = ObservedReadState.CLOSED; registry.closed(slot)
        } catch (error: Throwable) { failed(); throw error }
    } }
}
