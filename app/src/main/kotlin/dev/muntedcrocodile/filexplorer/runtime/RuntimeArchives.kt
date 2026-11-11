package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.Path
import java.util.UUID

enum class OwnedArchiveKind { SESSION, OUTPUT }
data class OwnedArchiveResource(val id: String, val kind: OwnedArchiveKind, val submissionHeld: Boolean, val cleanupId: ArchiveCleanupId? = null)

/** Explicit archive acquisitions only. Unknown retained cache is not adopted or deleted.
 * Live outputs are identified by opaque handles; user-content IO remains FileWorkspace. */
class RuntimeArchives internal constructor(
    private val files: FileWorkspace, root: Path, private val limits: ArchiveLimits,
    admissionFault: (String) -> Unit = {},
    private val policy: dev.muntedcrocodile.filexplorer.jobs.JobPolicy,
) {
    private val admissions = ArchiveAdmissions(root, admissionFault)
    private val service = ArchiveService(files, root, limits)
    private val creator = ArchiveCreator(files, root, limits)
    private val sessions = linkedMapOf<String, ArchiveSession>()
    private val outputs = linkedMapOf<String, PreparedArchiveOutput>()
    private val mutex = Mutex()
    private var closed = false
    private val observedJobs = mutableMapOf<String, JobId>()
    private val attempted = linkedMapOf<String, ArchiveAdmission>()
    private val protected = mutableSetOf<String>()
    val reconciliationRequired: Boolean get() = admissions.blocked
    val retentionPoisoned: Boolean get() = admissions.poisoned
    private fun available(newWork: Boolean = false) {
        if (closed) throw RuntimeUnavailable()
        if (newWork && admissions.blocked) throw ArchiveException(ArchiveCode.JOB_GUARANTEE_GAP)
    }
    private fun mutable() { available(); if (admissions.poisoned) throw RuntimeUnavailable() }
    private fun submissionHeld(id: String) = admissions.poisoned || id in protected || id in attempted || admissions.records.any { it.id == id }
    /** Registration transfers custody to the Application, before a cancellable handle delivery.
     * An enclosing withServices await may discard a returned ID too. Keep every live registration
     * discoverable until explicit release or owner shutdown, regardless of delivery outcome. */
    suspend fun ownedResources(): List<OwnedArchiveResource> = withContext(Dispatchers.IO) { mutex.withLock {
        available()
        sessions.keys.map { OwnedArchiveResource(it, OwnedArchiveKind.SESSION, false) } +
            outputs.map { (id, output) -> OwnedArchiveResource(id, OwnedArchiveKind.OUTPUT,
                submissionHeld(id), (output as? PrivateExtractionTree)?.cleanupId) }
    } }
    suspend fun releaseUnsubmitted(id: String): Outcome<Unit> = withContext(NonCancellable + Dispatchers.IO) { mutex.withLock {
        mutable()
        releaseUnsubmittedLocked(id)
    } }
    private fun releaseUnsubmittedLocked(id: String): Outcome<Unit> {
        if (submissionHeld(id))
            return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Submitted output retained; reconcile its actual job"))
        val output = outputs[id] ?: return Outcome.Failed(Failure(FailureCode.NOT_FOUND, "Owned unsubmitted output not found"))
        // A failed close keeps the concrete owner discoverable for explicit retry.
        output.close(); outputs.remove(id); return Outcome.Success(Unit)
    }
    /** These records remain readable even when admission persistence is poisoned. They describe
     * actual process-owned cleanup, never adoption authority for a reconstructed cache path. */
    suspend fun cleanupAttention(): List<RetainedArchiveCleanup> = withContext(Dispatchers.IO) { mutex.withLock {
        available(); java.util.Collections.unmodifiableList(service.retainedCleanupFailures().toList())
    } }
    suspend fun retryCleanup(id: ArchiveCleanupId): Outcome<Unit> = withContext(NonCancellable + Dispatchers.IO) { mutex.withLock {
        available()
        val live = outputs.entries.singleOrNull { (_, value) -> (value as? PrivateExtractionTree)?.cleanupId == id }
        // Do not expose a lower-level shortcut around the exact output's submission hold.
        if (admissions.poisoned || live?.let { submissionHeld(it.key) } == true ||
            (live == null && (admissions.records.isNotEmpty() || protected.isNotEmpty() || attempted.isNotEmpty())))
            return@withLock Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Archive cleanup retained; reconcile its actual submission"))
        if (service.retainedCleanupFailures().none { it.id == id })
            return@withLock Outcome.Failed(Failure(FailureCode.NOT_FOUND, "Owned archive cleanup not found"))
        if (live != null) releaseUnsubmittedLocked(live.key)
        else { service.retryCleanup(id); Outcome.Success(Unit) }
    } }
    private fun copyPassword(password: CharArray?): CharArray? {
        if (password != null && password.size > 128) throw ArchiveException(ArchiveCode.LIMIT)
        return password?.copyOf()
    }
    suspend fun retained(): List<ArchiveAdmission> = withContext(Dispatchers.IO) { mutex.withLock {
        available()
        val records = admissions.records.associateBy { it.id } +
            if (admissions.poisoned) attempted else emptyMap()
        records.values.map { persisted ->
            val record = if (admissions.poisoned) persisted.copy(
                phase = AdmissionPhase.UNKNOWN, job = observedJobs[persisted.id] ?: persisted.job,
            ) else persisted
            record.copy(request = record.request.copy(
                sources = record.request.sources.toList(),
                expectedDestinationDirectory = record.request.expectedDestinationDirectory?.let {
                    it.copy(descendants = it.descendants.toList())
                },
            ))
        }
    } }
    suspend fun open(container: Location, expected: ObjectEvidence?, format: ArchiveFormat, consent: ArchiveConsent, password: CharArray? = null): String {
        val ownedPassword = copyPassword(password)
        try { return withContext(Dispatchers.IO) { mutex.withLock {
            available(true); check(sessions.size + outputs.size < 32)
            val acquired = service.open(container, expected, format, consent, ownedPassword)
            val id = UUID.randomUUID().toString(); sessions[id] = acquired; id
        } } } finally { ownedPassword?.fill('\u0000') }
    }
    /** Explicit separate child acquisition: materialization charges the unchanged parent ledger;
     * the child owns another bounded ledger/snapshot. Registration survives cancelled delivery. */
    suspend fun openNested(parentId: String, member: ArchiveMember, format: ArchiveFormat,
        consent: ArchiveConsent, password: CharArray? = null): String {
        val ownedPassword = copyPassword(password)
        var child: ArchiveSession? = null
        var registered = false
        try {
            return withContext(Dispatchers.IO) { mutex.withLock {
                available(true); check(sessions.size + outputs.size < 32)
                val parent = sessions[parentId] ?: throw RuntimeUnavailable()
                try {
                    child = parent.openNested(member, format, consent, ownedPassword)
                    val id = UUID.randomUUID().toString()
                    sessions[id] = child!!; registered = true; id
                } catch (primary: Throwable) {
                    if (!registered) withContext(NonCancellable + Dispatchers.IO) {
                        try { child?.close(); child = null } catch (_: Throwable) {
                            // Keep the concrete failed owner inspectable, never adopt a pathname.
                            sessions[UUID.randomUUID().toString()] = child!!; registered = true
                            primary.addSuppressed(ArchiveException(ArchiveCode.ATTENTION))
                        }
                    }
                    throw primary
                }
            } }
        } finally { ownedPassword?.fill('\u0000') }
    }
    internal suspend fun <T> withSession(id: String, action: suspend ArchiveSession.() -> T): T = withContext(Dispatchers.IO) { mutex.withLock {
        available(); val session = sessions[id] ?: throw RuntimeUnavailable(); action(session)
    } }
    suspend fun members(id: String): List<ArchiveMember> = withSession(id) {
        val result = ArrayList<ArchiveMember>(); list { result += it }; result
    }
    suspend fun <T> withView(id: String, action: suspend (FileWorkspace) -> T): T = withSession(id) { action(workspace()) }
    suspend fun materialize(id: String, member: ArchiveMember): String = withContext(Dispatchers.IO) { mutex.withLock {
        available(true); check(sessions.size + outputs.size < 32)
        val output = (sessions[id] ?: throw RuntimeUnavailable()).materialize(member)
        val handle = UUID.randomUUID().toString(); outputs[handle] = output; handle
    } }
    suspend fun selectForExtraction(id: String, locations: List<Location.Archive>): ArchiveSelection {
        val ownedLocations = locations.take(limits.entries + 1)
        return withSession(id) { selectForExtraction(ownedLocations) }
    }
    suspend fun extract(id: String, selection: ArchiveSelection, outputName: String, options: ExtractionOptions = ExtractionOptions(), consent: ArchiveConsent): String {
        val ownedOptions = options.copy()
        return withContext(Dispatchers.IO) { mutex.withLock {
            available(true); check(sessions.size + outputs.size < 32)
            val output = (sessions[id] ?: throw RuntimeUnavailable()).extract(selection, outputName, ownedOptions, consent)
            val handle = UUID.randomUUID().toString(); outputs[handle] = output; handle
        } }
    }
    suspend fun extractAll(id: String, outputName: String, options: ExtractionOptions = ExtractionOptions(), consent: ArchiveConsent): String {
        val ownedOptions = options.copy()
        return withContext(Dispatchers.IO) { mutex.withLock {
            available(true); check(sessions.size + outputs.size < 32)
            val output = (sessions[id] ?: throw RuntimeUnavailable()).extractAll(outputName, ownedOptions, consent)
            val handle = UUID.randomUUID().toString(); outputs[handle] = output; handle
        } }
    }
    suspend fun extractionReport(id: String): ExtractionReport = withContext(Dispatchers.IO) { mutex.withLock {
        available()
        val output = outputs[id] ?: throw RuntimeUnavailable()
        (output as? PrivateExtractionTree)?.report ?: throw ArchiveException(ArchiveCode.UNSUPPORTED)
    } }
    suspend fun closeSession(id: String) = withContext(Dispatchers.IO) { mutex.withLock { available(); sessions[id]?.let { it.close(); sessions.remove(id) }; Unit } }
    suspend fun create(inputs: List<CreationSource>, format: ArchiveFormat, outputName: String, consent: ArchiveConsent, password: CharArray? = null): String {
        val ownedInputs = inputs.take(limits.entries + 1)
        val ownedPassword = copyPassword(password)
        try { return withContext(Dispatchers.IO) { mutex.withLock {
            available(true); check(sessions.size + outputs.size < 32)
            val output = creator.create(ownedInputs, format, outputName, consent, ownedPassword)
            val id = UUID.randomUUID().toString(); outputs[id] = output; id
        } } } finally { ownedPassword?.fill('\u0000') }
    }
    /** Exact request is committed before external admission. Never promise an actual job ID before
     * submit returns it. This method never auto-selects CHECKED or weakens a save guarantee. */
    suspend fun submitCopy(id: String, destination: Location, binding: DirectoryBinding): Outcome<JobId> {
        val ownedBinding = binding.copy(descendants = binding.descendants.toList())
        return withContext(Dispatchers.IO) { mutex.withLock {
        mutable()
        if (admissions.records.any { it.id == id }) return@withLock Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Output already has an admission; reconcile rather than resubmit"))
        val output = outputs[id] ?: return@withLock Outcome.Failed(Failure(FailureCode.NOT_FOUND, "Owned archive output not found"))
        val request = output.prepareCopy(destination, ownedBinding)
        val record = ArchiveAdmission(id, request, AdmissionPhase.SUBMITTING, attemptPolicy = policy.mutationGuarantee)
        protected += id; attempted[id] = record
        withContext(NonCancellable) { admissions.commit(admissions.records + record) }
        try {
            when (val result = files.submit(request)) {
                is Outcome.Success -> {
                    observedJobs[id] = result.value
                    withContext(NonCancellable) { update(record.copy(phase = AdmissionPhase.TRACKING, job = result.value)) }
                    result
                }
                is Outcome.Failed -> { withContext(NonCancellable) { update(record.copy(phase = AdmissionPhase.UNKNOWN)) }; result }
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable) { if (!admissions.poisoned) runCatching { update(record.copy(phase = AdmissionPhase.UNKNOWN)) } }
            throw failure
        }
    } }
    }
    private fun update(record: ArchiveAdmission) = admissions.commit(admissions.records.filter { it.id != record.id } + record)
    /** Match actual durable queue facts. Zero/multiple matches stay UNKNOWN, without replay or cleanup. */
    suspend fun reconcile(id: String): Outcome<ArchiveAdmission> = withContext(Dispatchers.IO) { mutex.withLock { mutable(); reconcileLocked(id) } }
    private suspend fun reconcileLocked(id: String): Outcome<ArchiveAdmission> {
        val record = admissions.records.find { it.id == id } ?: return Outcome.Failed(Failure(FailureCode.NOT_FOUND, "Admission not found"))
        if (record.phase == AdmissionPhase.RELEASING) return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Interrupted cache release requires separate reconciliation; cleanup not replayed"))
        val jobs = when (val result = files.jobs()) { is Outcome.Success -> result.value; is Outcome.Failed -> return result }
        val matches = jobs.filter { it.request == record.request && (record.job == null || it.id == record.job) }
        val next = if (matches.size == 1) record.copy(phase = AdmissionPhase.TRACKING, job = matches.single().id) else record.copy(phase = AdmissionPhase.UNKNOWN)
        withContext(NonCancellable) { update(next) }
        return Outcome.Success(next)
    }
    /** Explicit release only for a live owned output and exact completed job, never reconstructed
     * pathname adoption. Interrupted release itself requires attention and is not replayed. */
    suspend fun releaseCompleted(id: String): Outcome<Unit> = withContext(Dispatchers.IO) { mutex.withLock {
        mutable()
        val live = outputs[id] ?: return@withLock Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Retained cache needs explicit separate reconstruction/cleanup"))
        val record = when (val result = reconcileLocked(id)) { is Outcome.Success -> result.value; is Outcome.Failed -> return@withLock result }
        val jobs = when (val result = files.jobs()) { is Outcome.Success -> result.value; is Outcome.Failed -> return@withLock result }
        val job = jobs.singleOrNull { it.id == record.job && it.request == record.request }
        if (job?.state != JobState.COMPLETED || job.items.any { it.state != ItemState.COMPLETED })
            return@withLock Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Archive copy has not completed; output retained"))
        withContext(NonCancellable) {
            update(record.copy(phase = AdmissionPhase.RELEASING)); live.close(); outputs.remove(id)
            admissions.commit(admissions.records.filter { it.id != id }); protected.remove(id); attempted.remove(id); observedJobs.remove(id)
        }
        Outcome.Success(Unit)
    } }
    /** Engine must already be quiesced. Prepared/submitted/uncertain inputs remain on disk with
     * durable evidence, block new work after reopen, and are never silently adopted or removed. */
    internal suspend fun shutdown() = withContext(NonCancellable + Dispatchers.IO) { mutex.withLock {
        if (closed) return@withLock
        closed = true
        var failed = false
        for (session in sessions.values) try { session.close() } catch (_: Throwable) { failed = true }
        sessions.clear()
        for ((id, output) in outputs) if (!admissions.poisoned && id !in protected && admissions.records.none { it.id == id }) try { output.close() } catch (_: Throwable) { failed = true }
        outputs.clear(); admissions.close()
        if (failed) throw RuntimeUnavailable()
    } }
}
