package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.util.IdentityHashMap

/** Private catalog sink: parent keeps this and opaque tickets exclusively in its actual
 * post-v9-commit path. No interface/facts ticket, archive scope or reopened ref grants IO. */
class ManagedContentCatalogSession private constructor(internal val member: PrivateIoMember,
    private val binding: PrivateIoStoreBinding, private val actualJournalStore: Any, private val actualCatalog: Any,
    internal val context: LocalStrictEvidenceContext) {
    internal var native = 0L; private set
    private val productions = IdentityHashMap<Any, ManagedInputProducer>()
    companion object {
        fun open(member: PrivateIoMember, binding: PrivateIoStoreBinding, actualJournalStore: Any, actualCatalog: Any,
            context: LocalStrictEvidenceContext, retain: (ManagedContentCatalogSession) -> Unit): ManagedContentCatalogSession {
            val session = ManagedContentCatalogSession(member, binding, actualJournalStore, actualCatalog, context)
            retain(session)
            synchronized(member.gate.monitor) {
                session.validate(actualCatalog)
                val owner = binding.catalogOwner(member, actualJournalStore)
                session.native = managedHandle(NativePrivateIo.managedSession0(member.resource.token, owner.resource.token))
            }
            return session
        }
    }
    internal fun validate(catalog: Any) {
        require(catalog === actualCatalog)
        member.gate.requireEvidence(context); binding.requireMember(member)
        member.gate.validateStoreBinding(binding, actualJournalStore)
    }
    /** Call ONLY after this exact catalog durably committed PRODUCING. */
    fun beginProducing(catalog: Any, productionTicket: Any, rawName: String, maxBytes: Long,
        retain: (ManagedInputProducer) -> Unit): ManagedInputProducer {
        val name = privateComponentBytes(rawName); require(maxBytes >= 0)
        val producer = synchronized(member.gate.monitor) {
            require(catalog === actualCatalog && !productions.containsKey(productionTicket))
            validate(catalog); require(productions.size < 64)
            ManagedInputProducer(this, productionTicket, rawName, maxBytes).also { productions[productionTicket] = it; member.gate.reserve(it.resource) }
        }
        retain(producer)
        synchronized(member.gate.monitor) {
            validate(catalog); producer.resource.requireOpen()
            nativeResult(NativePrivateIo.managedCreate0(native, producer.resource.token, member.resource.token, name))
            producer.created = true
        }
        return producer
    }
    /** One JOB scope ever. Caller commits CLAIMED+actual JobID+full frozen request first. */
    fun claimSingleConsumer(catalog: Any, claimTicket: Any, producer: ManagedInputProducer,
        aggregateMaxBytes: Long, retain: (ManagedInputConsumer) -> Unit): ManagedInputConsumer {
        require(aggregateMaxBytes > 0)
        val consumer = synchronized(member.gate.monitor) {
            require(catalog === actualCatalog && productions[producer.productionTicket] === producer && producer.consumer == null)
            producer.requireSealed(); ManagedInputConsumer(this, producer, claimTicket).also { producer.consumer = it }
        }
        retain(consumer)
        synchronized(member.gate.monitor) {
            validate(catalog)
            consumer.native = managedHandle(NativePrivateIo.managedClaim0(native, producer.resource.token, aggregateMaxBytes))
        }
        return consumer
    }
    internal suspend fun openRead(request: StrictReadRequest, admission: PrivateReadAdmission,
        registry: OwnedIoRegistry, slot: OwnedIoRegistry.Slot, retain: (OwnedStrictRead) -> Unit): Outcome<Unit> {
        val holder = ManagedStrictOwner(this, request.owned(), admission, registry, slot)
        if (admission is ManagedReadPermit && admission.consumer.session === this) admission.consumer.attach(admission, holder)
        return holder.open(retain)
    }
    /** Parent-private post-DISPOSING-commit sink ONLY. This does not establish
     * future-admission freeze, catalog settlement or original job-scope join. */
    suspend fun disposeInput(catalog: Any, producer: ManagedInputProducer, dispositionTicket: Any,
        retain: (ManagedInputDisposition) -> Unit): Outcome<Unit> {
        if (currentCoroutineContext().fold(false) { denied, e -> denied || e is NegativeRetirementContext })
            return Outcome.Failed(Failure(FailureCode.IO, "Cannot dispose managed input from an owned operation"))
        val actual = synchronized(member.gate.monitor) {
            // Pure exact identity gates, BEFORE actual owner/task/metadata work.
            if (catalog !== actualCatalog || productions[producer.productionTicket] !== producer || producer.session !== this)
                return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Original managed catalog/production unavailable"))
            if (!producer.frozenForDisposal || producer.disposition != null)
                return Outcome.Failed(Failure(FailureCode.IO, "Managed input is not confirmed frozen or disposition already attempted"))
            ManagedInputDisposition(this, producer, dispositionTicket).also { producer.disposition = it }
        }
        return actual.start(retain)
    }
    internal fun dispositionConfirmed(producer: ManagedInputProducer, actual: ManagedInputDisposition) {
        check(productions[producer.productionTicket] === producer && producer.disposition === actual && producer.frozenForDisposal)
        producer.disposed = true
        productions.remove(producer.productionTicket)
    }
    internal fun validateOriginal() = validate(actualCatalog)
}

/** Not an archive producer: intentionally NO borrowReadAdmission/public reusable path. */
class ManagedInputProducer internal constructor(internal val session: ManagedContentCatalogSession,
    internal val productionTicket: Any, private val rawName: String, private val maxBytes: Long) {
    internal val resource = PrivateIoResource(session.member.gate)
    internal var consumer: ManagedInputConsumer? = null
    internal var created = false
    private var poisoned = false
    private var written = 0L
    private var seal: PrivateContentSeal? = null
    internal var frozenForDisposal = false; private set
    internal var disposition: ManagedInputDisposition? = null
    internal var disposed = false
    internal fun requireSealed(): PrivateContentSeal { check(created && !poisoned); return checkNotNull(seal) }
    fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        bounds(bytes, offset, length); require(length in 1..32768)
        val owned = bytes.copyOfRange(offset, offset + length)
        return try { synchronized(session.member.gate.monitor) {
            session.validateOriginal(); check(created && !poisoned && seal == null)
            require(length.toLong() <= maxBytes - written)
            try {
                val n = NativePrivateIo.write0(resource.token, owned, written)
                if (n < 0) nativeResult(-n); check(n in 1..length)
                written = Math.addExact(written, n.toLong()); n
            } catch (primary: Throwable) { poisoned = true; throw primary }
        } } finally { owned.fill(0) }
    }
    /** Parent commits returned actual source/hash/count as SEALED BEFORE Location escape. */
    fun seal(): PrivateContentSeal = synchronized(session.member.gate.monitor) {
        session.validateOriginal(); check(created && !poisoned && seal == null)
        val bytes = ByteArray(32768)
        try {
            nativeResult(NativePrivateIo.force0(resource.token))
            val before = resource.stat(false); check(before.size == written)
            var position = 0L; val digest = MessageDigest.getInstance("SHA-256")
            while (position < written) {
                val length = minOf(32768L, written - position).toInt()
                val n = NativePrivateIo.read0(resource.token, bytes, length, position)
                if (n < 0) nativeResult(-n); check(n in 1..length)
                digest.update(bytes, 0, n); position = Math.addExact(position, n.toLong())
            }
            check(NativePrivateIo.read0(resource.token, bytes, 1, position) == 0)
            val after = resource.stat(false)
            for (i in listOf(0, 1, 2, 3, 4, 5, 6, 10, 11, 12, 13)) check(before.values[i] == after.values[i])
            val hash = digest.digest(); nativeResult(NativePrivateIo.contentSeal0(resource.token, after.values, hash))
            val location = Location.Local(AbsolutePath(session.member.sourceLocation.navigationPath.value.trimEnd('/') + "/" + rawName))
            val entry = heldEntry(location, after, session.context.bootId, "android-local-v1")
            PrivateContentSeal(SourceObject(location, entry.evidence), position, hash.joinToString("") { "%02x".format(it) }).also { seal = it }
        } catch (primary: Throwable) { poisoned = true; throw primary }
        finally { bytes.fill(0) }
    }
    private fun validatedSealedEntry(): DirectoryEntry {
        session.validateOriginal(); val original = requireSealed()
        val current = heldEntry(original.source.location as Location.Local, resource.stat(false), session.context.bootId, "android-local-v1")
        validateEvidence(current.evidence, original.source.expected)
        if (current.evidence.sizeBytes != original.source.expected.sizeBytes || current.evidence.modified != original.source.expected.modified)
            fail(FailureCode.CHANGED, "Original managed seal facts changed")
        return current
    }
    private fun <T> inspectHeld(action: () -> T): Outcome<T> = try {
        synchronized(session.member.gate.monitor) { Outcome.Success(action()) }
    } catch (cancel: java.util.concurrent.CancellationException) { throw cancel }
      catch (failure: StorageFailure) { Outcome.Failed(failure.failure) }
      catch (_: Exception) { Outcome.Failed(Failure(FailureCode.IO, "Original managed seal inspection unavailable")) }
    /** Genuine CURRENT held metadata, validated against immutable original source. */
    fun inspectSealedEntry(): Outcome<DirectoryEntry> = inspectHeld { validatedSealedEntry() }
    /** Original seal preserved; no content read/path lookup/refresh. */
    fun inspectSealed(): Outcome<PrivateContentSeal> = inspectHeld { validatedSealedEntry(); requireSealed() }
    suspend fun freezeAndJoin(): Outcome<Unit> {
        if (currentCoroutineContext().fold(false) { denied, element -> denied || element is NegativeRetirementContext })
            return Outcome.Failed(Failure(FailureCode.IO, "Cannot retire a private producer/consumer from an owned operation"))
        synchronized(session.member.gate.monitor) {
            if (disposed) return Outcome.Failed(Failure(FailureCode.IO, "Managed input already disposed; no replay"))
            if (frozenForDisposal) return Outcome.Success(Unit) // SAME actual writer close already acknowledged.
        }
        consumer?.let { if (it.freezeAndJoin() is Outcome.Failed) return Outcome.Failed(Failure(FailureCode.IO, "Managed consumer closure unconfirmed")) }
        val frozen = synchronized(session.member.gate.monitor) { poisoned = true; NativePrivateIo.contentFreeze0(resource.token) }
        if (frozen != 0) return Outcome.Failed(Failure(FailureCode.IO, "Managed producer freeze remains unconfirmed"))
        return withContext(Dispatchers.IO) {
            val closed = resource.closeNow()
            if (closed is Outcome.Success) synchronized(session.member.gate.monitor) { frozenForDisposal = true }
            closed
        }
    }
}

/** SAME original job; several separately journaled read INTENTs, never a reusable path. */
class ManagedInputConsumer internal constructor(internal val session: ManagedContentCatalogSession,
    internal val producer: ManagedInputProducer, private val claimTicket: Any) {
    internal var native = 0L
    private var frozen = false
    private val intents = IdentityHashMap<Any, ManagedReadPermit>()
    private val readers = IdentityHashMap<ManagedReadPermit, OwnedStrictRead?>()
    /** Only the original catalog's private post-read-INTENT-commit path calls this. */
    fun readIntent(catalog: Any, exactClaimTicket: Any, readIntentTicket: Any, cap: Long): PrivateReadAdmission {
        require(cap > 0)
        return synchronized(session.member.gate.monitor) {
            require(exactClaimTicket === claimTicket && !frozen && !intents.containsKey(readIntentTicket))
            session.validate(catalog); require(readers.size < 32 && intents.size < 256)
            val permit = ManagedReadPermit(this, producer.requireSealed().source, cap)
            intents[readIntentTicket] = permit; readers[permit] = null
            permit.native = managedHandle(NativePrivateIo.managedPermit0(session.native, producer.resource.token, native, cap))
            permit
        }
    }
    internal fun attach(permit: ManagedReadPermit, holder: OwnedStrictRead) = synchronized(session.member.gate.monitor) {
        if (frozen || !readers.containsKey(permit) || readers[permit] != null || permit.used) return@synchronized
        permit.used = true; readers[permit] = holder
    }
    internal fun validateRead(permit: ManagedReadPermit, holder: OwnedStrictRead, request: StrictReadRequest) {
        require(!frozen && readers[permit] === holder && permit.used && permit.consumer === this && request.source == permit.source && request.maxObservedBytes <= permit.cap && request.offsetBytes == 0L)
        session.validateOriginal(); producer.requireSealed()
    }
    suspend fun settleRead(reader: OwnedStrictRead): Outcome<Unit> {
        val entry = synchronized(session.member.gate.monitor) { readers.entries.firstOrNull { it.value === reader }?.key }
            ?: return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Reader does not belong to original managed consumer"))
        val before = reader.snapshot()
        val closed = reader.closeAndJoin()
        if (closed is Outcome.Failed) return closed
        val after = reader.snapshot()
        if (after.state != StrictReadState.CLOSED || after.id != before.id || after.request != before.request)
            return Outcome.Failed(Failure(FailureCode.IO, "Managed read closure publication unconfirmed"))
        synchronized(session.member.gate.monitor) { if (readers[entry] === reader) readers.remove(entry) }
        return Outcome.Success(Unit)
    }
    suspend fun freezeAndJoin(): Outcome<Unit> {
        if (currentCoroutineContext().fold(false) { denied, element -> denied || element is NegativeRetirementContext })
            return Outcome.Failed(Failure(FailureCode.IO, "Cannot retire a private producer/consumer from an owned operation"))
        val actual = synchronized(session.member.gate.monitor) {
            frozen = true
            if (NativePrivateIo.managedFreeze0(session.native, producer.resource.token, native) != 0)
                return Outcome.Failed(Failure(FailureCode.IO, "Managed original consumer freeze remains unconfirmed"))
            readers.values.filterNotNull().toList()
        }
        actual.forEach { it.abort() }
        for (reader in actual) { val closed = settleRead(reader); if (closed is Outcome.Failed) return closed }
        return Outcome.Success(Unit) // Parent STILL joins actual job scope before durable SETTLED.
    }
}
internal class ManagedReadPermit(val consumer: ManagedInputConsumer, val source: SourceObject, val cap: Long) : PrivateReadAdmission {
    var native = 0L; var used = false
    override fun toString() = "ManagedReadPermit(opaque)"
}
private fun managedHandle(value: Long): Long { if (value <= 0) nativeResult((-value).toInt()); check(value > 0); return value }
internal class ManagedStrictOwner(private val session: ManagedContentCatalogSession,
    private val request: StrictReadRequest, private val admission: PrivateReadAdmission,
    registry: OwnedIoRegistry, slot: OwnedIoRegistry.Slot) : OwnedStrictReadOwner(request, "android-local-v1", registry, slot) {
    private var resource: PrivateIoResource? = null
    private var position = 0L
    override suspend fun acquireStrict(): DirectoryEntry {
        val permit = admission as? ManagedReadPermit ?: unsupported("Actual original catalog read permit unavailable")
        synchronized(session.member.gate.monitor) { require(permit.consumer.session === session); permit.consumer.validateRead(permit, this, request) }
        val actual = ownResource({ PrivateIoResource(session.member.gate).also { session.member.gate.reserve(it) } }) {
            if (it.closeNow() is Outcome.Failed) fail(FailureCode.IO, "Managed actual reader closure unconfirmed")
        }
        resource = actual
        return synchronized(session.member.gate.monitor) {
            permit.consumer.validateRead(permit, this, request)
            nativeResult(NativePrivateIo.managedBorrow0(session.native, actual.token, permit.consumer.producer.resource.token, permit.consumer.native, permit.native))
            heldEntry(request.source.location as Location.Local, actual.stat(false), session.context.bootId, "android-local-v1")
        }
    }
    override suspend fun readStrictActual(buffer: ByteArray, length: Int): Int = synchronized(session.member.gate.monitor) {
        val n = NativePrivateIo.read0(resource!!.token, buffer, length, position)
        if (n < 0) nativeResult(-n); if (n > 0) position = Math.addExact(position, n.toLong())
        if (n == 0) -1 else n
    }
    override suspend fun inspectStrictAfter(): DirectoryEntry = synchronized(session.member.gate.monitor) {
        heldEntry(request.source.location as Location.Local, resource!!.stat(false), session.context.bootId, "android-local-v1")
    }
    override fun signalStrictAbort() {}
}
