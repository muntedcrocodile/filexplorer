package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID

/** Identifiers attribute process-owned objects, never authorize IO or recovery. */
data class OwnedIoOwnerId(val value: String) { init { require(UUID.fromString(value).toString() == value) } }
enum class OwnedIoOperation { READ, WRITER_PREFLIGHT, OTHER }
data class OwnedIoCustodyFact(val owner: OwnedIoOwnerId, val backendId: String,
    val operation: OwnedIoOperation, val operationId: String?, val read: ObservedReadSnapshot?,
    val source: ObservedPathSource?, val parent: ObservedPathDirectory?, val attribution: Location?,
    val phase: ObservedReadState, val cleanupFailure: Failure?, val strictRead: StrictReadSnapshot? = null)
/** Legacy observed-named enum is common lifecycle presentation ONLY, not observed semantics. */
internal fun StrictReadState.custodyPhase(): ObservedReadState = when (this) {
    StrictReadState.OPENING -> ObservedReadState.OPENING
    StrictReadState.OPEN -> ObservedReadState.OPEN
    StrictReadState.FINISHED -> ObservedReadState.FINISHED
    StrictReadState.CLOSING -> ObservedReadState.CLOSING
    StrictReadState.CLOSED -> ObservedReadState.CLOSED
    StrictReadState.CLOSE_FAILED -> ObservedReadState.CLOSE_FAILED
}
class OwnedIoCustodySnapshot(entries: List<OwnedIoCustodyFact>, val truncated: Boolean) {
    val entries: List<OwnedIoCustodyFact> = Collections.unmodifiableList(ArrayList(entries))
}
interface OwnedIoInspection {
    fun inspectOwnedIo(limit: Int = 100): Outcome<OwnedIoCustodySnapshot>
}
/** Capacity is reserved BEFORE holder/task/connection allocation. Unknown slots never evict.
 * Only trusted concrete backends use this implementation; public facts confer no authority. */
class OwnedIoRegistry(private val backendId: String, private val maxReads: Int = 32,
    private val maxWriters: Int = 16) : OwnedIoInspection {
    init { require(backendId.isNotBlank() && maxReads in 1..32 && maxWriters in 1..16) }
    class Slot internal constructor(val id: OwnedIoOwnerId, internal val operation: OwnedIoOperation) {
        internal var facts: (() -> OwnedIoCustodyFact)? = null
    }
    private val lock = Any()
    private val slots = IdentityHashMap<Slot, Unit>()
    fun reserve(operation: OwnedIoOperation): Outcome<Slot> = synchronized(lock) {
        val same = slots.keys.count { it.operation == operation }
        if (slots.size >= 64 || (operation == OwnedIoOperation.READ && same >= maxReads) ||
            (operation == OwnedIoOperation.WRITER_PREFLIGHT && same >= maxWriters))
            Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Owned IO capacity retained; admission refused"))
        else Slot(OwnedIoOwnerId(UUID.randomUUID().toString()), operation).also { slots[it] = Unit }.let { Outcome.Success(it) }
    }
    fun attach(slot: Slot, facts: () -> OwnedIoCustodyFact) = synchronized(lock) {
        check(slots.containsKey(slot) && slot.facts == null); slot.facts = facts
    }
    /** Called only after actual fully joined/confirmed closure, never after failed close. */
    fun closed(slot: Slot) {
        val facts = slot.facts?.invoke()?.let { if (it.strictRead != null) checked(slot, it) else it }
        check(facts == null || facts.phase == ObservedReadState.CLOSED) { "Unconfirmed owner cannot release capacity" }
        synchronized(lock) { check(slots.containsKey(slot)); slots.remove(slot) }
    }
    /** Opaque same-slot acknowledgement. Only an actual trusted issuer's confirmed
     * close path may call this; IDs and CLOSED snapshots cannot construct the receipt. */
    class ClosedSlotReceipt private constructor(internal val registry:OwnedIoRegistry,internal val slot:Slot){
        internal companion object{fun issue(registry:OwnedIoRegistry,slot:Slot)=ClosedSlotReceipt(registry,slot)}
    }
    fun closedWithReceipt(slot:Slot):ClosedSlotReceipt{
        val receipt=ClosedSlotReceipt.issue(this,slot) // Allocate before actual publication.
        closed(slot)
        return receipt
    }
    internal fun containsActual(slot:Slot)=synchronized(lock){slots.containsKey(slot)}
    private fun checked(slot: Slot, value: OwnedIoCustodyFact): OwnedIoCustodyFact {
        require(value.owner == slot.id && value.backendId == backendId && value.operation == slot.operation)
        require(value.operationId == null || value.operationId.length <= 16384)
        val strict = value.strictRead
        if (strict != null) {
            require(value.operation == OwnedIoOperation.READ && value.read == null && value.source == null && value.parent == null)
            require(value.phase == strict.state.custodyPhase())
            require(value.attribution == null || value.attribution == strict.request.source.location)
            if (strict.state == StrictReadState.CLOSE_FAILED)
                require(value.cleanupFailure != null && value.cleanupFailure.code == strict.failure!!.code)
        }
        fun source(v: ObservedPathSource) = ObservedReadRequest(v, java.time.Instant.EPOCH, 1).owned().source
        val read = value.read?.let { it.copy(request = it.request.owned()) }
        val original = value.source?.let(::source)
        val parent = value.parent?.let { p -> source(ObservedPathSource(p.location, p.expected)).let { ObservedPathDirectory(it.location, it.expected) } }
        if (strict == null) value.attribution?.let { loc -> source(ObservedPathSource(loc, PathObservation("attribution", ObjectEvidence(null, null), EntryMetadata()))) }
        require(value.phase != ObservedReadState.CLOSE_FAILED || value.cleanupFailure != null)
        val sanitized = value.cleanupFailure?.let { Failure(it.code, "Owned IO cleanup remains unconfirmed") }
        return value.copy(read = read, source = original, parent = parent, cleanupFailure = sanitized)
    }
    override fun inspectOwnedIo(limit: Int): Outcome<OwnedIoCustodySnapshot> {
        if (limit !in 1..1000) return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Invalid custody inspection limit"))
        val selected = synchronized(lock) {
            val values = ArrayList<Slot>(); val it = slots.keys.iterator()
            while (it.hasNext() && values.size <= limit) values += it.next()
            values
        }
        val facts = try { selected.take(limit).map { slot ->
            val value = slot.facts?.invoke() ?: OwnedIoCustodyFact(slot.id, backendId, slot.operation,
                null, null, null, null, null, ObservedReadState.OPENING, null)
            checked(slot, value)
        } } catch (_: Exception) { return Outcome.Failed(Failure(FailureCode.IO, "Owned custody facts unavailable")) }
        return Outcome.Success(OwnedIoCustodySnapshot(facts, selected.size > limit))
    }
}
