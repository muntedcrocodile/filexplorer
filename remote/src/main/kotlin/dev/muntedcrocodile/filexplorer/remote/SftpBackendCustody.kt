package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Typed retirement, not isClosed/abort scheduling. Caller retains the actual c on failure. */
internal suspend fun retireSftp(c: SftpConnection) = withContext(NonCancellable) {
    c.close()
    val result = c.awaitLocalRetirement()
    if (!result.retired || result.rawClose != OwnedSshSocket.RawClose.CONFIRMED ||
        result.admittedCalls != 0 || result.nativeOutputCalls != 0 || result.heldResults != 0 || !result.cleanupComplete)
        reject(FailureCode.AMBIGUOUS_OUTCOME, "Owned SFTP actual local retirement unconfirmed")
}
/** Same preflight object owns actual connection before connect and survives lost delivery.
 * Unknown construction/retirement never releases the original reservation. */
internal class SftpBackendLease(private val registry: OwnedIoRegistry, private val backendId: String,
    kind: OwnedIoOperation, private val source: ObservedPathSource? = null,
    private val parent: ObservedPathDirectory? = null, private val attribution: Location? = source?.location,
    private val operationId: String? = null) {
    private val closing = Mutex()
    private val slot = when (val result = registry.reserve(kind)) {
        is Outcome.Success -> result.value
        is Outcome.Failed -> throw SftpIoException(result.failure)
    }
    @Volatile private var phase = ObservedReadState.OPENING
    @Volatile private var failure: Failure? = null
    @Volatile var actual: SftpConnection? = null
        private set
    @Volatile private var canonicalRetirement: (suspend () -> Unit)? = null
    init { registry.attach(slot) { OwnedIoCustodyFact(slot.id, backendId, kind, operationId, null,
        source, parent, attribution, phase, failure) } }
    fun attach(c: SftpConnection) { check(actual == null); actual = c; phase = ObservedReadState.OPEN }
    /** Trusted backend binds its SAME already-reserved canonical owner BEFORE allocation.
     * This is an actual issuer closure, never caller facts or a replacement pathname. */
    fun bindCanonicalRetirement(retire: suspend () -> Unit) {
        check(actual == null && canonicalRetirement == null); canonicalRetirement = retire
    }
    fun failed() { failure = Failure(FailureCode.AMBIGUOUS_OUTCOME, "SFTP preflight/local retirement remains unconfirmed"); phase = ObservedReadState.CLOSE_FAILED }
    suspend fun close() = withContext(NonCancellable) { closing.withLock {
        if (phase == ObservedReadState.CLOSED) return@withLock
        if (phase == ObservedReadState.CLOSE_FAILED) throw SftpIoException(failure!!)
        phase = ObservedReadState.CLOSING
        try {
            val canonical = canonicalRetirement
            if(canonical != null) canonical()
            else {
                val c = actual ?: run { failed(); throw SftpIoException(failure!!) }
                retireSftp(c)
            }
            phase = ObservedReadState.CLOSED; registry.closed(slot)
        } catch (error: Throwable) { failed(); throw error }
    } }
}
