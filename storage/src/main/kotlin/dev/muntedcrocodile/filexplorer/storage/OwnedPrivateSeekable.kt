package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Frozen original monotonic deadline. Counts are observed private bytes/work, not wire cost. */
data class PrivateSeekBounds(val maxReadBytes: Long, val maxReadCalls: Long, val maxSeeks: Long, val deadlineNanos: Long) {
    init { require(maxReadBytes > 0 && maxReadCalls in 1..1000000 && maxSeeks in 0..1000000) }
}
enum class PrivateSeekState { OPENING, OPEN, FINISHED, CLOSING, CLOSED, CLOSE_FAILED }
data class PrivateSeekSnapshot(val id: String, val state: PrivateSeekState, val observedBytes: Long, val readCalls: Long, val seeks: Long, val unsupportedWorker: Boolean)
data class PrivateSeekReceipt(val id: String, val source: SourceObject, val before: DirectoryEntry, val after: DirectoryEntry, val observedBytes: Long, val readCalls: Long, val seeks: Long)

/** Actual task/FD owner. Codec channel is an operation-thread-only alias, never the
 * owning close authority. Foreign/hidden workers poison retirement and retain owner. */
class OwnedPrivateSeekable internal constructor(private val producer: PrivateContentProducer,
    internal val namespace: PrivateContentNamespace, private val seal: PrivateContentSeal, private val bounds: PrivateSeekBounds) {
    val id: String = UUID.randomUUID().toString()
    internal val resource = PrivateIoResource(namespace.member.gate)
    private val lock = Any(); private val calls = Mutex(); private val closure = Mutex()
    private var state = PrivateSeekState.OPENING
    private var failed: Failure? = null
    private var stopped = false; private var unsupported = false; private var opened = false
    private var bytes = 0L; private var reads = 0L; private var seeks = 0L; private var position = 0L
    private var scopeJob: CompletableJob? = null; private var scope: CoroutineScope? = null; private var task: Deferred<*>? = null
    private var operation: Operation? = null
    private var aliasClosed = false
    private var before: DirectoryEntry? = null
    private val codecs = ArrayList<PrivateCodecAcquisition>()
    private var cleanupJob: CompletableJob? = null
    private var cleanupTask: Deferred<*>? = null
    private var cleanupOperation: Operation? = null
    private val operationKey = object : CoroutineContext.Key<Marker> {}
    private class Marker(key: CoroutineContext.Key<Marker>, val owner: OwnedPrivateSeekable) : AbstractCoroutineContextElement(key), NegativeRetirementContext
    private class Operation(val thread: Thread, val job: Job)
    init { namespace.member.gate.retainSeek(this) } // BEFORE any scope/task/native slot.
    fun snapshot(): PrivateSeekSnapshot = synchronized(lock) { PrivateSeekSnapshot(id, state, bytes, reads, seeks, unsupported) }
    internal fun onOperationThread() = synchronized(lock) { operation?.thread === Thread.currentThread() || cleanupOperation?.thread === Thread.currentThread() }
    private var treeSource:NativeTreeSourceWork?=null
    private val treeSettlementLock=Mutex()
    private var treeSettlement:Outcome<Unit>?=null
    internal fun bindTreeSource(work:NativeTreeSourceWork){
        require(namespace.member.gate===work.producer.namespace.member.gate && namespace.context===work.producer.namespace.context)
        synchronized(namespace.member.gate.monitor){producer.validateSeek(this)}
        synchronized(lock){check(treeSource==null&&scope==null&&!opened&&state==PrivateSeekState.OPENING);treeSource=work}
    }
    internal fun onTreeDataThread(work:NativeTreeSourceWork)=synchronized(lock){
        treeSource===work&&operation?.thread===Thread.currentThread()&&operation?.job?.isActive==true&&!stopped&&state==PrivateSeekState.OPEN
    }
    internal fun acknowledgedTreeSettlement(work:NativeTreeSourceWork):Boolean=synchronized(lock){treeSource===work&&treeSettlement is Outcome.Success}
    internal suspend fun settleTreeSource(work:NativeTreeSourceWork):Outcome<Unit> = treeSettlementLock.withLock{
        synchronized(lock){require(treeSource===work);treeSettlement?.let{return@withLock it}}
        val actual=producer.settleBorrowedSeekable(this)
        synchronized(lock){treeSettlement=actual};actual
    }
    private fun failed(message: String) = Failure(FailureCode.IO, message)
    private fun checkBounds() {
        if (stopped) throw CancellationException("Private codec operation aborted")
        failed?.let { throw StorageFailure(it) }
        if (unsupported) throw IOException("Private codec foreign worker use remains unconfirmed")
        if (System.nanoTime() - bounds.deadlineNanos >= 0) throw IOException("Original private seek deadline exhausted")
        if (Thread.currentThread().isInterrupted) throw CancellationException("Private codec thread interrupted")
    }
    private fun aliasOperation(requireOpenAlias: Boolean = true) = synchronized(lock) {
        if (cleanupOperation?.thread === Thread.currentThread())
            throw IOException("Private codec cleanup has close-only authority")
        if (operation?.thread !== Thread.currentThread()) {
            unsupported = true; throw IOException("Private codec asynchronous/escaped channel use unsupported")
        }
        operation!!.job.ensureActive(); checkBounds(); if (requireOpenAlias) check(!aliasClosed)
    }
    fun beginCodecAcquisition(): PrivateCodecAcquisition {
        aliasOperation(false)
        return synchronized(lock) { require(codecs.size < 8); PrivateCodecAcquisition(this).also { codecs += it } }
    }
    internal fun captureCodec(ticket: PrivateCodecAcquisition, actual: Any, closeActual: () -> Unit) = synchronized(lock) {
        // Capture immediately even if cancellation won since opaque constructor return.
        require(operation?.thread === Thread.currentThread() && codecs.any { it === ticket })
        check(ticket.actual == null && !ticket.attempted)
        ticket.actual = actual; ticket.closer = closeActual
    }
    internal fun closeCodec(ticket: PrivateCodecAcquisition) {
        aliasOperation(false)
        synchronized(lock) { require(codecs.any { it === ticket }) }
        closeCodecActual(ticket)
        synchronized(lock) {
            // SAME actual operation thread, after the tracked closer returned.
            // Reclaim live-child capacity, never work allowance or ticket identity.
            check(ticket.confirmed && ticket.attempted && ticket.failure == null)
            check(codecs.remove(ticket))
            ticket.actual = null; ticket.closer = null
        }
    }
    private fun closeCodecActual(ticket: PrivateCodecAcquisition) {
        synchronized(lock) {
            check(ticket.actual != null && ticket.closer != null)
            if (ticket.confirmed) return
            check(!ticket.attempted) { "Original codec close is unconfirmed; no retry" }
            ticket.attempted = true
        }
        try { ticket.closer!!.invoke(); synchronized(lock) { ticket.confirmed = true } }
        catch (primary: Throwable) { synchronized(lock) { ticket.failure = primary }; throw primary }
    }
    private suspend fun cleanupCodecs(): Boolean {
        val negative = currentCoroutineContext().negativeRetirementContext()
        var actual: Deferred<Boolean>? = null
        try {
            val job = SupervisorJob(); synchronized(lock) { cleanupJob = job }
            val scope = CoroutineScope(job + Dispatchers.IO)
            actual = scope.async(negative + Marker(operationKey, this), start = CoroutineStart.LAZY) {
                val operation = Operation(Thread.currentThread(), currentCoroutineContext()[Job]!!)
                synchronized(lock) { cleanupOperation = operation }
                try {
                    var known = true
                    for (ticket in synchronized(lock) { codecs.toList() }) {
                        if (synchronized(lock) { ticket.actual == null || ticket.closer == null || (ticket.attempted && !ticket.confirmed) }) { known = false; continue }
                        try { closeCodecActual(ticket) } catch (_: Throwable) { known = false }
                    }
                    known
                } finally { synchronized(lock) { cleanupOperation = null } }
            }
            synchronized(lock) { cleanupTask = actual }
            actual.start(); return actual.await()
        } catch (_: Throwable) { return false }
        finally {
            withContext(NonCancellable) { actual?.join(); synchronized(lock) { cleanupJob }?.let { it.cancel(); it.join() } }
        }
    }
    /** Decoder/KDF work hooks call this INSIDE io, so actual owned-task abort and
     * original frozen deadline apply even between preads. Never a positive permit. */
    fun checkpoint() { aliasOperation(false) }
    private val alias = object : SeekableByteChannel {
        override fun isOpen() = synchronized(lock) { !aliasClosed && state != PrivateSeekState.CLOSED }
        override fun close() { synchronized(lock) { aliasClosed = true } } // Reference only, NO raw close.
        override fun size(): Long { aliasOperation(); return seal.sizeBytes }
        override fun position(): Long { aliasOperation(); return synchronized(lock) { position } }
        override fun position(newPosition: Long): SeekableByteChannel {
            aliasOperation(); synchronized(lock) {
                require(newPosition in 0..seal.sizeBytes)
                if (seeks >= bounds.maxSeeks) throw IOException("Private seek count exhausted")
                seeks = Math.addExact(seeks, 1); position = newPosition
            }; return this
        }
        override fun truncate(size: Long): SeekableByteChannel = throw UnsupportedOperationException("Private codec input is read-only")
        override fun write(src: ByteBuffer): Int = throw UnsupportedOperationException("Private codec input is read-only")
        override fun read(dst: ByteBuffer): Int {
            aliasOperation(); if (dst.isReadOnly) throw java.nio.ReadOnlyBufferException(); if (!dst.hasRemaining()) return 0
            val request = synchronized(lock) {
                if (reads >= bounds.maxReadCalls || bytes >= bounds.maxReadBytes) throw IOException("Private seek read allowance exhausted; EOF unknown")
                reads = Math.addExact(reads, 1)
                minOf(dst.remaining().toLong(), 32768L, bounds.maxReadBytes - bytes).toInt()
            }
            val owned = ByteArray(request)
            try {
                val n = synchronized(namespace.member.gate.monitor) { resource.requireOpen(); NativePrivateIo.read0(resource.token, owned, request, position) }
                if (n < 0) nativeResult(-n); check(n in 0..request)
                synchronized(lock) { bytes = Math.addExact(bytes, n.toLong()); position = Math.addExact(position, n.toLong()) }
                aliasOperation(); if (n > 0) dst.put(owned, 0, n)
                return if (n == 0) -1 else n
            } catch (primary: Throwable) {
                synchronized(lock) { if (failed == null) failed = failed("Private seek read work remains unconfirmed") }
                throw primary
            } finally { owned.fill(0) }
        }
    }
    private suspend fun <T> perform(action: suspend () -> T): T {
        val negative = currentCoroutineContext().negativeRetirementContext()
        val actual = synchronized(lock) {
            checkBounds()
            if (scope == null) { val job = SupervisorJob(); scopeJob = job; scope = CoroutineScope(job + Dispatchers.IO) }
            scope!!.async(negative + Marker(operationKey, this), start = CoroutineStart.LAZY) { action() }.also { task = it }
        }
        try { actual.start(); return actual.await() }
        catch (cancel: CancellationException) { abort(); throw cancel }
        finally { withContext(NonCancellable) { actual.join() }; synchronized(lock) { if (task === actual) task = null } }
    }
    internal suspend fun open(retain: (OwnedPrivateSeekable) -> Unit): Outcome<Unit> {
        var callbackFailure = false
        try {
            try { retain(this) } catch (primary: Throwable) { callbackFailure = true; throw primary }
            calls.withLock { perform {
                synchronized(namespace.member.gate.monitor) {
                    producer.validateSeek(this); checkBounds(); namespace.member.gate.reserve(resource)
                    nativeResult(NativePrivateIo.contentBorrow0(resource.token, producer.resource.token))
                    val observed = validateHeld(); synchronized(lock) { before = observed; opened = true; state = PrivateSeekState.OPEN }
                }
            } }
            return Outcome.Success(Unit)
        } catch (primary: Throwable) {
            withContext(NonCancellable) { val closed = closeAndJoin(); if (closed is Outcome.Failed) primary.addSuppressed(IOException("Actual private seek cleanup retained")) }
            if (callbackFailure || primary is CancellationException || primary !is Exception) throw primary
            return Outcome.Failed(if (primary is StorageFailure) primary.failure else failed("Private seek opening unavailable"))
        }
    }
    private fun validateHeld(): DirectoryEntry {
        val actual = heldEntry(seal.source.location as Location.Local, resource.stat(false), namespace.context.bootId, "android-local-v1")
        validateEvidence(actual.evidence, seal.source.expected)
        if (actual.evidence.sizeBytes != seal.source.expected.sizeBytes || actual.evidence.modified != seal.source.expected.modified)
            fail(FailureCode.CHANGED, "Original private seek source changed")
        return actual
    }
    suspend fun <T> io(action: (SeekableByteChannel) -> T): T {
        if (onOperationThread() || currentCoroutineContext()[operationKey]?.owner === this) throw IOException("Cannot reenter owned private codec operation")
        return calls.withLock {
            synchronized(lock) { check(opened && state == PrivateSeekState.OPEN); checkBounds() }
            perform {
                val actual = Operation(Thread.currentThread(), currentCoroutineContext()[Job]!!)
                synchronized(lock) { checkBounds(); operation = actual }
                try { action(alias) } finally { synchronized(lock) { operation = null } }
            }
        }
    }
    suspend fun finish(): Outcome<PrivateSeekReceipt> {
        if (onOperationThread() || currentCoroutineContext()[operationKey]?.owner === this)
            return Outcome.Failed(failed("Cannot finish private codec from its own operation"))
        return calls.withLock {
        try {
            val after = perform { synchronized(namespace.member.gate.monitor) { validateHeld() } }
            synchronized(lock) { checkBounds(); check(state == PrivateSeekState.OPEN); state = PrivateSeekState.FINISHED; Outcome.Success(PrivateSeekReceipt(id, seal.source, before!!, after, bytes, reads, seeks)) }
        } catch (cancel: CancellationException) { throw cancel }
          catch (_: Exception) {
              val reason = failed("Private seek original-source finish failed")
              synchronized(lock) { if (failed == null) failed = reason }
              Outcome.Failed(reason)
          }
    }
    }
    fun abort() {
        val job = synchronized(lock) { stopped = true; task }
        job?.cancel()
    }
    suspend fun closeAndJoin(): Outcome<Unit> {
        if (onOperationThread() || currentCoroutineContext()[operationKey]?.owner === this)
            return Outcome.Failed(failed("Cannot join private codec operation from itself/child"))
        return withContext(NonCancellable + Dispatchers.IO) { closure.withLock {
            synchronized(lock) {
                if (state == PrivateSeekState.CLOSED) return@withLock Outcome.Success(Unit)
                if (state == PrivateSeekState.CLOSE_FAILED) return@withLock Outcome.Failed(failed!!)
                stopped = true; state = PrivateSeekState.CLOSING
            }
            abort()
            var joined = true
            try { synchronized(lock) { scopeJob }?.let { it.cancel(); it.join() } }
            catch (_: Throwable) { joined = false }
            calls.withLock {
                val codecsKnown = if (joined) cleanupCodecs() else false
                val result = if (joined) resource.closeNow() else Outcome.Failed(failed("Actual codec operation join unconfirmed"))
                if (result is Outcome.Failed || !codecsKnown || synchronized(lock) { unsupported }) {
                    val reason = if (result is Outcome.Failed) result.failure else failed("Actual codec allocation/close remains unconfirmed")
                    synchronized(lock) { failed = reason; state = PrivateSeekState.CLOSE_FAILED }; return@withLock Outcome.Failed(reason)
                }
                try {
                    namespace.member.gate.retireSeek(this@OwnedPrivateSeekable)
                    synchronized(lock) { state = PrivateSeekState.CLOSED }; Outcome.Success(Unit)
                } catch (_: Throwable) {
                    val reason = failed("Private codec registry publication remains unconfirmed")
                    synchronized(lock) { failed = reason; state = PrivateSeekState.CLOSE_FAILED }; Outcome.Failed(reason)
                }
            }
        } }
    }
}

/** Actual once-only construction claim. Caller cannot construct one or treat absence
 * of an object as no allocation. Throwable details remain private, never user logs. */
class PrivateCodecAcquisition internal constructor(private val owner: OwnedPrivateSeekable) {
    internal var actual: Any? = null
    internal var closer: (() -> Unit)? = null
    internal var attempted = false
    internal var confirmed = false
    internal var failure: Throwable? = null
    fun capture(actual: Any, closeActual: () -> Unit) = owner.captureCodec(this, actual, closeActual)
    fun closeCaptured() = owner.closeCodec(this)
}
