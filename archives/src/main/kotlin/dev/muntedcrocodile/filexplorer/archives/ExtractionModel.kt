package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import java.time.Instant

/** Owned source only. Caller retains it through actual job settlement/reconciliation.
 * Preparing a request never submits it or chooses a weaker mutation policy. */
interface PreparedArchiveOutput : AutoCloseable {
    suspend fun source(): SourceObject
    suspend fun prepareCopy(destination: Location, binding: DirectoryBinding): OperationRequest.Copy
    override fun close()
}

enum class UnsupportedExtractionPolicy { REJECT, REPORT_AND_SKIP }
enum class ExtractionMetadataPolicy { REPORT_LOSSES, REQUIRE_EXACT }
data class ExtractionOptions(
    val unsupported: UnsupportedExtractionPolicy = UnsupportedExtractionPolicy.REJECT,
    val metadata: ExtractionMetadataPolicy = ExtractionMetadataPolicy.REPORT_LOSSES,
    val preservePosixMode: Boolean = true,
    val preserveModificationTime: Boolean = true,
)
enum class ExtractionSkipReason { UNSUPPORTED_MEMBER, UNSUPPORTED_ANCESTOR }
data class SkippedArchiveMember(val location: Location.Archive, val reason: ExtractionSkipReason, val unsupportedAncestor: Location.Archive? = null)
enum class ExtractionMetadataField { POSIX_MODE, MODIFIED_TIME }
enum class ExtractionLossReason { NOT_REPORTED, SYNTHETIC_TIME, SPECIAL_MODE_BITS, SOURCE_ACCESS_REQUIRED, UNSUPPORTED, PRECISION }
data class ExtractionMetadataLoss(val location: Location.Archive, val field: ExtractionMetadataField, val reason: ExtractionLossReason)
data class ExtractedArchiveEntry(val location: Location.Archive, val directory: Boolean, val syntheticDirectory: Boolean, val bytes: Long, val sha256: String?, val archiveMetadata: EntryMetadata = EntryMetadata(), val stagedMode: PosixMode? = null, val stagedModified: Instant? = null)
class ExtractionReport internal constructor(
    entries: List<ExtractedArchiveEntry>, skipped: List<SkippedArchiveMember>, losses: List<ExtractionMetadataLoss>,
    acquisition: List<ArchiveAcquisition>, val regularBytes: Long, val options: ExtractionOptions,
) {
    val entries: List<ExtractedArchiveEntry> = java.util.Collections.unmodifiableList(entries.toList())
    val skipped: List<SkippedArchiveMember> = java.util.Collections.unmodifiableList(skipped.toList())
    val metadataLosses: List<ExtractionMetadataLoss> = java.util.Collections.unmodifiableList(losses.toList())
    val acquisitionChain: List<ArchiveAcquisition> = java.util.Collections.unmodifiableList(acquisition.toList())
    val ownershipRestored: Boolean get() = false
    override fun toString() = "ExtractionReport(${entries.size} entries, ${skipped.size} skipped, ${metadataLosses.size} losses)"
}
internal data class ExtractionNode(val location: Location.Archive, val parts: List<String>, val member: ArchiveMember?, val unsupportedAncestor: Location.Archive?) {
    val directory get() = member?.directory ?: true
}
/** Opaque immutable selection of exact current snapshot handles, never durable authority. */
class ArchiveSelection internal constructor(internal val issuer: ArchiveSession, nodes: List<ExtractionNode>, chosen: List<Location.Archive>) {
    internal val nodes = java.util.Collections.unmodifiableList(nodes.map { it.copy(parts=java.util.Collections.unmodifiableList(it.parts.toList())) })
    private val selected = chosen.toList()
    val locations: List<Location.Archive> get() = selected.toList()
    override fun toString() = "ArchiveSelection([snapshot], ${selected.size} selections)"
}

@JvmInline value class ArchiveCleanupId(val value: String)
enum class ArchiveCleanupReason { CLEANUP_FAILED, UNEXPECTED_ENTRY, IDENTITY_CHANGED, UNOBSERVED_CREATION, AMBIGUOUS_EFFECT, RESOURCE_LIMIT }
data class RetainedArchiveCleanup(val id: ArchiveCleanupId, val reason: ArchiveCleanupReason, val recordedNodes: Int, val privateLocation: Location.Local) {
    override fun toString() = "RetainedArchiveCleanup($id, $reason, $recordedNodes nodes)"
}

internal fun copyFromPrivate(source: SourceObject, destination: Location, binding: DirectoryBinding, options: TransferOptions): OperationRequest.Copy {
    if (destination is Location.Archive) reject(ArchiveCode.UNSUPPORTED)
    if (binding.parent.location != destination) reject(ArchiveCode.JOB_GUARANTEE_GAP)
    return OperationRequest.Copy(listOf(source), destination, options, expectedDestinationDirectory = binding.copy(descendants = binding.descendants.toList()))
}
