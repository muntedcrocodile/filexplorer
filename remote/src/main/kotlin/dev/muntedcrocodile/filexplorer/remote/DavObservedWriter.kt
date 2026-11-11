package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.RequestBody
import okio.BufferedSink
import java.util.concurrent.atomic.AtomicBoolean

/** One actual HTTP request, bounded backpressure, no placeholder/spool/replay. All callbacks
 * are descendants of task and closeAndJoin waits them. Sink count is exact only after finish. */
internal class DavObservedWriter(private val cap: Long,
    private val beforeRequest: suspend () -> Unit,
    private val open: (RequestBody) -> DavCall,
    private val complete: suspend (okhttp3.Response, Long?) -> ObservedPathMutationReceipt,
    private val released: () -> Unit) : ObservedPathStreamWriter {
    private data class Chunk(val bytes: ByteArray, val done: CompletableDeferred<Unit>)
    private val chunks = Channel<Chunk>(1)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val stopped = AtomicBoolean()
    @Volatile private var call: DavCall? = null
    private var task: Deferred<ObservedPathMutationReceipt>? = null
    private var count = 0L
    private var joined = false
    @Volatile private var closeFailure: Throwable? = null
    private fun start(): Deferred<ObservedPathMutationReceipt> {
        check(!stopped.get()) { "DAV writer aborted" }
        return task ?: scope.async {
            var actualCount = 0L; var bodyFinished = false
            val body = object : RequestBody() {
                override fun contentType(): okhttp3.MediaType? = null
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) = runBlocking {
                    for (chunk in chunks) {
                        try { sink.write(chunk.bytes); actualCount += chunk.bytes.size; chunk.done.complete(Unit) }
                        catch (e: Throwable) { chunk.done.completeExceptionally(e); throw e }
                    }
                    bodyFinished = true
                }
            }
            beforeRequest()
            val actual = open(body); call = actual
            if (stopped.get()) actual.close()
            try { val response = actual.executeJoined(); withContext(NonCancellable) { complete(response, if (bodyFinished) actualCount else null) } }
            finally {
                try { actual.close() } catch (failure: Throwable) { closeFailure = failure; throw failure }
                finally { chunks.cancel() }
            }
        }.also { task = it }
    }
    override suspend fun write(buffer: ByteArray, offset: Int, length: Int) = mutex.withLock {
        checkBounds(buffer, offset, length); check(!stopped.get())
        if (length.toLong() > cap - count) davReject(FailureCode.UNSUPPORTED, "Original DAV upload cap exhausted")
        val active = start()
        var n = 0
        try {
            while (n < length) {
                val size = minOf(32768, length - n); val chunk = Chunk(buffer.copyOfRange(offset + n, offset + n + size), CompletableDeferred())
                chunks.send(chunk)
                selectDone(chunk.done, active)
                n += size; count += size
            }
        } catch (e: CancellationException) { abort(); throw e }
    }
    private suspend fun selectDone(done: Deferred<Unit>, active: Deferred<ObservedPathMutationReceipt>) {
        kotlinx.coroutines.selects.select<Unit> {
            done.onAwait { }
            active.onAwait { davReject(FailureCode.AMBIGUOUS_OUTCOME, "DAV returned before complete request-body delivery") }
        }
    }
    override suspend fun finish(): ObservedPathMutationReceipt = mutex.withLock {
        val active = start(); chunks.close()
        try { active.await() } catch (e: CancellationException) { abort(); throw e }
    }
    override fun abort() {
        stopped.set(true); chunks.cancel()
        try { call?.close() } catch (failure: Throwable) { closeFailure = failure; throw failure }
    }
    override suspend fun closeAndJoin() = withContext(NonCancellable) { mutex.withLock {
        if (!joined) try {
            try { abort() } catch (_: Throwable) { } // signal failure remains sticky below
            task?.join(); scope.cancel()
            closeFailure?.let { throw IllegalStateException("DAV writer closure unconfirmed") }
            joined = true; released()
        } catch (failure: Throwable) { closeFailure = failure; throw failure }
    } }
}
