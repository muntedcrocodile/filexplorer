package dev.muntedcrocodile.filexplorer.core

import java.time.Instant

/** ADR0008: exact caller observations, NOT durable identity or an immutable snapshot.
 * Retain all supplied evidence/provenance. Never remove a failed token to retry weaker. */
data class PathObservation(val rawName: String, val evidence: ObjectEvidence, val metadata: EntryMetadata) {
    init { require(rawName.isNotEmpty() && rawName !in setOf(".", "..") && '\u0000' !in rawName) }
    companion object { fun from(entry: DirectoryEntry) = PathObservation(entry.rawName, entry.evidence, entry.metadata) }
}
/** Explicit interpretation only; never changes metadata provenance or supplies identity. */
enum class ObservedPathInterpretation {
    REPORTED_REGULAR_FILE, SMB_NON_REPARSE_DISK_FILE, DAV_NON_COLLECTION_REPRESENTATION, SFTP_PATH_RESOLUTION;
    fun accepts(location: Location): Boolean = when (this) {
        REPORTED_REGULAR_FILE -> true
        SFTP_PATH_RESOLUTION -> location is Location.Remote && location.endpoint.protocol == RemoteProtocol.SFTP
        SMB_NON_REPARSE_DISK_FILE -> location is Location.Remote && location.endpoint.protocol == RemoteProtocol.SMB3
        DAV_NON_COLLECTION_REPRESENTATION -> location is Location.Remote && location.endpoint.protocol == RemoteProtocol.HTTPS_WEBDAV
    }
}
data class ObservedPathSource(val location: Location, val expected: PathObservation,
    val interpretation: ObservedPathInterpretation = ObservedPathInterpretation.REPORTED_REGULAR_FILE)
/** Exact location includes endpoint/account/share or document URI + persisted grant. */
data class ObservedPathDirectory(val location: Location, val expected: PathObservation)
/** maxBytes bounds total source/prehash/readback bytes; exhaustion is attention, never success. */
data class ObservedPathLimits(val maxFiles: Int = 128, val maxBytes: Long = 256L * 1024 * 1024,
    val maxDirectoryEntries: Int = 10_000) {
    init { require(maxFiles in 1..1000 && maxBytes >= 0 && maxDirectoryEntries in 1..100_000) }
}
/** Explicit choice accepts affecting a replacement at this address despite available rechecks,
 * direct-new partial visibility and non-atomic writes. It grants no move-source deletion. */
data class ObservedPathConsent(val sources: List<ObservedPathSource>, val parent: ObservedPathDirectory?,
    val acceptedAt: Instant, val limits: ObservedPathLimits = ObservedPathLimits(),
    val outputInterpretation: ObservedPathInterpretation = ObservedPathInterpretation.REPORTED_REGULAR_FILE,
    val parentPolicy: ObservedParentPolicy = ObservedParentPolicy.ORIGINAL_FACTS)
enum class ObservedPathCheck {
    ORIGINAL_AVAILABLE_FACTS_BEFORE_EFFECT, ORIGINAL_AVAILABLE_FACTS_BEFORE_READ,
    ORIGINAL_AVAILABLE_FACTS_AFTER_READ, READ_ACCESS_TIME_MAY_CHANGE,
    EXACT_PARENT_OBSERVATION, GRANT_AND_ANCESTRY, COMPLETE_BOUNDED_NAME_SCAN,
    LOCAL_EXCLUSIVE_CREATE, PROVIDER_NEW_DOCUMENT, ACTUAL_RETURNED_ADDRESS_AND_NAME,
    DIRECT_NON_ATOMIC_WRITE, DESTINATION_SHA256_READ_BACK, DELETE_ACKNOWLEDGED, POST_DELETE_ADDRESS_ABSENT,
    RENAME_ACKNOWLEDGED, SMB_NON_REPARSE_DISK_FILE_CHECKED, DAV_NON_COLLECTION_REPRESENTATION_CHECKED,
    SINGLE_REQUEST_CONDITIONAL_CREATE, SFTP_PATH_RESOLUTION_ACCEPTED, SFTP_REQUEST_PATH_ATTRIBUTION,
    SFTP_OPEN_HANDLE_REGULAR_FILE_CHECKED, OWNED_EXCLUSIVE_FILE_CREATE,
    DAV_PARENT_SUBSTITUTION_RISK_ACCEPTED,
    DAV_PARENT_CREATION_TIME_CHANGED_AFTER_ACK,
}
/** This initial observed-path executor never claims confirmed publication durability. */
enum class ObservedPathDurability { NOT_CONFIRMED }
data class ObservedPathResult(val actual: ObservedPathSource?, val parentAfter: ObservedPathDirectory?,
    val checks: List<ObservedPathCheck>, val verification: VerificationReceipt? = null,
    val durability: ObservedPathDurability = ObservedPathDurability.NOT_CONFIRMED, val observedReadBytes: Long = 0,
    val streamedBodyBytesWritten: Long? = null) {
    init { require(observedReadBytes >= 0 && (streamedBodyBytesWritten == null || streamedBodyBytesWritten >= 0)) }
}
fun OperationRequest.observedPathConsent(): ObservedPathConsent? = when (this) {
    is OperationRequest.Copy -> observedPath
    is OperationRequest.Create -> observedPath
    is OperationRequest.Rename -> observedPath
    is OperationRequest.Delete -> observedPath
    is OperationRequest.ReplaceContent -> observedPath
    else -> null
}
/** Called BEFORE dispatcher delivery, not only once a worker eventually runs. */
fun OperationRequest.freezeObservedPath(): OperationRequest {
    val original = observedPathConsent() ?: return this
    fun <T> owned(values: Iterable<T>): List<T> {
        val copy = ArrayList<T>()
        val iterator = values.iterator()
        while (iterator.hasNext()) {
            require(copy.size < original.limits.maxFiles) { "Observed source count exceeds chosen budget" }
            copy += iterator.next()
        }
        return java.util.Collections.unmodifiableList(copy)
    }
    val consent = original.copy(sources = owned(original.sources))
    val frozen = when (this) {
        is OperationRequest.Copy -> copy(sources = owned(sources), observedPath = consent)
        is OperationRequest.Create -> copy(observedPath = consent)
        is OperationRequest.Rename -> copy(observedPath = consent)
        is OperationRequest.Delete -> copy(consent = this.consent.copy(sources = owned(this.consent.sources),
            recursiveScope = this.consent.recursiveScope?.let(::owned)), observedPath = consent)
        is OperationRequest.ReplaceContent -> copy(observedPath = consent)
        else -> error("Observed-path request is not supported")
    }
    frozen.validateObservedParentPolicy()
    return frozen
}

/** All original available checks are retained. Unknown facts never become IDs. Access time
 * may change as a consequence of our own read; it is still checked before the read and its
 * post-read exclusion is reported, not silently rewritten in the original observation. */
fun observedPathMismatch(actual: DirectoryEntry, expected: ObservedPathSource, afterRead: Boolean = false): Failure? {
    if (actual.location != expected.location || actual.rawName != expected.expected.rawName) return Failure(FailureCode.CHANGED, "Observed address/name changed", expected.location)
    val old = expected.expected
    fun token(was: String?, now: String?): Failure? {
        if (was != null && now == null) return Failure(FailureCode.UNSUPPORTED, "Previously available observation token is unavailable", expected.location)
        if (was != null && was != now) return Failure(FailureCode.CHANGED, "Original observed token changed", expected.location)
        return null
    }
    fun fact(was: Metadata<*>, now: Metadata<*>): Failure? {
        if (was !is Metadata.Unknown && now is Metadata.Unknown) return Failure(FailureCode.UNSUPPORTED, "Previously available observation fact is unavailable", expected.location)
        if (was !is Metadata.Unknown && was != now) return Failure(FailureCode.CHANGED, "Original observed fact changed", expected.location)
        return null
    }
    token(old.evidence.objectToken, actual.evidence.objectToken)?.let { return it }; token(old.evidence.revisionToken, actual.evidence.revisionToken)?.let { return it }
    fact(old.evidence.sizeBytes, actual.evidence.sizeBytes)?.let { return it }; fact(old.evidence.modified, actual.evidence.modified)?.let { return it }
    val a = old.metadata; val b = actual.metadata
    listOf(a.type to b.type, a.mode to b.mode, a.linkCount to b.linkCount, a.owner to b.owner, a.group to b.group,
        a.sizeBytes to b.sizeBytes, a.modified to b.modified, a.changed to b.changed, a.created to b.created,
        a.symlinkTarget to b.symlinkTarget, a.resolvedLocalPath to b.resolvedLocalPath, a.inode to b.inode,
        a.device to b.device, a.allocatedBlocks to b.allocatedBlocks).forEach { fact(it.first, it.second)?.let { failure -> return failure } }
    if (!afterRead) fact(a.accessed, b.accessed)?.let { return it }
    return null
}

/** AFTER an acknowledged own write only, never an admission check. Size/mtime/ctime,
 * allocation, access time and revision may change because of writing/reading. All original
 * facts were checked before that effect; only these own-effect result fields may advance. */
fun observedWriteResultMismatch(actual: DirectoryEntry, original: ObservedPathSource): Failure? {
    val old = original.expected
    fun mismatch() = Failure(FailureCode.AMBIGUOUS_OUTCOME, "Own write does not explain changed original target metadata/address", original.location)
    if (!original.interpretation.accepts(original.location) || actual.location != original.location || actual.rawName != old.rawName || (if (original.interpretation == ObservedPathInterpretation.REPORTED_REGULAR_FILE)
            actual.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE) else actual.metadata.type.valueOrNull() != EntryType.REGULAR_FILE)) return mismatch()
    if (old.evidence.objectToken != null && actual.evidence.objectToken != old.evidence.objectToken) return mismatch()
    val a = old.metadata; val b = actual.metadata
    for ((before, after) in listOf(a.type to b.type, a.mode to b.mode, a.linkCount to b.linkCount, a.owner to b.owner, a.group to b.group,
        a.created to b.created, a.symlinkTarget to b.symlinkTarget, a.resolvedLocalPath to b.resolvedLocalPath, a.inode to b.inode, a.device to b.device))
        if (before !is Metadata.Unknown && before != after) return mismatch()
    return null
}
