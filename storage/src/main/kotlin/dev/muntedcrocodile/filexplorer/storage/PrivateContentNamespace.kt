package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.util.IdentityHashMap

/** Actual ARCHIVE_OUTPUT issuer only. This does not issue managed-job admission, seal
 * the App graph, authorize a control read or adopt a preexisting private pathname. */
class PrivateContentNamespace private constructor(
    internal val member: PrivateIoMember,
    private val binding: PrivateIoStoreBinding,
    private val actualProducerOwner: Any,
    internal val context: LocalStrictEvidenceContext,
) {
    private val producers = ArrayList<PrivateContentProducer>()
    companion object {
        fun openArchive(member: PrivateIoMember, binding: PrivateIoStoreBinding,
            actualProducerOwner: Any, context: LocalStrictEvidenceContext,
            retain: (PrivateContentNamespace) -> Unit): PrivateContentNamespace {
            val namespace = PrivateContentNamespace(member, binding, actualProducerOwner, context)
            retain(namespace) // Actual namespace before validation/metadata IO.
            namespace.validate()
            return namespace
        }
    }
    internal suspend fun openBorrowedStrict(request: StrictReadRequest, admission: PrivateReadAdmission,
        registry: OwnedIoRegistry, slot: OwnedIoRegistry.Slot, retain: (OwnedStrictRead) -> Unit): Outcome<Unit> {
        val holder = ArchiveBorrowedStrictOwner(this, request.owned(), admission, registry, slot)
        if (admission is ArchiveBorrowAdmission && admission.namespace === this) admission.producer.attach(admission, holder)
        return holder.open(retain)
    }
    internal fun retireDisposed(actual: PrivateContentProducer) = synchronized(member.gate.monitor) {
        check(actual.state() == PrivateContentProducerState.DISPOSED && producers.any { it === actual })
        producers.remove(actual); Unit
    }
    internal fun validate() {
        member.gate.requireEvidence(context)
        binding.requireMember(member)
        member.gate.validateStoreBinding(binding, actualProducerOwner)
    }
    fun createArchiveOutput(rawName: String, maxBytes: Long, maxBorrowBytes: Long = 0, retain: (PrivateContentProducer) -> Unit): PrivateContentProducer {
        val name = privateComponentBytes(rawName); require(maxBytes >= 0 && maxBorrowBytes >= 0)
        val producer = synchronized(member.gate.monitor) {
            validate(); require(producers.size < 64)
            PrivateContentProducer(this, rawName, maxBytes, maxBorrowBytes).also { producers += it; member.gate.reserve(it.resource) }
        }
        retain(producer)
        synchronized(member.gate.monitor) {
            validate(); producer.resource.requireOpen()
            nativeResult(NativePrivateIo.contentCreate0(producer.resource.token, member.resource.token, name))
            producer.created()
        }
        return producer
    }
}

enum class PrivateContentProducerState { OPENING, WRITING, SEALING, SEALED, CLEANUP_SEALED, FROZEN, DISPOSED, UNKNOWN }
/** A hash is actual readback evidence, not immutable object identity or durability. */
data class PrivateContentSeal(val source: SourceObject, val sizeBytes: Long, val sha256: String)
/** Disposal evidence ONLY: intentionally no SourceObject, Location or read permit. */
data class PrivateCleanupSealReceipt(val sizeBytes: Long, val sha256: String)
class PrivateContentProducer internal constructor(internal val namespace: PrivateContentNamespace,
    private val rawName: String, private val maxBytes: Long, private var borrowBudget: Long) {
    internal val resource = PrivateIoResource(namespace.member.gate)
    private var state = PrivateContentProducerState.OPENING
    private var written = 0L
    private var actualSeal: PrivateContentSeal? = null
    private val permits = IdentityHashMap<ArchiveBorrowAdmission, OwnedStrictRead?>()
    private var frozen = false
    private var disposition: PrivateContentDisposition? = null
    private val seeks = IdentityHashMap<OwnedPrivateSeekable, PrivateSeekBounds>()
    suspend fun dispose(retainActualDisposition: (PrivateContentDisposition) -> Unit): Outcome<Unit> {
        if (currentCoroutineContext().fold(false) { denied, element -> denied || element is NegativeRetirementContext } || namespace.member.gate.onSeekThread())
            return Outcome.Failed(Failure(FailureCode.IO, "Cannot dispose private output from owned codec operation"))
        val actual = synchronized(namespace.member.gate.monitor) {
            if (disposition != null || state !in setOf(PrivateContentProducerState.SEALED, PrivateContentProducerState.CLEANUP_SEALED, PrivateContentProducerState.FROZEN))
                return Outcome.Failed(Failure(FailureCode.IO, "Private output disposal already attempted or source unknown; no replay"))
            PrivateContentDisposition(this, namespace).also { disposition = it }
        }
        return actual.start(retainActualDisposition)
    }
    internal fun dispositionConfirmed(actual: PrivateContentDisposition) = synchronized(namespace.member.gate.monitor) {
        check(disposition === actual && frozen && permits.values.all { it == null } && seeks.isEmpty())
        permits.clear()
        state = PrivateContentProducerState.DISPOSED
        namespace.retireDisposed(this)
    }
    suspend fun openBorrowedSeekable(bounds: PrivateSeekBounds, retainActual: (OwnedPrivateSeekable) -> Unit): Outcome<Unit> {
        val owner = synchronized(namespace.member.gate.monitor) {
            namespace.validate(); check(!frozen && state == PrivateContentProducerState.SEALED)
            require(permits.size + seeks.size < 32 && bounds.maxReadBytes <= borrowBudget)
            borrowBudget -= bounds.maxReadBytes
            OwnedPrivateSeekable(this, namespace, actualSeal!!, bounds).also { seeks[it] = bounds }
        }
        return owner.open(retainActual)
    }
    internal fun validateSeek(actual: OwnedPrivateSeekable) {
        require(seeks.containsKey(actual) && !frozen && state == PrivateContentProducerState.SEALED)
        namespace.validate(); resource.requireOpen()
    }
    suspend fun settleBorrowedSeekable(actual: OwnedPrivateSeekable): Outcome<Unit> {
        if (!synchronized(namespace.member.gate.monitor) { seeks.containsKey(actual) })
            return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Private seek owner is foreign"))
        val original = actual.snapshot()
        val closed = actual.closeAndJoin(); if (closed is Outcome.Failed) return closed
        val after = actual.snapshot()
        if (after.state != PrivateSeekState.CLOSED || after.id != original.id)
            return Outcome.Failed(Failure(FailureCode.IO, "Private seek settlement publication unconfirmed"))
        synchronized(namespace.member.gate.monitor) { seeks.remove(actual) }
        return Outcome.Success(Unit)
    }
    /** Explicit one-operation upper bound, nonrefundable across unused/cancelled permits. */
    fun borrowReadAdmission(maxObservedBytes: Long): PrivateReadAdmission {
        require(maxObservedBytes > 0)
        return synchronized(namespace.member.gate.monitor) {
            namespace.validate(); check(!frozen && state == PrivateContentProducerState.SEALED)
            // Snapshot publication can precede registry/issuer acknowledgement. Keep the
            // actual holder until freezeAndJoin checks its typed outcome; CLOSED facts
            // alone cannot evict a reader or refund this producer's custody allowance.
            require(permits.size + seeks.size < 32 && maxObservedBytes <= borrowBudget)
            borrowBudget -= maxObservedBytes // Reserve before granting, never refund/reopen/reset.
            ArchiveBorrowAdmission(namespace, this, actualSeal!!.source, maxObservedBytes).also { permits[it] = null }
        }
    }
    internal fun attach(admission: ArchiveBorrowAdmission, holder: OwnedStrictRead) = synchronized(namespace.member.gate.monitor) {
        if (!permits.containsKey(admission) || permits[admission] != null || admission.used || frozen) return@synchronized
        admission.used = true; permits[admission] = holder // BEFORE callback/actual task/acquisition.
    }
    internal fun validateRead(admission: ArchiveBorrowAdmission, holder: OwnedStrictRead, request: StrictReadRequest) {
        require(!frozen && state == PrivateContentProducerState.SEALED && permits[admission] === holder && admission.used)
        require(admission.namespace === namespace && admission.producer === this && request.source == actualSeal!!.source && request.maxObservedBytes <= admission.cap && request.offsetBytes == 0L)
        namespace.validate(); resource.requireOpen()
    }
    /** End only this exact issuer grant, never the whole producer or byte budget.
     * Unused revocation wins atomically against attach; attached reads require the
     * SAME actual holder's typed close/join and registry acknowledgement. */
    suspend fun settleBorrowedAdmission(admission: PrivateReadAdmission): Outcome<Unit> {
        val actual = synchronized(namespace.member.gate.monitor) {
            val permit = admission as? ArchiveBorrowAdmission
                ?: return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Foreign private admission"))
            if (permit.namespace !== namespace || permit.producer !== this || !permits.containsKey(permit))
                return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Original private admission is unavailable"))
            val reader = permits[permit]
            if (reader == null) {
                check(!permit.used)
                permit.used = true // Consumed/revoked BEFORE any future attach can win.
                permits.remove(permit)
                return Outcome.Success(Unit)
            }
            reader
        }
        return settleBorrowedRead(actual)
    }
    /** Retire ONLY a reader actually issued by this producer, after its typed join and
     * registry publication acknowledge success. A snapshot or a later no-op cannot stand
     * in for the first close result. No byte allowance is refunded. */
    suspend fun settleBorrowedRead(actual: OwnedStrictRead): Outcome<Unit> {
        val selected = synchronized(namespace.member.gate.monitor) {
            permits.entries.firstOrNull { it.value === actual }?.let { it.key to actual.snapshot() }
        } ?: return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Private reader is foreign or already retired"))
        val closed = actual.closeAndJoin()
        if (closed is Outcome.Failed) return closed
        val after = actual.snapshot()
        if (after.state != StrictReadState.CLOSED || after.id != selected.second.id || after.request != selected.second.request)
            return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Private reader close acknowledgement does not match"))
        synchronized(namespace.member.gate.monitor) {
            if (permits[selected.first] !== actual)
                return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Private reader custody changed during settlement"))
            permits.remove(selected.first)
        }
        return Outcome.Success(Unit)
    }
    /** Freeze first, then join SAME actual readers. No output disposal on any failure. */
    suspend fun freezeAndJoin(): Outcome<Unit> {
        if (currentCoroutineContext().fold(false) { denied, element -> denied || element is NegativeRetirementContext })
            return Outcome.Failed(Failure(FailureCode.IO, "Cannot retire a private producer/consumer from an owned operation"))
        if (synchronized(namespace.member.gate.monitor) { seeks.keys.any { it.onOperationThread() } })
            return Outcome.Failed(Failure(FailureCode.IO, "Cannot retire producer on its actual codec thread"))
        val captured = synchronized(namespace.member.gate.monitor) {
            frozen = true
            val error = NativePrivateIo.contentFreeze0(resource.token)
            if (error != 0) return Outcome.Failed(Failure(FailureCode.IO, "Private producer freeze remains unconfirmed"))
            state = PrivateContentProducerState.FROZEN
            permits.values.filterNotNull().toList() to seeks.keys.toList()
        }
        val readers = captured.first; val seekOwners = captured.second
        seekOwners.forEach { it.abort() }
        readers.forEach { it.abort() }
        for (actual in seekOwners) { val closed = settleBorrowedSeekable(actual); if (closed is Outcome.Failed) return closed }
        for (reader in readers) if (settleBorrowedRead(reader) is Outcome.Failed)
            return Outcome.Failed(Failure(FailureCode.IO, "Actual private reader closure remains unconfirmed"))
        return withContext(Dispatchers.IO) { resource.closeNow() }
    }

    internal fun created() { check(state == PrivateContentProducerState.OPENING); state = PrivateContentProducerState.WRITING }
    fun state(): PrivateContentProducerState = synchronized(namespace.member.gate.monitor) { state }
    /** Sequential bounded owned writes; original caller array is never retained. */
    fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        bounds(bytes, offset, length); require(length in 1..32768)
        val owned = bytes.copyOfRange(offset, offset + length)
        return try { synchronized(namespace.member.gate.monitor) {
            namespace.validate(); resource.requireOpen(); check(state == PrivateContentProducerState.WRITING)
            require(length.toLong() <= maxBytes - written)
            try {
                val n = NativePrivateIo.write0(resource.token, owned, written)
                if (n < 0) nativeResult(-n)
                check(n in 1..length); written = Math.addExact(written, n.toLong()); n
            } catch (primary: Throwable) { state = PrivateContentProducerState.UNKNOWN; throw primary }
        } } finally { owned.fill(0) }
    }
    /** Private implementation readback only; no caller path, expected hash or supplied
     * identity can substitute for actual native held stat and actual streamed bytes. */
    fun seal(chargeReadback: (requestedBytes: Int) -> Unit = {}): PrivateContentSeal = synchronized(namespace.member.gate.monitor) {
        namespace.validate(); resource.requireOpen(); check(state == PrivateContentProducerState.WRITING)
        state = PrivateContentProducerState.SEALING
        try {
            val readback = readbackSeal(chargeReadback)
            val location = Location.Local(AbsolutePath(namespace.member.sourceLocation.navigationPath.value.trimEnd('/') + "/" + rawName))
            val entry = heldEntry(location, readback.stat, namespace.context.bootId, "android-local-v1")
            PrivateContentSeal(SourceObject(entry.location, entry.evidence), readback.size, readback.sha256).also {
                actualSeal = it; state = PrivateContentProducerState.SEALED
            }
        } catch (primary: Throwable) { state = PrivateContentProducerState.UNKNOWN; throw primary }
    }
    /** Call only after the SAME worker joined and actual input/codec closes typed
     * success. The caller's original ledger reserves each requested private read
     * BEFORE work, including EOF probe; zero invokes its deadline/cancel check.
     * Callback facts never establish those positive ownership prerequisites. */
    fun sealForDisposal(chargeReadback: (requestedBytes: Int) -> Unit): Outcome<PrivateCleanupSealReceipt> = synchronized(namespace.member.gate.monitor) {
        if (state != PrivateContentProducerState.WRITING)
            return Outcome.Failed(Failure(FailureCode.IO, "Private partial is not acknowledged writing state; cleanup seal refused"))
        state = PrivateContentProducerState.SEALING
        try {
            chargeReadback(0); namespace.validate(); resource.requireOpen()
            // Freeze Native grants/writes BEFORE readback: a cleanup seal never
            // creates even a temporary sourceable/borrowable native interval.
            nativeResult(NativePrivateIo.contentFreeze0(resource.token)); frozen = true
            val readback = readbackSeal(chargeReadback)
            state = PrivateContentProducerState.CLEANUP_SEALED
            Outcome.Success(PrivateCleanupSealReceipt(readback.size, readback.sha256))
        } catch (primary: Throwable) {
            state = PrivateContentProducerState.UNKNOWN
            if (primary is java.util.concurrent.CancellationException || primary !is Exception) throw primary
            Outcome.Failed(if (primary is StorageFailure) primary.failure else Failure(FailureCode.IO, "Private cleanup seal remains unconfirmed; original partial retained"))
        }
    }
    private data class Readback(val size: Long, val stat: PrivateIoStat, val sha256: String)
    private fun readbackSeal(charge: (Int) -> Unit): Readback {
        val bytes = ByteArray(32768)
        try {
            charge(0)
            nativeResult(NativePrivateIo.force0(resource.token))
            charge(0)
            val before = resource.stat(false); before.requireRegular(); check(before.size == written)
            val digest = MessageDigest.getInstance("SHA-256"); var read = 0L
            while (read < written) {
                val request = minOf(bytes.size.toLong(), written - read).toInt()
                charge(request)
                val n = NativePrivateIo.read0(resource.token, bytes, request, read)
                if (n < 0) nativeResult(-n)
                check(n in 1..request); digest.update(bytes, 0, n); read = Math.addExact(read, n.toLong())
            }
            charge(1)
            check(NativePrivateIo.read0(resource.token, bytes, 1, read) == 0) // Actual EOF, not length inference.
            charge(0)
            val after = resource.stat(false)
            for (i in listOf(0, 1, 2, 3, 4, 5, 6, 10, 11, 12, 13)) check(before.values[i] == after.values[i])
            val hash = digest.digest()
            charge(0)
            nativeResult(NativePrivateIo.contentSeal0(resource.token, after.values, hash))
            return Readback(read, after, hash.joinToString("") { "%02x".format(it) })
        }
        finally { bytes.fill(0) }
    }
}

/** Concrete actual membership, not facts implementing the public marker. */
internal class ArchiveBorrowAdmission internal constructor(val namespace: PrivateContentNamespace,
    val producer: PrivateContentProducer, val source: SourceObject, val cap: Long) : PrivateReadAdmission {
    var used = false
    override fun toString() = "ArchiveBorrowAdmission(opaque)"
}
internal class ArchiveBorrowedStrictOwner(private val namespace: PrivateContentNamespace,
    private val request: StrictReadRequest, private val admission: PrivateReadAdmission,
    registry: OwnedIoRegistry, slot: OwnedIoRegistry.Slot) : OwnedStrictReadOwner(request, "android-local-v1", registry, slot) {
    private var actual: PrivateIoResource? = null
    private var position = 0L
    override suspend fun acquireStrict(): DirectoryEntry {
        val permit = admission as? ArchiveBorrowAdmission ?: unsupported("Concrete private output admission unavailable")
        synchronized(namespace.member.gate.monitor) { permit.producer.validateRead(permit, this, request) }
        val resource = ownResource({ PrivateIoResource(namespace.member.gate).also { namespace.member.gate.reserve(it) } }) {
            if (it.closeNow() is Outcome.Failed) fail(FailureCode.IO, "Private borrowed reader close unconfirmed")
        }
        actual = resource
        return synchronized(namespace.member.gate.monitor) {
            permit.producer.validateRead(permit, this, request); resource.requireOpen()
            nativeResult(NativePrivateIo.contentBorrow0(resource.token, permit.producer.resource.token))
            heldEntry(request.source.location as Location.Local, resource.stat(false), namespace.context.bootId, "android-local-v1")
        }
    }
    override suspend fun readStrictActual(buffer: ByteArray, length: Int): Int = synchronized(namespace.member.gate.monitor) {
        val resource = actual!!; resource.requireOpen()
        val n = NativePrivateIo.read0(resource.token, buffer, length, position)
        if (n < 0) nativeResult(-n)
        if (n > 0) position = Math.addExact(position, n.toLong())
        if (n == 0) -1 else n
    }
    override suspend fun inspectStrictAfter(): DirectoryEntry = synchronized(namespace.member.gate.monitor) {
        heldEntry(request.source.location as Location.Local, actual!!.stat(false), namespace.context.bootId, "android-local-v1")
    }
    override fun signalStrictAbort() {}
}
