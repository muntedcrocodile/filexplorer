package dev.muntedcrocodile.filexplorer.operations

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.JobPolicy
import dev.muntedcrocodile.filexplorer.runtime.*
import kotlinx.coroutines.*
import java.time.Instant
import java.util.UUID

/** Separate from JobPolicy.CHECKED. An observed choice never selects/changes that policy. */
sealed interface OperationAssurance {
    data object Strong : OperationAssurance
    /** Caller must present ADR0008 risks and obtain this explicit per-operation choice. */
    data class ObservedPath(val acceptedAt: Instant, val limits: ObservedPathLimits = ObservedPathLimits()) : OperationAssurance
}
/** Immutable source observations are copied at prepare(), before any dispatcher boundary. */
sealed interface OperationOffer {
    data class Copy(val sources: List<DirectoryEntry>, val destination: DirectoryEntry,
        val binding: DirectoryBinding? = null, val options: TransferOptions = TransferOptions()) : OperationOffer
    data class Create(val parent: DirectoryEntry, val rawName: String, val kind: CreationKind,
        val binding: DirectoryBinding? = null) : OperationOffer
    data class Rename(val source: DirectoryEntry, val parent: DirectoryEntry, val newRawName: String,
        val binding: DirectoryBinding? = null) : OperationOffer
    data class Delete(val sources: List<DirectoryEntry>, val confirmedAt: Instant) : OperationOffer
}
enum class OperationSemantics { STRONG, OBSERVED_PATH }
enum class EditorSaveGuarantee { REQUIRE_ATOMIC, EXPLICIT_NON_ATOMIC }
/** No editor input ownership bridge is supplied by this model. Atomic choice is independent. */
data class EditorOperationAvailability(val guarantee: EditorSaveGuarantee, val available: Boolean = false,
    val reason: String = "Editor save uses its separate input/custody workflow; observed editor bridge unavailable")
class OperationReview internal constructor(internal val issuer: Any, val token: String, val request: OperationRequest,
    val semantics: OperationSemantics, val newJobPolicy: JobPolicy, val disclosures: List<String>,
    val originalSources: List<DirectoryEntry>, val chosenParent: DirectoryEntry?)
enum class AdmissionPhase { SUBMITTING, ADMITTED, REJECTED, UNKNOWN }
enum class AdmissionPersistence { PROCESS_MEMORY_ONLY }
data class OperationAdmission(val attempt: String, val request: OperationRequest, val phase: AdmissionPhase,
    val actualJob: JobId? = null, val failure: Failure? = null,
    val registration: AdmissionPersistence = AdmissionPersistence.PROCESS_MEMORY_ONLY,
    val originalSources: List<DirectoryEntry> = emptyList(), val chosenParent: DirectoryEntry? = null)

/** Application-owned review/admission model. No UI, durable queue, policy downgrade or retry.
 * UI cancellation detaches await only. The actual engine/journal is admission authority; memory
 * SUBMITTING is not durable and process death never proves rejection. Each model is generation-bound. */
class ApplicationOperations internal constructor(private val custody: ApplicationJobCustody,
    private val lease: JobCustodyLease, files: FileWorkspace, private val policy: JobPolicy) {
    private val issuer = Any(); private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var files: FileWorkspace? = files
    private var closed = false
    private data class Prepared(val review: OperationReview, var consumed: Boolean = false)
    private val reviews = linkedMapOf<String, Prepared>()
    private val admissions = linkedMapOf<String, OperationAdmission>()
    private val tasks = linkedMapOf<String, Deferred<Outcome<JobId>>>()
    private fun failure(code: FailureCode, message: String) = Outcome.Failed(Failure(code, message))

    fun prepare(offer: OperationOffer, assurance: OperationAssurance = OperationAssurance.Strong): Outcome<OperationReview> {
        val request: OperationRequest
        var originals: List<DirectoryEntry> = emptyList()
        var parent: DirectoryEntry? = null
        val bounds = OperationReviewBounds()
        try {
            fun sources(values: Iterable<DirectoryEntry>) = ownedApplicationList(values, 1000).also { require(it.isNotEmpty()); require(it.map { v -> v.location }.toSet().size == it.size) }
            fun source(row: DirectoryEntry): SourceObject {
                bounds.entry(row)
                require(row.rawName !in setOf(".", "..") && row.rawName.isNotEmpty())
                if (assurance is OperationAssurance.Strong) require(!row.evidence.objectToken.isNullOrBlank() && !row.evidence.revisionToken.isNullOrBlank())
                else require(row.metadata.type == Metadata.Reported(EntryType.REGULAR_FILE))
                return SourceObject(row.location, row.evidence)
            }
            fun binding(row: DirectoryEntry, original: DirectoryBinding?): DirectoryBinding? {
                bounds.entry(row); parent = row
                require(row.metadata.type == Metadata.Reported(EntryType.DIRECTORY))
                if (assurance !is OperationAssurance.Strong) { require(original == null); return null }
                val identity = DirectoryIdentity(row.location, row.evidence.objectToken?.takeIf { it.isNotBlank() } ?: error("No chosen directory identity"))
                val chosen = original?.copy(descendants = ownedApplicationList(original.descendants, 256)) ?: DirectoryBinding(identity)
                for (item in listOf(chosen.anchor) + chosen.descendants) { bounds.location(item.location); bounds.text(item.objectToken) }
                require((chosen.descendants.lastOrNull() ?: chosen.anchor) == identity)
                return chosen
            }
            fun consent(rows: List<DirectoryEntry>, parent: DirectoryEntry?): ObservedPathConsent? = (assurance as? OperationAssurance.ObservedPath)?.let {
                require(rows.size <= it.limits.maxFiles)
                parent?.let { p -> require(p.metadata.type == Metadata.Reported(EntryType.DIRECTORY)) }
                ObservedPathConsent(ownedApplicationList(rows.map { r -> ObservedPathSource(r.location, PathObservation.from(r)) }, it.limits.maxFiles),
                    parent?.let { p -> ObservedPathDirectory(p.location, PathObservation.from(p)) }, it.acceptedAt, it.limits)
            }
            fun name(raw: String) { require(raw.isNotEmpty() && raw !in setOf(".", "..") && '/' !in raw && '\u0000' !in raw && raw.length <= 4096) }
            request = ownedApplicationRequest(when (offer) {
                is OperationOffer.Copy -> { val rows = sources(offer.sources); originals = rows
                    OperationRequest.Copy(rows.map(::source), offer.destination.location, offer.options, binding(offer.destination, offer.binding), consent(rows, offer.destination)) }
                is OperationOffer.Create -> { name(offer.rawName); if (assurance is OperationAssurance.ObservedPath) require(offer.kind == CreationKind.EMPTY_FILE)
                    OperationRequest.Create(offer.parent.location, offer.rawName, offer.kind, binding(offer.parent, offer.binding), consent(emptyList(), offer.parent)) }
                is OperationOffer.Rename -> { name(offer.newRawName); originals = listOf(offer.source)
                    OperationRequest.Rename(source(offer.source), offer.newRawName, binding(offer.parent, offer.binding), consent(listOf(offer.source), offer.parent)) }
                is OperationOffer.Delete -> { val rows = sources(offer.sources); originals = rows
                    // Initial application model has no recursive-preview/consent builder.
                    require(rows.none { it.metadata.type == Metadata.Reported(EntryType.DIRECTORY) })
                    OperationRequest.Delete(PermanentDeletionConsent(rows.map(::source), offer.confirmedAt), consent(rows, null)) }
            })
        } catch (_: Exception) { return failure(FailureCode.INVALID_INPUT, "Review requires bounded exact sources, chosen parent evidence and supported explicit scope") }
        val observed = request.observedPathConsent() != null
        val disclosures = if (observed) listOf("Explicit observed-path checks can affect a replacement at the same address despite rechecks.",
            "Direct new outputs/partial bytes may be visible; writes are non-atomic, reads are not snapshots and durability is NOT_CONFIRMED.",
            "Unknown outcomes retain actual addresses; no automatic replay, cleanup, move-source deletion or permission bypass.")
            else listOf("Identity-bound operation; actual backend primitive and persisted job policy can still refuse.")
        val review = OperationReview(issuer, UUID.randomUUID().toString(), request,
            if (observed) OperationSemantics.OBSERVED_PATH else OperationSemantics.STRONG, policy, ownedApplicationList(disclosures, 4), ownedApplicationList(originals, 1000), parent)
        return synchronized(lock) {
            if (closed || reviews.size + admissions.size >= 64) failure(FailureCode.CONFLICT, "Review/admission owner unavailable or bounded capacity reached")
            else { reviews[review.token] = Prepared(review); Outcome.Success(review) }
        }
    }
    /** Required enablement signal for a later dialog; admission rechecks it independently. */
    suspend fun availability(): Outcome<Unit> = custody.ready(lease)
    fun editorAvailability(choice: EditorSaveGuarantee) = EditorOperationAvailability(choice)
    fun snapshots(): List<OperationAdmission> = synchronized(lock) { ownedApplicationList(admissions.values, 64) }
    fun discardReview(review: OperationReview): Outcome<Unit> = synchronized(lock) {
        val actual = reviews[review.token]
        if (review.issuer !== issuer || actual?.review !== review || actual.consumed) failure(FailureCode.CHANGED, "Review is stale/consumed")
        else { reviews.remove(review.token); Outcome.Success(Unit) }
    }
    /** Call once for the offered review. Cancelling this await cannot cancel process-owned submit. */
    suspend fun submit(review: OperationReview): Outcome<JobId> {
        val task = synchronized(lock) {
            val actual = reviews[review.token]
            if (closed || review.issuer !== issuer || actual?.review !== review || actual.consumed)
                return failure(FailureCode.CHANGED, "Review is stale/consumed; no resubmit")
            actual.consumed = true; reviews.remove(review.token)
            admissions[review.token] = OperationAdmission(review.token, review.request, AdmissionPhase.SUBMITTING, originalSources = review.originalSources, chosenParent = review.chosenParent)
            scope.async(start = CoroutineStart.LAZY) { admit(review) }.also { tasks[review.token] = it; it.start() }
        }
        return task.await()
    }
    private fun resolved(attempt: String, id: JobId) = synchronized(lock) {
        admissions[attempt]?.let { admissions[attempt] = it.copy(phase = AdmissionPhase.ADMITTED, actualJob = id, failure = null) }; Unit
    }
    private fun unknown(attempt: String, failure: Failure) = synchronized(lock) {
        admissions[attempt]?.takeUnless { it.phase == AdmissionPhase.ADMITTED || it.phase == AdmissionPhase.REJECTED }?.let { admissions[attempt] = it.copy(phase = AdmissionPhase.UNKNOWN, failure = failure) }; Unit
    }
    private suspend fun admit(review: OperationReview): Outcome<JobId> {
        var held = false
        try {
            val ready = custody.ready(lease); if (ready is Outcome.Failed) { unknown(review.token, ready.failure); return ready }
            // Full bounded history baseline: repeated legitimate requests must not be silently omitted.
            val baseline = custody.matches(lease, review.request, emptySet(), 1000)
            if (baseline is Outcome.Failed) { unknown(review.token, baseline.failure); return baseline }
            val ids = (baseline as Outcome.Success).value
            if (ids.truncated) return failure(FailureCode.AMBIGUOUS_OUTCOME, "Admission baseline is incomplete; no submission").also { unknown(review.token, it.failure) }
            val hold = custody.hold(lease, review.token, review.request, ids.ids.toSet(), exactInvocation = true, rejected = { code ->
                synchronized(lock) { admissions[review.token]?.let { admission -> admissions[review.token] = admission.copy(phase = AdmissionPhase.REJECTED,
                    failure = Failure(code, "Actual engine refused before attempting a queue record; no automatic retry")) } }
            }) { resolved(review.token, it) }
            if (hold is Outcome.Failed) { unknown(review.token, hold.failure); return hold }; held = true
            currentCoroutineContext().ensureActive()
            val gateway = synchronized(lock) { files } ?: throw CancellationException("Original runtime closed")
            val result = withContext(dev.muntedcrocodile.filexplorer.jobs.JobAdmissionCapture(attempted = { custody.captureAttempt(lease, review.token, it) }) { custody.captureRefusal(lease, review.token, it) }) {
                gateway.submit(review.request)
            }
            // Actual returned ID is known before any further suspension/delivery.
            if (result is Outcome.Success) {
                synchronized(lock) { admissions[review.token] = admissions.getValue(review.token).copy(actualJob = result.value) }
                custody.returned(lease, review.token, result.value)
            }
            val reconciled = custody.reconcile(lease, review.token)
            if (reconciled is Outcome.Success) {
                if (result is Outcome.Success && result.value != reconciled.value) {
                    val error = Failure(FailureCode.AMBIGUOUS_OUTCOME, "Returned and journal-confirmed admission IDs differ; retain original facts")
                    synchronized(lock) { admissions[review.token] = admissions.getValue(review.token).copy(phase = AdmissionPhase.UNKNOWN, failure = error) }
                    return Outcome.Failed(error)
                }
                return reconciled
            }
            val error = (reconciled as Outcome.Failed).failure
            unknown(review.token, error); return reconciled
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) { if (held) custody.reconcile(lease, review.token) }
            unknown(review.token, Failure(FailureCode.AMBIGUOUS_OUTCOME, "Admission delivery interrupted; original engine lookup required, never replay"))
            throw cancel
        } catch (_: Exception) {
            withContext(NonCancellable) { if (held) custody.reconcile(lease, review.token) }
            val error = Failure(FailureCode.AMBIGUOUS_OUTCOME, "Submission failed/delivery unknown; retained for inspection, no replay")
            unknown(review.token, error); return Outcome.Failed(error)
        }
    }
    suspend fun reconcile(attempt: String): Outcome<JobId> = custody.reconcile(lease, attempt)
    fun dismissAdmitted(attempt: String): Outcome<Unit> {
        val result = synchronized(lock) {
            if (admissions[attempt]?.phase != AdmissionPhase.ADMITTED || tasks[attempt]?.isCompleted == false) failure(FailureCode.CONFLICT, "Only accounted admission metadata may be dismissed")
            else { admissions.remove(attempt); tasks.remove(attempt); Outcome.Success(Unit) }
        }
        if (result is Outcome.Success) custody.forgetAdmission(lease, attempt)
        return result
    }
    internal suspend fun shutdown() = withContext(NonCancellable) {
        synchronized(lock) { closed = true }; scope.cancel(); scope.coroutineContext[Job]!!.join()
        // A retained old model holds only metadata, never a stale facade/engine capability.
        synchronized(lock) {
            for ((attempt, row) in admissions.toMap()) if (row.phase == AdmissionPhase.SUBMITTING)
                admissions[attempt] = row.copy(phase = AdmissionPhase.UNKNOWN,
                    failure = Failure(FailureCode.AMBIGUOUS_OUTCOME, "Original admission owner stopped before confirmed delivery; never replay"))
            files = null; reviews.clear(); tasks.clear()
        }
    }
}
