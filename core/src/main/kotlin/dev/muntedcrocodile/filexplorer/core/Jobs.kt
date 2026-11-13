package dev.muntedcrocodile.filexplorer.core

import java.time.Instant

@JvmInline value class JobId(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class ItemId(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class ConflictId(val value: String) { init { require(value.isNotBlank()) } }

data class SourceObject(val location: Location, val expected: ObjectEvidence)
enum class CopyVerification { BYTE_COUNT, SHA256_READ_BACK }
/** Preserve symlinks, never follow them; copy hard links independently. Never change ownership. */
data class TransferOptions(
    val copyVerification: CopyVerification = CopyVerification.BYTE_COUNT,
    val preserveModificationTime: Boolean = true,
    val preservePosixMode: Boolean = true,
)
enum class ChecksumAlgorithm { SHA256, SHA512 }
sealed interface OperationRequest {
    data class Copy(val sources: List<SourceObject>, val destinationDirectory: Location, val options: TransferOptions = TransferOptions(),
        val expectedDestinationDirectory: DirectoryBinding? = null, val observedPath: ObservedPathConsent? = null,
        /** Explicit output component for ONE regular source. Original source evidence/name
         * is unchanged; this choice is part of the frozen durable request. */
        val destinationRawName: String? = null) : OperationRequest {
        init {
            require(sources.isNotEmpty())
            destinationRawName?.let { name ->
                require(sources.size == 1 && name.length in 1..255 && name !in setOf(".", "..") &&
                    name.none { it == '/' || it == '\u0000' } && name.toByteArray(Charsets.UTF_8).size <= 255)
                val encoded = try { Charsets.UTF_8.newEncoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .encode(java.nio.CharBuffer.wrap(name)) } catch (_: java.nio.charset.CharacterCodingException) {
                    throw IllegalArgumentException("Copy output name must be valid UTF-8")
                }
                require(encoded.remaining() <= 255)
            }
        }
    }
    /** Cross-backend moves ALWAYS require destination read-back SHA-256 and unchanged,
     * positively identified source before deletion, independent of copyVerification. */
    data class Move(val sources: List<SourceObject>, val destinationDirectory: Location, val options: TransferOptions = TransferOptions(),
        val expectedDestinationDirectory: DirectoryBinding? = null) : OperationRequest {
        init { require(sources.isNotEmpty()) }
    }
    data class Rename(val source: SourceObject, val newRawName: String, val expectedParent: DirectoryBinding? = null, val observedPath: ObservedPathConsent? = null) : OperationRequest
    /** UI must obtain explicit permanent-deletion confirmation for exactly these objects. */
    data class Delete(val consent: PermanentDeletionConsent, val observedPath: ObservedPathConsent? = null) : OperationRequest
    data class Create(val parent: Location, val rawName: String, val kind: CreationKind, val expectedParent: DirectoryBinding? = null, val observedPath: ObservedPathConsent? = null) : OperationRequest
    data class SetMode(val source: SourceObject, val mode: PosixMode) : OperationRequest
    data class SetOwner(val source: SourceObject, val owner: Principal?, val group: Principal?) : OperationRequest
    data class CreateLink(val parent: Location, val rawName: String, val target: LinkTarget, val expectedParent: DirectoryBinding? = null) : OperationRequest
    data class Checksum(val sources: List<SourceObject>, val algorithm: ChecksumAlgorithm) : OperationRequest
    /** Editor supplies durable staged bytes and expected version, never a blind overwrite. */
    data class ReplaceContent(val source: SourceObject, val stagedContent: Location, val requireAtomic: Boolean, val observedPath: ObservedPathConsent? = null) : OperationRequest
}
enum class CreationKind { EMPTY_FILE, DIRECTORY }
/** recursiveScope, when nonnull, is the explicitly confirmed COMPLETE tree membership including
 * roots. Empty is invalid, never wildcard. Discovery cannot mint or expand consent. */
data class PermanentDeletionConsent(val sources: List<SourceObject>, val confirmedAt: Instant,
    val recursiveScope: List<SourceObject>? = null) {
    init { require(sources.isNotEmpty()); require(recursiveScope == null || recursiveScope.isNotEmpty()) }
}
sealed interface LinkTarget {
    data class Symbolic(val rawTarget: String) : LinkTarget
    data class Hard(val source: SourceObject) : LinkTarget
}
sealed interface ConflictResolution {
    data object Replace : ConflictResolution
    data object Skip : ConflictResolution
    data class KeepBoth(val newRawName: String) : ConflictResolution
}
sealed interface JobControl {
    data object Pause : JobControl
    data object Resume : JobControl
    data object Cancel : JobControl
    /** Must match the outstanding conflict and its observed destination evidence. */
    data class Resolve(val conflict: ConflictId, val resolution: ConflictResolution) : JobControl
}
enum class JobState { QUEUED, RUNNING, PAUSED, WAITING_FOR_ACCESS, NEEDS_ATTENTION, CANCELLING, CANCELLED, COMPLETED, PARTIALLY_COMPLETED, FAILED }
enum class ItemState { PENDING, RUNNING, PAUSED, SKIPPED, COMPLETED, CANCELLED, FAILED, NEEDS_ATTENTION }
enum class TransferPhase { PREPARING, COPYING, VERIFYING, PUBLISHING, DELETING_SOURCE, FINISHED }
data class Digest(val algorithm: ChecksumAlgorithm, val hex: String) {
    init {
        require(hex.length == if (algorithm == ChecksumAlgorithm.SHA256) 64 else 128)
        require(hex.all { it in '0'..'9' || it in 'a'..'f' })
    }
}
data class ObservedObject(val location: Location, val evidence: ObjectEvidence)
data class VerificationReceipt(val destination: ObservedObject, val digest: Digest, val readBackBytes: Long)
data class PhaseRecord(val phase: TransferPhase, val startedAt: Instant, val completedAt: Instant?)
/** Durable facts, not permission to resume or delete. A recovery worker must revalidate object
 * identity, destination conflicts, partial bytes and offsets; size/mtime alone are insufficient.
 * No resume support => restart unfinished item only. Preserve completed items and paused state.
 * Journal publication/deletion intent BEFORE side effects; reconcile ambiguous outcomes first.
 */
data class TransferCheckpoint(
    val itemId: ItemId,
    val source: ObservedObject,
    val destinationBefore: ObservedObject?,
    val stagingObject: ObservedObject?,
    val retainedBytes: Long,
    val retainedPrefixDigest: Digest?,
    val phase: TransferPhase,
    val journal: List<PhaseRecord>,
    val verification: VerificationReceipt?,
    val publishedObject: ObservedObject?,
    val sourceDeletionConfirmed: Boolean,
) { init { require(retainedBytes >= 0) } }
data class JobConflict(val id: ConflictId, val source: SourceObject, val destination: ObservedObject,
    val observedPathDestination: ObservedPathSource? = null)
data class ItemSnapshot(
    val id: ItemId,
    val source: Location?,
    val destination: Location?,
    val state: ItemState,
    val completedBytes: Long,
    val totalBytes: Long?,
    val checkpoint: TransferCheckpoint?,
    val failures: List<Failure>,
    val metadataLosses: List<String>,
    val checksum: Digest? = null,
    val observedPathResult: ObservedPathResult? = null,
)
data class JobSnapshot(
    val id: JobId,
    val request: OperationRequest,
    val state: JobState,
    val items: List<ItemSnapshot>,
    val conflicts: List<JobConflict>,
    val failures: List<Failure>,
)
