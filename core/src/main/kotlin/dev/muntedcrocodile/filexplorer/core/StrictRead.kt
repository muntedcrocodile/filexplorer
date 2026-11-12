package dev.muntedcrocodile.filexplorer.core

import java.util.UUID

/** Identity/revision-bound read, distinct from observed-path consent. Supplied tokens must
 * be genuinely verified by the concrete port; constructing this value proves no identity.
 * Byte limits count observed content, not transport/RPC/billing or a resume guarantee. */
data class StrictReadRequest(val source: SourceObject, val maxObservedBytes: Long, val offsetBytes: Long = 0) {
    init {
        require(maxObservedBytes >= 0 && offsetBytes >= 0)
        StrictReadBounds().apply { location(source.location); evidence(source.expected, strong = true) }
    }
    /** Call before dispatch. Retain ALL original tokens, provenance, size/mtime and exact
     * Location. No token refresh, synthetic evidence promotion or observed conversion. */
    fun owned(): StrictReadRequest = copy(source = source.copy(expected = source.expected.copy()))
    override fun toString() = "StrictReadRequest(cap=$maxObservedBytes, offset=$offsetBytes)"
}

/** Process acquisition identity ONLY, never a file token, permit or durable issuer. */
@JvmInline value class StrictReadId(val value: String) {
    init { require(UUID.fromString(value).toString() == value) }
}
enum class StrictReadState { OPENING, OPEN, FINISHED, CLOSING, CLOSED, CLOSE_FAILED }
enum class StrictReadCheck {
    ORIGINAL_EVIDENCE_BEFORE_READ, ACTUAL_FILE_ON_OWNED_READER, ORIGINAL_EVIDENCE_AFTER_READ,
}

/** Actual observations/calls, not an unforgeable settlement receipt or cleanup authority.
 * EOF requires an actual -1 call within a positive allowance; cap exhaustion is not EOF.
 * Missing checks stay missing. Available original evidence must match for a claimed check. */
class StrictReadReceipt(val id: StrictReadId, request: StrictReadRequest,
    before: DirectoryEntry?, after: DirectoryEntry?, val observedBytes: Long,
    val readCalls: Long, val eofObserved: Boolean, checks: List<StrictReadCheck>) {
    val request = request.owned()
    private fun ownedEntry(value: DirectoryEntry?): DirectoryEntry? = value?.let {
        StrictReadBounds().entry(it)
        it.copy(evidence = it.evidence.copy(), metadata = it.metadata.copy())
    }
    val before = ownedEntry(before)
    val after = ownedEntry(after)
    val checks: List<StrictReadCheck> = run {
        val values = ArrayList<StrictReadCheck>(StrictReadCheck.entries.size)
        val iterator = checks.iterator() // Never trust caller size/indexing or copy an unbounded list.
        while (iterator.hasNext()) {
            require(values.size < StrictReadCheck.entries.size)
            val next = iterator.next(); require(next !in values); values += next
        }
        java.util.Collections.unmodifiableList(values)
    }
    init {
        strictReadCounts(this.request, observedBytes, readCalls, eofObserved)
        require(before == null || before.location == this.request.source.location)
        require(after == null || after.location == this.request.source.location)
        if (StrictReadCheck.ORIGINAL_EVIDENCE_BEFORE_READ in this.checks) matching(requireNotNull(this.before))
        if (StrictReadCheck.ORIGINAL_EVIDENCE_AFTER_READ in this.checks) matching(requireNotNull(this.after))
        if (StrictReadCheck.ACTUAL_FILE_ON_OWNED_READER in this.checks)
            require(this.before?.metadata?.type?.valueOrNull() == EntryType.REGULAR_FILE)
    }
    private fun matching(entry: DirectoryEntry) {
        val original = request.source.expected; val actual = entry.evidence
        require(actual.objectToken == original.objectToken && actual.revisionToken == original.revisionToken)
        if (original.sizeBytes !is Metadata.Unknown) require(actual.sizeBytes == original.sizeBytes)
        if (original.modified !is Metadata.Unknown) require(actual.modified == original.modified)
    }
    override fun equals(other: Any?) = other is StrictReadReceipt && id == other.id && request == other.request &&
        before == other.before && after == other.after && observedBytes == other.observedBytes &&
        readCalls == other.readCalls && eofObserved == other.eofObserved && checks == other.checks
    override fun hashCode() = listOf(id, request, before, after, observedBytes, readCalls, eofObserved, checks).hashCode()
    override fun toString() = "StrictReadReceipt(bytes=$observedBytes, eof=$eofObserved)"
}

/** Pure bounded facts about the SAME actual holder. CLOSED acknowledges closure separately
 * from finish/read evidence; none of these structural values grants managed-input disposal. */
class StrictReadSnapshot(val id: StrictReadId, request: StrictReadRequest, val state: StrictReadState,
    val observedBytes: Long = 0, val readCalls: Long = 0, val eofObserved: Boolean = false,
    val receipt: StrictReadReceipt? = null, failure: Failure? = null) {
    val request = request.owned()
    val failure = failure?.let {
        StrictReadBounds().apply { text(it.message); it.location?.let(::location) }
        it.copy()
    }
    init {
        strictReadCounts(this.request, observedBytes, readCalls, eofObserved)
        require(state != StrictReadState.CLOSE_FAILED || this.failure != null)
        if (state == StrictReadState.OPENING) require(observedBytes == 0L && readCalls == 0L && !eofObserved && receipt == null)
        require(state != StrictReadState.FINISHED || receipt != null)
        require(receipt == null || (receipt.id == id && receipt.request == this.request &&
            receipt.observedBytes == observedBytes && receipt.readCalls == readCalls && receipt.eofObserved == eofObserved))
    }
    override fun toString() = "StrictReadSnapshot(id=$id, state=$state, bytes=$observedBytes)"
}

/** ACTUAL strict opening/reader holder, registered by issuer AND consumer BEFORE ANY
 * metadata/network/OPEN or cancellable acquisition return. Capture real tasks/connections/
 * ancestry/FDs before await delivery, pinned to the exact original issuer/backend instance.
 * A legacy ContentReader wrapper or synthetic observed consent cannot implement this proof.
 *
 * Concrete dispatch refuses cap0 before acquisition and offsets other than0 until supported.
 * Before every positive-length read reserve remaining allowance, cap the request, check
 * cancellation and validate -1<=n<=allowed and n!=0 BEFORE bytes/progress/decoder changes.
 * Invalid counts or unknown failed work poison further reads: no refund/reset/retry credit.
 * Count actual call-through attempts (including empty-file EOF), never infer EOF from length.
 * Zero-length reads do no IO/counter work. Bounds/overflow fail closed.
 *
 * finish verifies original genuine object/revision and all available size/mtime through the
 * actual held resource, returns only actual checks/calls, then permits no more reads. It
 * never refreshes expectations or certifies an atomic snapshot from two matching stat calls.
 * A backend unable to genuinely enforce the original evidence must refuse. Repeated finish
 * cannot reset the allowance/retry poisoned work or manufacture a new successful observation.
 * does not close, acknowledge namespace durability or certify global consumer settlement.
 * Snapshot is bounded/pure and same id/request. abort only signals. closeAndJoin cancels/
 * joins exact owned work (not queue-worker/caller parent), and accounts actual resource close.
 * Failed raw close/join stays sticky/discoverable; no possibly reused FD retry or later
 * successful wrapper no-op can clear it. Only an issuer-proven safe operation can retry.
 * Original cancellation/primary failure survives NC cleanup with sanitized secondary facts.
 */
interface OwnedStrictRead {
    val id: StrictReadId
    fun snapshot(): StrictReadSnapshot
    suspend fun read(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size - offset): Int
    suspend fun finish(): Outcome<StrictReadReceipt>
    fun abort()
    suspend fun closeAndJoin(): Outcome<Unit>
}

private fun strictReadCounts(request: StrictReadRequest, bytes: Long, calls: Long, eof: Boolean) {
    require(bytes in 0..request.maxObservedBytes && calls >= 0)
    require((bytes == 0L && !eof) || calls > 0)
    require(request.maxObservedBytes > 0 || (bytes == 0L && calls == 0L && !eof))
}

/** Independent strict structural bounds. Never round-trip through observed semantic types. */
private class StrictReadBounds {
    private var units = 0L
    fun text(value: String) { require(value.length <= 16384); units += value.length; require(units <= 262144) }
    fun location(value: Location, depth: Int = 0) {
        require(depth < 16)
        when (value) {
            is Location.Local -> text(value.navigationPath.value)
            is Location.Document -> { text(value.documentUri); text(value.grantUri) }
            is Location.Remote -> { text(value.endpoint.id.value); text(value.endpoint.host); value.endpoint.share?.let(::text); text(value.path.value) }
            is Location.Archive -> { location(value.container, depth + 1); text(value.memberPath) }
        }
    }
    fun evidence(value: ObjectEvidence, strong: Boolean = false) {
        if (strong) require(!value.objectToken.isNullOrBlank() && !value.revisionToken.isNullOrBlank())
        value.objectToken?.let(::text); value.revisionToken?.let(::text)
        fact(value.sizeBytes); fact(value.modified)
    }
    private fun fact(value: Metadata<*>) {
        if (value is Metadata.Synthetic) text(value.explanation)
        when (val raw = value.valueOrNull()) {
            is String -> text(raw)
            is Principal -> raw.name?.let(::text)
            is AbsolutePath -> text(raw.value)
            is java.math.BigInteger -> { require(raw.bitLength() <= 65536); units += raw.bitLength() / 4 + 1; require(units <= 262144) }
        }
    }
    fun entry(value: DirectoryEntry) {
        location(value.location); text(value.rawName); evidence(value.evidence)
        val m = value.metadata
        listOf(m.type, m.mode, m.linkCount, m.owner, m.group, m.sizeBytes, m.modified, m.accessed, m.changed,
            m.created, m.symlinkTarget, m.resolvedLocalPath, m.inode, m.device, m.allocatedBlocks).forEach(::fact)
    }
}
