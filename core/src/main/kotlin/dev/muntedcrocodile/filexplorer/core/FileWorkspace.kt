package dev.muntedcrocodile.filexplorer.core

enum class FailureCode {
    DENIED, NOT_FOUND, DISCONNECTED, UNSUPPORTED, CONFLICT, CHANGED,
    REVOKED_GRANT, CANCELLED, INVALID_INPUT, AMBIGUOUS_OUTCOME, IO,
}
data class Failure(val code: FailureCode, val message: String, val location: Location? = null)
sealed interface Outcome<out T> {
    data class Success<T>(val value: T) : Outcome<T>
    data class Failed(val failure: Failure) : Outcome<Nothing>
}
sealed interface ListingEvent {
    data class Entries(val entries: List<DirectoryEntry>) : ListingEvent
    data class Totals(val allocatedBlocks: Metadata<BlockCount>) : ListingEvent
    /** A partial listing must not appear to be complete or empty. */
    data class Incomplete(val failure: Failure) : ListingEvent
}

/** The single application-facing storage/operation seam. All UI, editor, archive and backend
 * contract suites should consume this facade, not protocol clients or java.io.File directly.
 * Implementations dispatch blocking IO off the UI thread and honour coroutine cancellation.
 * Observer callbacks are ordered and provide backpressure; observers stop on cancellation.
 * list returns Success only after complete enumeration; partial entries may precede Failed.
 * Inputs retain original Location identity; display strings must never be parsed as handles.
 * No implementation is registered in the foundation app.
 */
interface FileWorkspace {
    suspend fun inspect(location: Location): Outcome<DirectoryEntry>
    suspend fun capabilities(location: Location): Outcome<LocationCapabilities>
    suspend fun parent(location: Location): Outcome<ParentNavigation>
    suspend fun list(location: Location, emit: suspend (ListingEvent) -> Unit): Outcome<Unit>
    /** Validate expected evidence before reading. Unsupported offset access fails explicitly. */
    suspend fun openRead(location: Location, expected: ObjectEvidence?, offsetBytes: Long = 0): Outcome<ContentReader>
    /** Distinct genuine identity/revision-bound owned read. Default refuses without IO or
     * callback; never forwards legacy or observed reads. Real dispatch must refuse cap0
     * before acquisition and retain the ACTUAL opening before metadata/network/OPEN. */
    suspend fun openReadStrict(request: StrictReadRequest, retain: (OwnedStrictRead) -> Unit): Outcome<Unit> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Owned strict read is not implemented"))
    /** Private content requires its actual producer-owned reservation in addition to
     * strict evidence. Never falls back to generic/control/observed or legacy reads. */
    suspend fun openReadPrivateStrict(request: StrictReadRequest, admission: PrivateReadAdmission,
        retain: (OwnedStrictRead) -> Unit): Outcome<Unit> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Private strict read is not implemented"))
    /** Explicit owned read only. Default refuses without IO/callback; never forwards legacy
     * openRead. The nonsuspending callback accepts the actual opening holder BEFORE backend
     * IO/cancellable delivery. Outcome carries no naked reader; discarded replies leave the
     * registered concrete owner inspectable until acknowledged close/join. */
    suspend fun openReadObserved(request: ObservedReadRequest, retain: (OwnedObservedRead) -> Unit): Outcome<Unit> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Owned observed read is not implemented"))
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
    /** Capture the actual preparation before private journal/native IO. The issuer owns a
     * bounded copy before dispatch; discarded delivery remains discoverable by ref. */
    suspend fun prepareManagedInput(bytes: ByteArray, retain: (ManagedInputPreparation) -> Unit): Outcome<PreparedManagedInput> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Managed input preparation unavailable"))
    /** Distinct managed production from the exact live private source grant; no path
     * adoption. Requires actual EOF/finish and typed source retirement before sealing. */
    suspend fun prepareManagedInputFrom(request: StrictReadRequest, admission: PrivateReadAdmission,
        retain: (ManagedInputPreparation) -> Unit): Outcome<PreparedManagedInput> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Private source managed preparation unavailable"))
    /** Resolve only the SAME retained preparation after its actual original task joins.
     * Capture the original successfully committed capability before delivery. No new
     * production, ref/hash adoption, consumer, job, retry or cleanup is authorized. */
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
    /** Emits the current durable snapshot first, then changes until terminal state/cancellation. */
    suspend fun observeJob(id: JobId, emit: suspend (JobSnapshot) -> Unit): Outcome<Unit>
    suspend fun jobs(): Outcome<List<JobSnapshot>>
    suspend fun controlJob(id: JobId, control: JobControl): Outcome<Unit>
}

/** Bounded streaming, no mandatory whole-file buffering. Caller must close on every exit.
 * read fills at most length bytes, returns -1 at EOF; zero only for a zero length request.
 */
interface ContentReader : AutoCloseable {
    suspend fun read(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size - offset): Int
    override fun close()
}
