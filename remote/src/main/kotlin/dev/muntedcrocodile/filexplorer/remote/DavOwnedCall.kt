package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.negativeRetirementContext
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.Response
import okhttp3.ResponseBody
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer

/** Actual call/task/response custody ONLY. Network use is owned by DavOwnedTransport.
 * Its production beforeCancel hook is mandatory; default{} is only for private-file tests.
 * In particular,
 * CALL_AND_RESPONSE_SETTLED is NOT raw socket/TLS retirement, remote CLOSE, or durability.
 * The future backend must retain this object before invoking execute or any call factory.
 * It must keep it after uncertainty and additionally establish actual transport retirement.
 */
internal class DavOwnedCall(private val beforeCancel: () -> Unit = {}, private val create: ((Response) -> Response) -> Call) {
    enum class Phase { RESERVED, ACTIVE, STOPPING, CALL_AND_RESPONSE_SETTLED, CLOSE_FAILED }
    data class Snapshot(val phase: Phase, val actualCallCaptured: Boolean, val actualResponseCaptured: Boolean,
        val actualTaskRunning: Boolean, val cancelAttempted: Boolean, val responseSourceCloseAttempted: Boolean)
    private val lock = Any()
    private val closeMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var task: Deferred<*>? = null
    private var call: Call? = null
    private var response: Response? = null
    private var returned: Response? = null
    private var actualSource: BufferedSource? = null
    private var responseCallback: (suspend (Response) -> Unit)? = null
    private var stopped = false
    private var executed = false
    private var cancelAttempted = false
    private var sourceCloseAttempted = false
    private var failure = false
    private var phase = Phase.RESERVED
    private var callbackNegative:kotlin.coroutines.CoroutineContext=kotlin.coroutines.EmptyCoroutineContext
    fun snapshot(): Snapshot = synchronized(lock) { Snapshot(phase, call != null, response != null,
        task?.isCompleted == false, cancelAttempted, sourceCloseAttempted) }

    /** Known response is adopted before ANY callback, suspension, abort check or delivery.
     * Callback is part of the actual task and settle waits it, including late mutation facts.
     */
    suspend fun execute(onResponse: suspend (Response) -> Unit = {}): Response = work {
        synchronized(lock) { check(!executed); executed = true; responseCallback = onResponse }
        val actual = create(::captureReturnedResponse)
        val stop = synchronized(lock) { call = actual; stopped }
        if (stop) { abort(); throw CancellationException("Owned DAV opening stopped") }
        val result = actual.execute()
        synchronized(lock) { check(returned === result) { "Owned DAV response must be captured by the actual client's outer interceptor" } }
        result
    }
    /** Caller must adopt resources acquired by its action into its enclosing owner before
     * suspension. This helper itself acquires only the actual response and its body source.
     */
    suspend fun <T> io(action: (Response) -> T): T = work {
        val actual = synchronized(lock) { returned } ?: error("No actual DAV response")
        action(actual)
    }
    private suspend fun <T> work(action: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        val caller=currentCoroutineContext()
        val negative=caller.negativeRetirementContext() + (caller[CanonicalProducer] ?: CanonicalProducer.onThread() ?: kotlin.coroutines.EmptyCoroutineContext)
        val active = synchronized(lock) {
            check(!stopped && task?.isCompleted != false) { "Owned DAV call stopped or busy" }
            callbackNegative=negative // ONLY negative lifetime elements; no positive JobUse/context.
            scope.async(context=negative,start = CoroutineStart.LAZY) {
                synchronized(lock) { check(!stopped) { "Owned DAV task stopped before acquisition" } }
                action()
            }.also { task = it; phase = Phase.ACTIVE }
        }
        active.start()
        try { return active.await() }
        catch (cancel: CancellationException) {
            abort()
            throw cancel
        } finally {
            // Never lose a result/late known-address callback merely because await was cancelled.
            withContext(NonCancellable) { active.join() }
        }
    }
    /** Called by the OWNED client's outer interceptor BEFORE RealCall's canceled-result
     * closeQuietly/discard branch. Captures actual body/source, masks library-triggered
     * source close until explicit settlement, and joins known-result capture in the actual
     * execute task. This guard conveys no transport closure or permission for later IO.
     */
    private fun captureReturnedResponse(actual: Response): Response {
        synchronized(lock) { check(response == null); response = actual }
        val source = try { actual.body.source() } catch (error: Throwable) {
            synchronized(lock) { failure = true }; throw error
        }
        synchronized(lock) { actualSource = source }
        val protectedSource = object : ForwardingSource(source) {
            override fun close() { /* Real source is retained for single explicit settlement. */ }
        }.buffer()
        val protectedBody = object : ResponseBody() {
            override fun contentType() = actual.body.contentType()
            override fun contentLength() = actual.body.contentLength()
            override fun source() = protectedSource
            override fun close() { /* Never lose a source-close failure through closeQuietly. */ }
        }
        val guarded = actual.newBuilder().body(protectedBody).build()
        synchronized(lock) { returned = guarded }
        val callback = synchronized(lock) { responseCallback } ?: error("No owned DAV response callback")
        // Synchronous OkHttp interceptor, on the already registered actual execute task.
        // No monitor is held; outer settle joins this exact callback even after caller cancel.
        val negative=synchronized(lock){callbackNegative}
        try { runBlocking(NonCancellable + negative) { callback(guarded) } }
        catch (error: Throwable) {
            // A known response with failed custody delivery must never become a healthy
            // settled owner merely because the execute task and source later close.
            synchronized(lock) { failure = true; phase = Phase.CLOSE_FAILED }
            throw error
        }
        return guarded
    }
    /** Only a cancellation signal. OkHttp can swallow raw native-close errors internally. */
    fun abort() {
        val actual = synchronized(lock) {
            stopped = true
            if (phase != Phase.CALL_AND_RESPONSE_SETTLED && phase != Phase.CLOSE_FAILED) phase = Phase.STOPPING
            call?.takeIf { !cancelAttempted }?.also { cancelAttempted = true }
        }
        // Production always supplies the actual nonblocking revoke-first transport hook.
        // Returning from this hook is never raw-close confirmation.
        try { beforeCancel() }
        catch (_: Throwable) { synchronized(lock) { failure = true; phase = Phase.CLOSE_FAILED } }
        if (actual != null) try { actual.cancel() }
        catch (_: Throwable) { synchronized(lock) { failure = true; phase = Phase.CLOSE_FAILED } }
    }
    /** Wait for the actual task, including late callbacks. No response/socket cleanup. */
    suspend fun joinActualCalls() = withContext(NonCancellable) { synchronized(lock) { task }?.join(); Unit }

    /** One actual response SOURCE close attempt, after actual work/callbacks have settled.
     * NETWORK integration MUST establish confirmed raw retirement before calling this:
     * a response-source close can itself trigger provider cleanup. The transport's typed
     * retirement combines this with actual raw/TLS/cleanup evidence.
     * Response.close/ResponseBody.close use closeQuietly and cannot certify source closure.
     * A source close failure is sticky; the same actual response remains strongly retained.
     * Even success here conveys no raw socket/TLS closure or cleanup-write permission.
     */
    suspend fun settleCallAndResponse() = withContext(NonCancellable) { closeMutex.withLock {
        abort()
        joinActualCalls()
        val actual = synchronized(lock) {
            actualSource?.takeIf { !sourceCloseAttempted }?.also { sourceCloseAttempted = true }
        }
        if (actual != null) try { actual.close() }
        catch (_: Throwable) { synchronized(lock) { failure = true } }
        scope.cancel()
        synchronized(lock) {
            phase = if (failure) Phase.CLOSE_FAILED else Phase.CALL_AND_RESPONSE_SETTLED
            if (failure) throw IllegalStateException("Owned DAV call/response closure unconfirmed")
        }
    } }
}
