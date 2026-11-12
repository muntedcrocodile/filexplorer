package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Same original operation lease precedes credentials/metadata/socket allocation and follows
 * returned reader/writer. Unknown requests stay held, cannot be aged/adopted/retried.
 */
internal class DavBackendLease(private val registry: OwnedIoRegistry, private val backendId: String,
    kind: OwnedIoOperation, private val source: ObservedPathSource? = null,
    private val parent: ObservedPathDirectory? = null, private val attribution: Location? = source?.location,
    private val operationId: String? = null) {
    private val slot = when (val r = registry.reserve(kind)) {
        is Outcome.Success -> r.value; is Outcome.Failed -> throw WebDavIoException(r.failure)
    }
    private val lock = Any()
    private val closing = Mutex()
    private val actual = java.util.IdentityHashMap<DavOwnedTransport, Unit>()
    @Volatile private var phase = ObservedReadState.OPENING
    @Volatile private var failure: Failure? = null
    init { registry.attach(slot) { OwnedIoCustodyFact(slot.id, backendId, kind, operationId, null,
        source, parent, attribution, phase, failure) } }
    fun adopt(request: DavOwnedTransport): DavOwnedTransport = synchronized(lock) {
        if (phase in setOf(ObservedReadState.CLOSING, ObservedReadState.CLOSED, ObservedReadState.CLOSE_FAILED) || actual.isNotEmpty())
            davReject(FailureCode.UNSUPPORTED, "Owned DAV operation already has an actual request or retained uncertainty")
        actual[request] = Unit; phase = ObservedReadState.OPEN; request
    }
    fun abort() {
        val requests = synchronized(lock) { if (phase != ObservedReadState.CLOSE_FAILED && phase != ObservedReadState.CLOSED) phase = ObservedReadState.CLOSING; actual.keys.toList() }
        requests.forEach { it.signalClose() }
    }
    suspend fun retire(request: DavOwnedTransport) = withContext(NonCancellable) {
        val known = synchronized(lock) { actual.containsKey(request) }
        check(known)
        val result = request.awaitLocalRetirement()
        if (!result.retired || result.actualCalls != 0 || result.actualTlsCalls != 0 || result.nativeOutputCalls != 0 ||
            result.heldResults != 0 || !result.responseSourceClosed || !result.tlsCleanupComplete || !result.clientCleanupComplete || result.failed) {
            failure = Failure(FailureCode.AMBIGUOUS_OUTCOME, "Actual DAV local retirement unconfirmed"); phase = ObservedReadState.CLOSE_FAILED
            throw WebDavIoException(failure!!)
        }
        synchronized(lock) { actual.remove(request) }
    }
    suspend fun close() = withContext(NonCancellable) { closing.withLock {
        if (phase == ObservedReadState.CLOSED) return@withLock
        abort()
        val requests = synchronized(lock) { actual.keys.toList() }
        var first: Throwable? = null
        for (request in requests) try { retire(request) } catch (error: Throwable) { if (first == null) first = error }
        if (first != null || failure != null) {
            phase = ObservedReadState.CLOSE_FAILED
            throw WebDavIoException(failure ?: Failure(FailureCode.AMBIGUOUS_OUTCOME, "Actual DAV cleanup unconfirmed"))
        }
        phase = ObservedReadState.CLOSED; registry.closed(slot)
    } }
}
