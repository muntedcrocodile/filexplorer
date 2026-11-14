package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.jobs.OwnedJobJournal
import kotlinx.coroutines.*
import java.util.UUID

@JvmInline value class JobCustodyGeneration(val value: String)
class JobCustodyLease internal constructor(val generation: JobCustodyGeneration, internal val issuer: Any)
enum class AddressFactDisposition { ADDRESS_FACTS_ONLY }
enum class ApplicationCustodyPhase { EMPTY, RESERVED, ACTIVE, STOPPING, ATTENTION, CLOSE_FAILED }
data class JobAdmissionReceipt(val attempt: String, val job: JobId)
data class JobCustodyDispositionReceipt(val generation: JobCustodyGeneration, val addresses: List<ObservedPathCustody>,
    val admissions: List<JobAdmissionReceipt>, val explicitAddressAcknowledgement: Boolean)
class ApplicationJobInspection internal constructor(internal val issuer: Any, internal val lease: JobCustodyLease?,
    val phase: ApplicationCustodyPhase, val owner: JobOwnerCustodySnapshot?, val pendingAdmissions: Int,
    val lastDisposition: JobCustodyDispositionReceipt?) {
    val generation get() = lease?.generation
}

/** Application memory custody, not a durable queue/store. One reserved/captured owner maximum.
 * Inspection is independent of withServices. No metadata operation authorizes user-file IO. */
class ApplicationJobCustody {
    private val lock = Any(); private val issuer = Any()
    private data class Pending(val request: OperationRequest, val excluded: Set<JobId>, val resolved: (JobId) -> Unit, val rejected: (FailureCode) -> Unit, val exactInvocation: Boolean, var actualAttempt: JobAdmissionAttempt? = null, var returned: JobId? = null, var refusal: JobAdmissionRefusal? = null)
    private class Slot(val lease: JobCustodyLease) {
        @Volatile var engine: DurableJobEngine? = null; var ready = false; var stopping = false; var closeFailed = false
        val pending = linkedMapOf<String, Pending>(); val receipts = ArrayList<JobAdmissionReceipt>()
    }
    private var current: Slot? = null
    private var last: JobCustodyDispositionReceipt? = null
    private fun failed(code: FailureCode, message: String) = Outcome.Failed(Failure(code, message))
    internal fun reserve(): Outcome<JobCustodyLease> = synchronized(lock) {
        if (current != null) failed(FailureCode.CONFLICT, "Existing job owner/custody must be accounted before replacement")
        else JobCustodyLease(JobCustodyGeneration(UUID.randomUUID().toString()), issuer).let { current = Slot(it); Outcome.Success(it) }
    }
    /** Synchronous publication, called before factory wake. Never waits, opens IO or calls engine. */
    internal fun capture(lease: JobCustodyLease, engine: DurableJobEngine) = synchronized(lock) {
        val slot = current; check(lease.issuer === issuer && slot?.lease === lease && slot.engine == null)
        slot.engine = engine
    }
    internal fun activate(lease: JobCustodyLease) = synchronized(lock) {
        val slot = current; check(slot?.lease === lease && slot.engine != null && !slot.stopping); slot.ready = true
    }
    internal fun captured(lease: JobCustodyLease): Boolean = synchronized(lock) { current?.takeIf { it.lease === lease }?.engine != null }
    suspend fun inspect(limit: Int = 128): Outcome<ApplicationJobInspection> {
        if (limit !in 1..1000) return failed(FailureCode.INVALID_INPUT, "Custody inspection limit must be 1..1000")
        val slot = synchronized(lock) { current }
        if (slot == null) return synchronized(lock) {
            if (current != null) failed(FailureCode.CHANGED, "Job owner changed during inspection")
            else Outcome.Success(ApplicationJobInspection(issuer, null, ApplicationCustodyPhase.EMPTY, null, 0, last))
        }
        val report = slot.engine?.inspectOwnerCustody(limit)
        if (report is Outcome.Failed) return report
        return synchronized(lock) {
            if (current !== slot) return@synchronized failed(FailureCode.CHANGED, "Job owner changed during inspection")
            val actual = (report as? Outcome.Success)?.value
            val phase = when {
                slot.closeFailed -> ApplicationCustodyPhase.CLOSE_FAILED
                actual == null -> ApplicationCustodyPhase.RESERVED
                actual.unconfirmed.entries.isNotEmpty() || actual.unconfirmed.truncated || (slot.pending.isNotEmpty() && actual.quiescent) || (!actual.admissionOpen && !slot.stopping) -> ApplicationCustodyPhase.ATTENTION
                slot.stopping -> ApplicationCustodyPhase.STOPPING
                else -> ApplicationCustodyPhase.ACTIVE
            }
            Outcome.Success(ApplicationJobInspection(issuer, slot.lease, phase, actual, slot.pending.size, last))
        }
    }
    internal suspend fun ready(lease: JobCustodyLease): Outcome<Unit> {
        val slot = synchronized(lock) { current?.takeIf { it.lease === lease && lease.issuer === issuer && it.ready && !it.stopping && !it.closeFailed } }
            ?: return failed(FailureCode.CHANGED, "Exact runtime job-custody generation is unavailable")
        return when (val report = slot.engine!!.inspectOwnerCustody(1)) {
            is Outcome.Failed -> report
            is Outcome.Success -> if (!report.value.admissionOpen || report.value.unconfirmed.entries.isNotEmpty() || report.value.unconfirmed.truncated)
                failed(FailureCode.IO, "Job owner/custody needs attention; no new admission") else Outcome.Success(Unit)
        }
    }
    internal fun hold(lease: JobCustodyLease, attempt: String, request: OperationRequest, excludedIds: Set<JobId>, exactInvocation: Boolean = false, rejected: (FailureCode) -> Unit = {}, resolved: (JobId) -> Unit): Outcome<Unit> {
        val frozen: OperationRequest; val excluded: Set<JobId>
        try { frozen = ownedApplicationRequest(request); excluded = ownedApplicationList(excludedIds, 1000).toSet() }
        catch (_: Exception) { return failed(FailureCode.INVALID_INPUT, "Admission ownership snapshot invalid") }
        return synchronized(lock) {
            val slot = current?.takeIf { it.lease === lease && it.ready && !it.stopping } ?: return@synchronized failed(FailureCode.CHANGED, "Admission generation is stale")
            if (slot.pending.size + slot.receipts.size >= 64 || attempt in slot.pending || slot.receipts.any { it.attempt == attempt }) return@synchronized failed(FailureCode.CONFLICT, "Bounded admission custody is full or attempt reused")
            slot.pending[attempt] = Pending(frozen, excluded, resolved, rejected, exactInvocation); Outcome.Success(Unit)
        }
    }
    internal fun returned(lease: JobCustodyLease, attempt: String, id: JobId) = synchronized(lock) {
        current?.takeIf { it.lease === lease }?.pending?.get(attempt)?.let { check(it.returned == null || it.returned == id); it.returned = id }; Unit
    }
    internal fun captureAttempt(lease: JobCustodyLease, attempt: String, token: JobAdmissionAttempt) {
        val slot = synchronized(lock) { current?.takeIf { it.lease === lease } } ?: return
        synchronized(lock) {
            val pending = slot.pending[attempt]
            if (current === slot && pending != null && pending.actualAttempt == null && slot.engine?.recognizesAdmissionAttempt(token, pending.request) == true)
                pending.actualAttempt = token
        }
    }
    internal fun captureRefusal(lease: JobCustodyLease, attempt: String, token: JobAdmissionRefusal) {
        val slot = synchronized(lock) { current?.takeIf { it.lease === lease } } ?: return
        val facts = (slot.engine?.inspectAdmissionRefusal(token) as? Outcome.Success)?.value ?: return
        synchronized(lock) {
            val pending = slot.pending[attempt]
            if (current === slot && pending != null && pending.request == facts.request && pending.refusal == null)
                pending.refusal = token
        }
    }
    private fun resolveRefusal(lease: JobCustodyLease, attempt: String): FailureCode? {
        val slot = synchronized(lock) { current?.takeIf { it.lease === lease } } ?: return null
        val pending = synchronized(lock) { slot.pending[attempt] } ?: return null
        val token = pending.refusal ?: return null
        val engine = slot.engine ?: return null
        val facts = (engine.inspectAdmissionRefusal(token) as? Outcome.Success)?.value ?: return null
        return synchronized(lock) {
            if (current !== slot || slot.pending[attempt] !== pending || pending.returned != null || facts.request != pending.request) null
            else { slot.pending.remove(attempt); pending.rejected(facts.code); engine.retireAdmissionRefusal(token); facts.code }
        }
    }
    internal suspend fun matches(lease: JobCustodyLease, request: OperationRequest, excluded: Set<JobId>, limit: Int): Outcome<CommittedAdmissionMatches> {
        val frozen: OperationRequest; val owned: Set<JobId>
        try { frozen = ownedApplicationRequest(request); owned = ownedApplicationList(excluded, 1000).toSet() }
        catch (_: Exception) { return failed(FailureCode.INVALID_INPUT, "Admission inspection snapshot invalid") }
        val slot = synchronized(lock) { current?.takeIf { it.lease === lease } }
            ?: return failed(FailureCode.CHANGED, "Original engine generation is no longer retained")
        return slot.engine?.inspectCommittedAdmissions(frozen, owned, limit) ?: failed(FailureCode.UNSUPPORTED, "Job engine not captured")
    }
    internal suspend fun reconcile(lease: JobCustodyLease, attempt: String): Outcome<JobId> {
        resolveRefusal(lease, attempt)?.let { return failed(it, "Actual engine refused before attempting a queue record; no automatic retry") }
        val slot = synchronized(lock) { current?.takeIf { it.lease === lease } }
        if (slot == null) return synchronized(lock) { last?.takeIf { it.generation == lease.generation }?.admissions?.singleOrNull { it.attempt == attempt }?.let { Outcome.Success(it.job) }
            ?: failed(FailureCode.AMBIGUOUS_OUTCOME, "Original admission remains unknown; never resubmit") }
        val pending = synchronized(lock) { slot.pending[attempt] }
            ?: return synchronized(lock) { slot.receipts.singleOrNull { it.attempt == attempt }?.let { Outcome.Success(it.job) } ?: failed(FailureCode.CHANGED, "Admission attempt not retained") }
        val actualAttempt = pending.actualAttempt
        if (actualAttempt != null) {
            val facts = slot.engine?.inspectAdmissionAttempt(actualAttempt)
                ?: return failed(FailureCode.UNSUPPORTED, "Actual admission engine unavailable")
            if (facts is Outcome.Failed) return facts
            val actual = (facts as Outcome.Success).value
            val id = actual.committedJob ?: return failed(FailureCode.AMBIGUOUS_OUTCOME, "Actual invocation has no confirmed queue record; no replay")
            if (actual.request != pending.request) return failed(FailureCode.CHANGED, "Actual invocation request differs")
            return synchronized(lock) {
                if (current !== slot || slot.pending[attempt] !== pending || pending.returned?.let { it != id } == true)
                    failed(FailureCode.AMBIGUOUS_OUTCOME, "Actual invocation/returned admission changed")
                else { pending.resolved(id); slot.pending.remove(attempt); slot.receipts += JobAdmissionReceipt(attempt, id); slot.engine!!.retireAdmissionAttempt(actualAttempt); Outcome.Success(id) }
            }
        }
        if (pending.exactInvocation && pending.returned == null)
            return failed(FailureCode.AMBIGUOUS_OUTCOME, "No actual invocation witness; matching requests alone cannot identify this call")
        val candidates = slot.engine?.inspectCommittedAdmissions(pending.request, pending.excluded, if (pending.returned != null) 1000 else 2)
            ?: return failed(FailureCode.UNSUPPORTED, "Job owner not captured")
        if (candidates is Outcome.Failed) return candidates
        val match = (candidates as Outcome.Success).value
        if (match.truncated || (pending.returned == null && match.ids.size != 1) || (pending.returned != null && pending.returned !in match.ids))
            return failed(FailureCode.AMBIGUOUS_OUTCOME, "No exact returned or unique confirmed admission; no replay")
        return synchronized(lock) {
            if (current !== slot || slot.pending[attempt] !== pending) return@synchronized failed(FailureCode.CHANGED, "Admission custody changed")
            val id = pending.returned ?: match.ids.single()
            if (pending.returned != null && pending.returned != id) return@synchronized failed(FailureCode.AMBIGUOUS_OUTCOME, "Returned ID differs from confirmed request; retain both facts")
            pending.resolved(id); slot.pending.remove(attempt); slot.receipts += JobAdmissionReceipt(attempt, id); Outcome.Success(id)
        }
    }
    internal suspend fun finishUnopened(lease: JobCustodyLease, closeJournal: suspend () -> Unit): Outcome<Unit> {
        val slot = synchronized(lock) { current?.takeIf { it.lease === lease && it.engine == null } } ?: return failed(FailureCode.CHANGED, "Unopened reservation changed")
        return try { closeJournal(); synchronized(lock) { check(current === slot && slot.engine == null); last = JobCustodyDispositionReceipt(lease.generation, emptyList(), emptyList(), false); current = null }; Outcome.Success(Unit) }
        catch (_: Throwable) { synchronized(lock) { slot.closeFailed = true }; failed(FailureCode.IO, "Unopened journal closure uncertain; reservation retained") }
    }
    /** Original Application close first joins work without closing the journal that
     * must receive late actual transport settlement. Legacy final quiesce stays separate. */
    internal suspend fun quiesceWork(lease:JobCustodyLease):Outcome<Unit> {
        val slot=synchronized(lock){current?.takeIf{it.lease===lease&&lease.issuer===issuer}}
            ?:return failed(FailureCode.CHANGED,"Original work owner changed")
        val engine=synchronized(lock){slot.ready=false;slot.stopping=true;slot.engine}
            ?:return failed(FailureCode.IO,"Original work owner not captured")
        return engine.quiesceWorkAndJoin()
    }
    internal suspend fun quiesce(lease: JobCustodyLease): Outcome<Unit> = withContext(NonCancellable) {
        val slot = synchronized(lock) { current?.takeIf { it.lease === lease } } ?: return@withContext synchronized(lock) {
            if (last?.generation == lease.generation && lease.issuer === issuer) Outcome.Success(Unit) else failed(FailureCode.CHANGED, "Closing generation is stale")
        }
        synchronized(lock) { slot.ready = false; slot.stopping = true }
        val engine = slot.engine ?: return@withContext failed(FailureCode.IO, "Uncaptured reservation needs confirmed journal closure")
        try { engine.shutdown() } catch (failure: Throwable) {
            if(failure is dev.muntedcrocodile.filexplorer.jobs.JobOwnerCloseDeferred&&engine.recognizesCloseDeferral(failure))
                return@withContext failed(FailureCode.CONFLICT,"Original job owner references remain retained; journal stays available")
            synchronized(lock) { slot.closeFailed = true }; return@withContext failed(FailureCode.IO, "Actual job owner close failed; retained")
        }
        for (attempt in synchronized(lock) { slot.pending.keys.toList() }) reconcile(lease, attempt)
        val report = engine.inspectOwnerCustody(1000)
        if (report is Outcome.Failed) return@withContext report
        val actual = (report as Outcome.Success).value
        synchronized(lock) {
            if (current !== slot) return@synchronized failed(FailureCode.CHANGED, "Closing job owner changed")
            if (!actual.quiescent || !actual.journalCloseConfirmed || actual.unconfirmed.truncated || actual.unconfirmed.entries.isNotEmpty() || slot.pending.isNotEmpty())
                return@synchronized failed(FailureCode.AMBIGUOUS_OUTCOME, "Quiesced owner retains unaccounted process-only custody")
            last = JobCustodyDispositionReceipt(lease.generation, emptyList(), java.util.Collections.unmodifiableList(slot.receipts.toList()), false); current = null; Outcome.Success(Unit)
        }
    }
    /** No resource ownership is outstanding; metadata/admission facts may still hold replacement. */
    internal suspend fun knownClosed(lease: JobCustodyLease): Boolean {
        val slot = synchronized(lock) { current?.takeIf { it.lease === lease } }
            ?: return synchronized(lock) { lease.issuer === issuer && last?.generation == lease.generation }
        if (synchronized(lock) { slot.closeFailed }) return false
        val report = slot.engine?.inspectOwnerCustody(1) as? Outcome.Success ?: return false
        return report.value.quiescent && report.value.journalCloseConfirmed
    }
    internal fun holdsOwner(): Boolean = synchronized(lock) { current != null }
    internal fun forgetAdmission(lease: JobCustodyLease, attempt: String) = synchronized(lock) {
        current?.takeIf { it.lease === lease }?.receipts?.removeAll { it.attempt == attempt }; Unit
    }
    suspend fun acknowledgeFacts(inspection: ApplicationJobInspection, disposition: AddressFactDisposition): Outcome<JobCustodyDispositionReceipt> {
        if (inspection.issuer !== issuer || disposition != AddressFactDisposition.ADDRESS_FACTS_ONLY) return failed(FailureCode.CHANGED, "Custody inspection issuer differs")
        val slot = synchronized(lock) { current?.takeIf { it.lease === inspection.lease } } ?: return failed(FailureCode.CHANGED, "Custody generation is stale")
        val actual = slot.engine?.inspectOwnerCustody(1000) ?: return failed(FailureCode.UNSUPPORTED, "No captured engine")
        if (actual is Outcome.Failed) return actual
        val report = (actual as Outcome.Success).value
        return synchronized(lock) {
            if (current !== slot || slot.closeFailed || slot.pending.isNotEmpty() || inspection.pendingAdmissions != 0 || !report.quiescent || !report.journalCloseConfirmed || report.unconfirmed.truncated || inspection.owner != report)
                return@synchronized failed(FailureCode.CHANGED, "Only exact full known-closed custody may be acknowledged")
            val receipt = JobCustodyDispositionReceipt(slot.lease.generation, java.util.Collections.unmodifiableList(report.unconfirmed.entries.toList()), java.util.Collections.unmodifiableList(slot.receipts.toList()), true)
            last = receipt; current = null; Outcome.Success(receipt)
        }
    }
}

internal fun <T> ownedApplicationList(values: Iterable<T>, max: Int): List<T> {
    val result = ArrayList<T>(); val iterator = values.iterator()
    while (iterator.hasNext()) { require(result.size < max); result += iterator.next() }
    return java.util.Collections.unmodifiableList(result)
}
internal fun ownedApplicationRequest(value: OperationRequest): OperationRequest {
    fun bind(value: DirectoryBinding?) = value?.copy(descendants = ownedApplicationList(value.descendants, 256))
    val v = value.freezeObservedPath()
    return when (v) {
        is OperationRequest.Copy -> v.copy(sources = ownedApplicationList(v.sources, 1000), expectedDestinationDirectory = bind(v.expectedDestinationDirectory))
        is OperationRequest.Move -> v.copy(sources = ownedApplicationList(v.sources, 1000), expectedDestinationDirectory = bind(v.expectedDestinationDirectory))
        is OperationRequest.Delete -> v.copy(consent = v.consent.copy(sources = ownedApplicationList(v.consent.sources, 1000), recursiveScope = v.consent.recursiveScope?.let { ownedApplicationList(it, 100_000) }))
        is OperationRequest.Checksum -> v.copy(sources = ownedApplicationList(v.sources, 1000))
        is OperationRequest.Create -> v.copy(expectedParent = bind(v.expectedParent))
        is OperationRequest.Rename -> v.copy(expectedParent = bind(v.expectedParent))
        is OperationRequest.CreateLink -> v.copy(expectedParent = bind(v.expectedParent))
        else -> v
    }
}
