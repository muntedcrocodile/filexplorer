package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import java.time.Instant

/** INTERNAL worker SPI, not an application facade. Implementations must be cancellation aware.
 * Names are raw single components, never display text. Evidence is issuer-specific and durable.
 * Source links are never followed implicitly. Callers journal intent BEFORE every mutation.
 */
interface StorageBackend {
    val id: String
    fun accepts(location: Location): Boolean
    suspend fun inspect(location: Location): Outcome<DirectoryEntry>
    suspend fun capabilities(location: Location): Outcome<LocationCapabilities>
    suspend fun parent(location: Location): Outcome<ParentNavigation>
    suspend fun list(location: Location, emit: suspend (ListingEvent) -> Unit): Outcome<Unit>
    suspend fun openRead(location: Location, expected: ObjectEvidence?, offset: Long): Outcome<ContentReader>
    /** Pure availability only, separate from every observed/legacy capability. No backend
     * gains strict lifecycle/identity guarantees merely by exposing those other ports. */
    fun supportsOwnedStrictRead(): Boolean = false
    fun supportsPrivateOwnedStrictRead(): Boolean = false
    /** Actual private reservation validation and capture belong inside the issuer. */
    suspend fun openReadPrivateOwnedStrict(request: StrictReadRequest, admission: PrivateReadAdmission,
        retain: (OwnedStrictRead) -> Unit): Outcome<Unit> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Private owned strict read unavailable"))
    /** Actual issuer must retain its opening BEFORE callback and before any metadata/network/
     * OPEN, even if the callback rejects/throws or delivery is cancelled. Default refuses;
     * never forward legacy or observed reads and claim genuine strict ownership/join proof. */
    suspend fun openReadOwnedStrict(request: StrictReadRequest,
        retain: (OwnedStrictRead) -> Unit): Outcome<Unit> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Owned strict backend read is not implemented"))
    suspend fun create(parent: Location, rawName: String, kind: CreationKind): Outcome<DirectoryEntry>
    suspend fun stage(parent: Location, operationId: String): Outcome<StagedObject>
    /** Never truncate on reopen. Verify identity, revision, size AND retained prefix digest. */
    suspend fun openWrite(stage: StagedObject, resume: ResumePoint?): Outcome<ContentWriter>
    suspend fun rename(source: SourceObject, parent: Location, rawName: String,
        destination: DestinationExpectation, guarantee: MutationGuarantee): Outcome<MutationReceipt>
    suspend fun publish(stage: StagedObject, expected: ObjectEvidence, parent: Location, rawName: String,
        destination: DestinationExpectation, guarantee: MutationGuarantee): Outcome<MutationReceipt>
    /** Removes only the positively identified owned alias of this exact published inode.
     * Requires an explicit bound policy; default is refusal, never inspect/delete fallback. */
    suspend fun cleanupPublishedStage(stage: StagedObject, expectedAlias: ObjectEvidence, published: SourceObject,
        parent: DirectoryBinding, guarantee: MutationGuarantee): Outcome<MutationReceipt> = boundUnavailable()
    /** ADR0008 ports never fallback from a failed strong operation. Returned addresses MUST be
     * retained before additional suspension/query, even if cancellation wins result delivery.
     * Availability is implemented ports only; grants/auth/flags remain call-time checks. */
    fun observedPathCapabilities(): Set<ObservedPathVerb> = emptySet()
    /** Availability only. Non-strict validation MUST use actual eligible protocol objects. */
    fun observedPathInterpretations(): Set<ObservedPathInterpretation> = setOf(ObservedPathInterpretation.REPORTED_REGULAR_FILE)
    suspend fun inspectObservedFile(source: ObservedPathSource, afterOwnRead: Boolean = false): Outcome<DirectoryEntry> = observedUnavailable()
    suspend fun openCreateObserved(request: ObservedPathCreateRequest,
        retain: suspend (ObservedPathOutput) -> Unit): Outcome<ObservedPathStreamWriter> = observedUnavailable()
    suspend fun openReplaceOwnedObserved(request: ObservedPathReplaceRequest,
        retain: suspend (ObservedPathOutput) -> Unit): Outcome<ObservedPathStreamWriter> = observedUnavailable()
    /** Separate custody contract. NEVER forward legacy read: its cancelled-return/failed-close
     * lifecycle is not an owned-reader proof. Actual opening holder must be retained before
     * ANY backend IO, and actual resources captured before await delivery. */
    suspend fun openReadOwnedObserved(request: ObservedReadRequest,
        retain: (OwnedObservedRead) -> Unit): Outcome<Unit> = observedUnavailable()
    suspend fun openReadObserved(source: ObservedPathSource, offset: Long = 0): Outcome<ContentReader> = observedUnavailable()
    suspend fun createFileObserved(parent: ObservedPathDirectory, rawName: String, operationId: String, maxDirectoryEntries: Int, afterOwnDirectoryRead: Boolean = false,
        retain: suspend (ObservedPathOutput) -> Unit): Outcome<ObservedPathMutationReceipt> = observedUnavailable()
    /** REQUIRED interpretation before effects. Legacy forwarding is strict ONLY. */
    suspend fun createFileObserved(parent: ObservedPathDirectory, rawName: String, operationId: String,
        maxDirectoryEntries: Int, afterOwnDirectoryRead: Boolean, interpretation: ObservedPathInterpretation,
        retain: suspend (ObservedPathOutput) -> Unit): Outcome<ObservedPathMutationReceipt> =
        if (interpretation == ObservedPathInterpretation.REPORTED_REGULAR_FILE)
            createFileObserved(parent, rawName, operationId, maxDirectoryEntries, afterOwnDirectoryRead, retain)
        else observedUnavailable()
    suspend fun openWriteObserved(output: ObservedPathOutput): Outcome<ObservedPathWriter> = observedUnavailable()
    suspend fun openReplaceObserved(source: ObservedPathSource): Outcome<ObservedPathWriter> = observedUnavailable()
    suspend fun renameObserved(source: ObservedPathSource, parent: ObservedPathDirectory, rawName: String,
        destination: ObservedPathDestinationExpectation, maxDirectoryEntries: Int, afterOwnDirectoryRead: Boolean = false, retain: suspend (Location) -> Unit): Outcome<ObservedPathMutationReceipt> = observedUnavailable()
    suspend fun deleteObserved(source: ObservedPathSource, maxDirectoryEntries: Int): Outcome<ObservedPathMutationReceipt> = observedUnavailable()
    suspend fun delete(source: SourceObject, guarantee: MutationGuarantee): Outcome<MutationReceipt>
    suspend fun setMode(source: SourceObject, mode: PosixMode): Outcome<DirectoryEntry>
    suspend fun setOwner(source: SourceObject, uid: Int?, gid: Int?): Outcome<DirectoryEntry>
    suspend fun setModified(source: SourceObject, time: Instant): Outcome<DirectoryEntry>
    suspend fun createLink(parent: Location, rawName: String, target: LinkTarget,
        guarantee: MutationGuarantee = MutationGuarantee.CONDITIONAL): Outcome<DirectoryEntry>
    /** Identity-bound directory inode/metadata + relevant namespace sync, NOT recursive child data.
     * No inspect-then-unbound fallback; unsupported implementations must retain unknown durability. */
    suspend fun syncDirectory(directory: DirectoryBinding): Outcome<MutationReceipt> = boundUnavailable()
    /** Bound output primitives MUST validate/pin the chosen anchor and ordered direct chain
     * through the syscall and required sync. Never implement by inspect + unbound fallback.
     * Directory revisions are not identity. Failed post-effect lineage validation is ambiguous. */
    suspend fun create(parent: DirectoryBinding, rawName: String, kind: CreationKind,
        guarantee: MutationGuarantee = MutationGuarantee.CONDITIONAL): Outcome<MutationReceipt> = boundUnavailable()
    suspend fun stage(parent: DirectoryBinding, operationId: String,
        guarantee: MutationGuarantee = MutationGuarantee.CONDITIONAL): Outcome<StagedObject> = boundUnavailable()
    suspend fun publish(stage: StagedObject, expected: ObjectEvidence, parent: DirectoryBinding, rawName: String,
        destination: DestinationExpectation, guarantee: MutationGuarantee): Outcome<MutationReceipt> = boundUnavailable()
    suspend fun rename(source: SourceObject, parent: DirectoryBinding, rawName: String,
        destination: DestinationExpectation, guarantee: MutationGuarantee): Outcome<MutationReceipt> = boundUnavailable()
    suspend fun createLink(parent: DirectoryBinding, rawName: String, target: LinkTarget,
        guarantee: MutationGuarantee = MutationGuarantee.CONDITIONAL): Outcome<MutationReceipt> = boundUnavailable()

}

/** CHECKED permits a disclosed race between final evidence check and pathname syscall.
 * Specifically opted-in CHECKED directory creation also accepts the post-mkdir/pre-open
 * observed-directory association race: sync acknowledges the observed inode, not attribution.
 * It must be an explicit policy choice. CONDITIONAL requires kernel/provider compare-and-act;
 * unsupported implementations MUST refuse before mutation, never silently downgrade.
 */
enum class MutationGuarantee { CONDITIONAL, CHECKED }
sealed interface DestinationExpectation {
    data object Absent : DestinationExpectation
    data class Existing(val expected: ObjectEvidence) : DestinationExpectation
}
/** Separate from identity-race policy. SYNCED acknowledges successful required data and
 * namespace sync for the observed destination, subject to filesystem/hardware guarantees;
 * it is not absolute power-loss certification. Unknown backends MUST retain NOT_CONFIRMED. */
enum class PublicationDurability { NOT_CONFIRMED, DATA_AND_NAMESPACE_SYNCED }
data class MutationReceipt(val observed: DirectoryEntry?, val guarantee: MutationGuarantee,
    val durability: PublicationDurability = PublicationDurability.NOT_CONFIRMED,
    val publicationStage: PublicationStage? = null) {
    init {
        publicationStage?.let { proof ->
            require(observed != null && observed.location != proof.stage.location)
            require(observed.metadata.type.valueOrNull() == EntryType.REGULAR_FILE)
            require(observed.evidence.objectToken == proof.stage.initialEvidence.objectToken && observed.evidence.revisionToken != null)
            if (proof.disposition == PublicationStageDisposition.RETAINED_ALIAS) require(proof.observedAlias!!.evidence == observed.evidence)
        }
    }
}
/** Explicit publication facts, never inferred by a caller inspecting a missing stage path. */
enum class PublicationStageDisposition { RETAINED_ALIAS, CONSUMED }
data class PublicationStage(val stage: StagedObject, val disposition: PublicationStageDisposition,
    val observedAlias: ObservedObject? = null) {
    init {
        require(stage.backendId.isNotBlank() && stage.operationId.isNotBlank())
        require(stage.initialEvidence.objectToken != null && stage.initialEvidence.revisionToken != null)
        when (disposition) {
            PublicationStageDisposition.RETAINED_ALIAS -> {
                require(observedAlias != null && observedAlias.location == stage.location)
                require(observedAlias.evidence.objectToken == stage.initialEvidence.objectToken && observedAlias.evidence.revisionToken != null)
            }
            PublicationStageDisposition.CONSUMED -> require(observedAlias == null)
        }
    }
}
/** Persist this and the latest inspect evidence after closing/flushing the writer. The initial
 * evidence becomes stale after writes. An operation ID is attribution, not authorization.
 */
data class StagedObject(val backendId: String, val operationId: String, val location: Location,
    val initialEvidence: ObjectEvidence)
data class ResumePoint(val expected: ObjectEvidence, val offset: Long, val prefixSha256: Digest) {
    init { require(offset >= 0); require(prefixSha256.algorithm == ChecksumAlgorithm.SHA256) }
}
interface ContentWriter : AutoCloseable {
    /** Writes exactly length or throws; no whole-file buffering. Serialize calls, close on exit. */
    suspend fun write(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size - offset)
    /** Flushes storage where available and returns evidence for a durable checkpoint. */
    suspend fun checkpoint(): ObjectEvidence
    override fun close()
}

class BackendRegistry(backends: List<StorageBackend>) {
    private val backends = backends.toList()
    init { require(backends.map { it.id }.distinct().size == backends.size) }
    fun resolve(location: Location): Outcome<StorageBackend> {
        val matches = backends.filter { it.accepts(location) }
        return when (matches.size) {
            1 -> Outcome.Success(matches.single())
            0 -> Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "No backend for location", location))
            else -> Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Ambiguous backend registration", location))
        }
    }
}

/** Injectable durable engine port. No fake queue/IDs or successful no-op controls. */
interface JobControlPort {
    suspend fun submit(request: OperationRequest): Outcome<JobId>
    /** Reserve/capture the actual original issuer owner before any preparation work.
     * Reservation does not copy/hash bytes, compact metadata, allocate a producer task,
     * write a journal row or open native content. It grants no consumer/job admission. */
    suspend fun reserveManagedInputPreparation(expectedBytes:Long,retain:(ManagedInputPreparation)->Unit):Outcome<ManagedInputPreparation> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original managed reservation unavailable"))
    suspend fun prepareReservedManagedInput(original:ManagedInputPreparation,bytes:ByteArray):Outcome<PreparedManagedInput> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original reserved preparation unavailable"))
    /** Only an explicit original reservation whose production entry was NEVER invoked.
     * No native mutation, retry, partial-producer cleanup or null/phase inference. */
    suspend fun settleUnstartedManagedInput(original:ManagedInputPreparation,retain:(ManagedInputUnstartedSettlement)->Unit):Outcome<Unit> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original unstarted settlement unavailable"))
    suspend fun verifyUnstartedManagedInputSettlement(original:ManagedInputPreparation,settlement:ManagedInputUnstartedSettlement):Outcome<Unit> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original unstarted settlement verification unavailable"))
    suspend fun prepareManagedInput(bytes: ByteArray, retain: (ManagedInputPreparation) -> Unit): Outcome<PreparedManagedInput> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Managed input preparation unavailable"))
    /** Distinct managed production from the exact live private source grant; no path
     * adoption. Requires actual EOF/finish and typed source retirement before sealing. */
    suspend fun prepareManagedInputFrom(request: StrictReadRequest, admission: PrivateReadAdmission,
        retain: (ManagedInputPreparation) -> Unit): Outcome<PreparedManagedInput> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Private source managed preparation unavailable"))
    suspend fun recoverPreparedManagedInput(original:ManagedInputPreparation,
        retain:(PreparedManagedInput)->Unit):Outcome<Unit> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original managed preparation recovery unavailable"))
    suspend fun submitManagedInput(request: OperationRequest, admission: ManagedInputAdmission): Outcome<JobId> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Managed input admission unavailable"))
    /** SAME live issuer validates its retained sealed native producer. Facts returned by
     * this query never claim a consumer, freeze future reads or authorize disposal.
     * After actual settlement, returns original facts from joined read receipts,
     * never a fresh post-close path observation or future-consumer permission. */
    suspend fun inspectManagedInput(admission: ManagedInputAdmission): Outcome<ManagedInputSeal> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Original managed input inspection unavailable"))
    suspend fun inspectManagedInputClaim(admission:ManagedInputAdmission):Outcome<ManagedInputClaimFacts> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original managed claim inspection unavailable"))
    /** Facts-only review; no freeze, native acquisition or cleanup on this call. */
    /** Read-only acknowledged historical receipt. A lookup never reconstructs a live
     * producer/review, claims future consumers or authorizes another deletion. */
    suspend fun inspectManagedInputDiscard(ref: ManagedInputRef): Outcome<ManagedInputDiscardReceipt> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Managed disposition receipt lookup unavailable"))
    suspend fun reviewManagedInputDiscard(admission: ManagedInputAdmission): Outcome<ManagedInputDiscardReview> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Original managed input disposition unavailable"))
    /** Retire only an unused original review reference. No input freeze/read/unlink. */
    suspend fun closeManagedInputDiscardReview(review: ManagedInputDiscardReview): Outcome<Boolean> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Managed review retirement unavailable"))
    suspend fun discardManagedInput(review: ManagedInputDiscardReview, choice: ManagedInputDiscardChoice): Outcome<ManagedInputDiscardReceipt> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Original managed input disposition unavailable"))
    suspend fun managedInputs(): Outcome<List<ManagedInputStatus>> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Managed input inspection unavailable"))
    suspend fun observe(id: JobId, emit: suspend (JobSnapshot) -> Unit): Outcome<Unit>
    suspend fun jobs(): Outcome<List<JobSnapshot>>
    suspend fun control(id: JobId, control: JobControl): Outcome<Unit>
}
object UnavailableJobs : JobControlPort {
    private fun unavailable() = Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Durable job engine is not installed"))
    override suspend fun submit(request: OperationRequest): Outcome<JobId> = unavailable()
    override suspend fun observe(id: JobId, emit: suspend (JobSnapshot) -> Unit): Outcome<Unit> = unavailable()
    override suspend fun jobs(): Outcome<List<JobSnapshot>> = unavailable()
    override suspend fun control(id: JobId, control: JobControl): Outcome<Unit> = unavailable()
}

private fun boundUnavailable() = Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Backend cannot enforce chosen directory binding"))
