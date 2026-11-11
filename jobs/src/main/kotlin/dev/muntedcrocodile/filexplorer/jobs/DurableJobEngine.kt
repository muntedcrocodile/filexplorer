package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.io.IOException

/** Opting into CHECKED accepts the documented check-to-syscall race. This choice is persisted
 * at submit and is never changed on reconstruction. It does not supply missing backend evidence. */
data class JobPolicy(val mutationGuarantee: MutationGuarantee = MutationGuarantee.CONDITIONAL)

/** Single-owner serial queue. Use open/shutdown from an IO context; FileWorkspace dispatches
 * port calls. User-content IO ONLY uses StorageBackend. No Android background-service promises. */
class DurableJobEngine private constructor(
    private val registry: BackendRegistry, private val journal: JobJournal, private val policy: JobPolicy,
    initial: List<WorkJob>,
) : JobControlPort {
    private val mutex = Mutex()
    private val records = initial.associateByTo(linkedMapOf()) { it.id }
    private val snapshots = MutableStateFlow(records.mapValues { it.value.snapshot() })
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val active = MutableStateFlow<JobId?>(null)
    private val closing = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var unusable = false
    private val worker = scope.launch {
        try {
            for (signal in wake) {
                while (true) {
                    val job = mutex.withLock {
                        records.values.firstOrNull { it.state == JobState.QUEUED || it.state == JobState.CANCELLING }?.also {
                            if (it.state == JobState.QUEUED) it.state = JobState.RUNNING
                            active.value = it.id
                            commit()
                        }
                    } ?: break
                    try { execute(job) } finally { active.value = null }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { unusable = true; active.value = null } // no further side effects after a journal/worker fault
    }
    companion object {
        suspend fun open(registry: BackendRegistry, journal: JobJournal, policy: JobPolicy = JobPolicy()): DurableJobEngine {
            var opened: DurableJobEngine? = null
            var journalClosed = false
            try { return withContext(Dispatchers.IO) { try {
                val records = journal.load()?.let(JournalCodec::decode) ?: emptyList()
                for (job in records) {
                    var uncertain = false
                    for (item in job.items) {
                        if (item.snapshot.state in settledItems) continue
                        if (item.intent != null || item.snapshot.checkpoint?.phase in setOf(TransferPhase.PUBLISHING, TransferPhase.DELETING_SOURCE)) {
                            uncertain = true
                            item.snapshot = item.snapshot.copy(state = ItemState.NEEDS_ATTENTION,
                                failures = item.snapshot.failures + Failure(FailureCode.AMBIGUOUS_OUTCOME, "Interrupted side effect requires reconciliation", item.snapshot.source))
                        } else if (job.state !in setOf(JobState.PAUSED, JobState.CANCELLED, JobState.NEEDS_ATTENTION)) {
                            item.snapshot = item.snapshot.copy(state = ItemState.PENDING)
                        }
                    }
                    if (uncertain) job.state = JobState.NEEDS_ATTENTION
                    else if (job.state == JobState.RUNNING) job.state = JobState.QUEUED
                    else if (job.state == JobState.CANCELLING) {
                        job.state = JobState.CANCELLED
                        job.items.filter { it.snapshot.state !in settledItems }.forEach { it.snapshot = it.snapshot.copy(state = ItemState.CANCELLED) }
                    }
                }
                journal.save(JournalCodec.encode(records))
                DurableJobEngine(registry, journal, policy, records).also { opened = it; it.wake.trySend(Unit) }
            } catch (e: Exception) { journalClosed = true; journal.close(); throw e } } }
            catch (e: CancellationException) {
                // Cancellation can win dispatch of an already-opened owner back to its caller.
                withContext(NonCancellable + Dispatchers.IO) {
                    if (opened != null) opened!!.shutdown() else if (!journalClosed) journal.close()
                }
                throw e
            }
        }
        private val settledItems = setOf(ItemState.COMPLETED, ItemState.SKIPPED, ItemState.CANCELLED, ItemState.FAILED)
        private val terminalJobs = setOf(JobState.COMPLETED, JobState.PARTIALLY_COMPLETED, JobState.FAILED, JobState.CANCELLED)
    }
    private fun commit() {
        requireUsable()
        try { journal.save(JournalCodec.encode(records.values.toList())) }
        catch (e: Exception) { unusable = true; throw JournalFault(e) }
        snapshots.value = records.mapValues { it.value.snapshot() }
    }
    private class JournalFault(cause: Throwable) : IOException("Job persistence failed", cause)
    private fun requireUsable() {
        if (unusable) throw JournalFault(IOException("Job owner is closed or persistence failed; reopen journal"))
    }
    private class Rejected(val failure: Failure) : Exception()
    private class Stop : Exception()
    private fun reject(code: FailureCode, message: String, location: Location? = null): Nothing = throw Rejected(Failure(code, message, location))
    private fun <T> Outcome<T>.value(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> throw Rejected(failure) }
    private fun backend(location: Location) = registry.resolve(location).value()
    private fun strong(actual: ObjectEvidence, expected: ObjectEvidence, location: Location) {
        if (actual.objectToken == null || actual.revisionToken == null || expected.objectToken == null || expected.revisionToken == null)
            reject(FailureCode.UNSUPPORTED, "Stable identity and observed revision are required", location)
        if (actual.objectToken != expected.objectToken || actual.revisionToken != expected.revisionToken)
            reject(FailureCode.CHANGED, "Object identity or revision changed", location)
    }
    private suspend fun inspect(source: SourceObject): DirectoryEntry = backend(source.location).inspect(source.location).value().also {
        strong(it.evidence, source.expected, source.location)
    }
    private suspend fun <T> port(action: suspend () -> T): Outcome<T> = try {
        if (unusable) reject(FailureCode.IO, "Job engine is closed or persistence failed; reopen journal")
        Outcome.Success(action())
    } catch (e: Rejected) { Outcome.Failed(e.failure) }
      catch (e: IOException) { Outcome.Failed(Failure(FailureCode.IO, "Job journal unavailable")) }

    override suspend fun submit(request: OperationRequest): Outcome<JobId> = port {
        val requestedBinding = when (request) {
            is OperationRequest.Copy -> request.expectedDestinationDirectory
            is OperationRequest.Move -> request.expectedDestinationDirectory
            is OperationRequest.Create -> request.expectedParent
            is OperationRequest.CreateLink -> request.expectedParent
            is OperationRequest.Rename -> request.expectedParent
            else -> null
        }
        if (requestedBinding != null) reject(FailureCode.UNSUPPORTED, "Bound-directory job executor is not installed yet")
        var editorInput: ObservedObject? = null
        val sources = when (request) {
            is OperationRequest.Copy -> request.sources
            is OperationRequest.Move -> request.sources
            is OperationRequest.Checksum -> request.sources.also { if (it.isEmpty()) reject(FailureCode.INVALID_INPUT, "Checksum sources required") }
            is OperationRequest.Delete -> request.consent.sources.also {
                if (it.isEmpty()) reject(FailureCode.INVALID_INPUT, "Deletion consent must identify at least one object")
                if (request.consent.confirmedAt.isAfter(Instant.now())) reject(FailureCode.INVALID_INPUT, "Deletion consent is dated in the future")
            }
            is OperationRequest.Rename -> listOf(request.source)
            is OperationRequest.SetMode -> listOf(request.source)
            is OperationRequest.SetOwner -> listOf(request.source).also {
                if (request.owner == null && request.group == null) reject(FailureCode.INVALID_INPUT, "Owner or group is required")
                principalId(request.owner); principalId(request.group)
            }
            is OperationRequest.CreateLink -> when (val target = request.target) {
                is LinkTarget.Hard -> listOf(target.source)
                is LinkTarget.Symbolic -> emptyList()
            }
            is OperationRequest.Create -> emptyList()
            is OperationRequest.ReplaceContent -> {
                if (request.requireAtomic) reject(FailureCode.UNSUPPORTED, "Guaranteed atomic editor replacement is not implemented; original retained", request.source.location)
                if (request.stagedContent == request.source.location) reject(FailureCode.INVALID_INPUT, "Editor input must be separate from the original", request.source.location)
                // Input is read-only, never claimed as engine-owned or deleted. Capture BEFORE queue acceptance.
                val input = backend(request.stagedContent).inspect(request.stagedContent).value()
                strong(input.evidence, input.evidence, input.location)
                if (input.metadata.type.valueOrNull() != EntryType.REGULAR_FILE)
                    reject(FailureCode.UNSUPPORTED, "Editor input must be a strongly identified regular file", input.location)
                editorInput = ObservedObject(input.location, input.evidence)
                listOf(request.source)
            }
        }.toList()
        if (sources.size > 10_000) reject(FailureCode.INVALID_INPUT, "Too many items for bounded journal")
        if (sources.map { it.location }.distinct().size != sources.size) reject(FailureCode.INVALID_INPUT, "Duplicate source locations")
        val ownedRequest = when (request) {
            is OperationRequest.Copy -> request.copy(sources = sources)
            is OperationRequest.Move -> request.copy(sources = sources)
            is OperationRequest.Checksum -> request.copy(sources = sources)
            is OperationRequest.Delete -> request.copy(consent = request.consent.copy(sources = sources))
            else -> request
        }
        val id = JobId(UUID.randomUUID().toString())
        val items = (if (sources.isEmpty()) listOf<SourceObject?>(null) else sources).map {
            WorkItem(ItemSnapshot(ItemId(UUID.randomUUID().toString()), it?.location, null, ItemState.PENDING, 0,
                editorInput?.evidence?.sizeBytes?.valueOrNull() ?: it?.expected?.sizeBytes?.valueOrNull(), null, emptyList(), emptyList()), editorInput = editorInput)
        }.toMutableList()
        mutex.withLock {
            if (records.size >= 1000) reject(FailureCode.INVALID_INPUT, "Job history limit reached")
            records[id] = WorkJob(id, ownedRequest, policy.mutationGuarantee, JobState.QUEUED, items)
            commit()
        }
        wake.trySend(Unit); id
    }
    override suspend fun jobs(): Outcome<List<JobSnapshot>> = port { mutex.withLock { records.values.map { it.snapshot() } } }
    override suspend fun observe(id: JobId, emit: suspend (JobSnapshot) -> Unit): Outcome<Unit> = port {
        if (snapshots.value[id] == null) reject(FailureCode.NOT_FOUND, "Unknown job")
        snapshots.map { it.getValue(id) }.distinctUntilChanged().first { emit(it); it.state in terminalJobs }
        Unit
    }
    override suspend fun control(id: JobId, control: JobControl): Outcome<Unit> = port {
        mutex.withLock {
            val job = records[id] ?: reject(FailureCode.NOT_FOUND, "Unknown job")
            if (job.state in terminalJobs) reject(FailureCode.INVALID_INPUT, "Job is terminal")
            when (control) {
                JobControl.Pause -> {
                    if (job.state !in setOf(JobState.QUEUED, JobState.RUNNING)) reject(FailureCode.INVALID_INPUT, "Job cannot pause")
                    job.state = JobState.PAUSED
                    job.items.filter { it.snapshot.state == ItemState.RUNNING }.forEach { it.snapshot = it.snapshot.copy(state = ItemState.PAUSED) }
                }
                JobControl.Resume -> {
                    if (job.state != JobState.PAUSED) reject(FailureCode.INVALID_INPUT, "Only paused work can resume; uncertainty needs reconciliation")
                    job.state = JobState.QUEUED
                }
                JobControl.Cancel -> {
                    job.state = JobState.CANCELLING
                    // Worker acknowledges at a safe checkpoint; completed items remain completed.
                }
                is JobControl.Resolve -> {
                    val conflict = job.conflicts.singleOrNull { it.id == control.conflict } ?: reject(FailureCode.CHANGED, "Conflict is stale")
                    val item = job.items.single { it.snapshot.source == conflict.source.location && it.snapshot.state == ItemState.NEEDS_ATTENTION }
                    when (val resolution = control.resolution) {
                        ConflictResolution.Replace -> { item.replacement = conflict.destination; item.snapshot = item.snapshot.copy(state = ItemState.PENDING) }
                        ConflictResolution.Skip -> item.snapshot = item.snapshot.copy(state = ItemState.SKIPPED)
                        is ConflictResolution.KeepBoth -> {
                            if (resolution.newRawName.isEmpty() || resolution.newRawName in setOf(".", "..") || '\u0000' in resolution.newRawName)
                                reject(FailureCode.INVALID_INPUT, "Invalid new name")
                            item.name = resolution.newRawName; item.replacement = null; item.snapshot = item.snapshot.copy(state = ItemState.PENDING)
                        }
                    }
                    job.conflicts.remove(conflict); job.state = JobState.QUEUED
                }
            }
            commit()
        }
        wake.trySend(Unit)
        if (control == JobControl.Pause || control == JobControl.Cancel) active.first { it != id }
        Unit
    }
    /** Quiesces this owner before releasing its journal lock. An interrupted mutation remains intent-marked. */
    suspend fun shutdown() = withContext(NonCancellable + Dispatchers.IO) {
        if (!closing.compareAndSet(false, true)) return@withContext
        unusable = true
        worker.cancelAndJoin(); active.value = null; scope.cancel(); journal.close()
    }
    private suspend fun running(job: WorkJob) {
        currentCoroutineContext().ensureActive()
        mutex.withLock { requireUsable(); if (job.state != JobState.RUNNING) throw Stop() }
    }
    private suspend fun change(action: () -> Unit) = mutex.withLock { requireUsable(); action(); commit() }
    private suspend fun phase(job: WorkJob, item: WorkItem, phase: TransferPhase, intent: String? = null) {
        change {
            if (phase != TransferPhase.FINISHED && job.state != JobState.RUNNING) throw Stop()
            val cp = item.snapshot.checkpoint!!
            val now = Instant.now()
            val history = cp.journal.map { if (it.completedAt == null) it.copy(completedAt = now) else it } +
                PhaseRecord(phase, now, if (phase == TransferPhase.FINISHED) now else null)
            item.snapshot = item.snapshot.copy(checkpoint = cp.copy(phase = phase, journal = history))
            item.intent = intent
        }
    }
    private suspend fun execute(job: WorkJob) {
        for ((index, item) in job.items.withIndex()) {
            try {
                running(job)
                if (item.snapshot.state in settledItems) continue
                change { item.snapshot = item.snapshot.copy(state = ItemState.RUNNING) }
                when (val request = job.request) {
                    is OperationRequest.Create -> create(job, item, request)
                    is OperationRequest.Checksum -> checksum(job, item, request.sources[index], request.algorithm)
                    is OperationRequest.Copy -> transfer(job, item, request.sources[index], request.destinationDirectory, request.options, false)
                    is OperationRequest.Move -> transfer(job, item, request.sources[index], request.destinationDirectory, request.options, true)
                    is OperationRequest.Delete -> delete(job, item, request.consent.sources[index])
                    is OperationRequest.Rename -> rename(job, item, request)
                    is OperationRequest.SetMode -> setMode(job, item, request)
                    is OperationRequest.SetOwner -> setOwner(job, item, request)
                    is OperationRequest.CreateLink -> createLink(job, item, request)
                    is OperationRequest.ReplaceContent -> replaceContent(job, item, request)
                }
            } catch (e: Stop) { break }
              catch (e: JournalFault) { throw e }
              catch (e: CancellationException) { throw e }
              catch (e: Exception) {
                val failure = if (e is Rejected) e.failure else Failure(FailureCode.IO, "Job IO failed", item.snapshot.source)
                change { item.snapshot = item.snapshot.copy(state = ItemState.NEEDS_ATTENTION, failures = item.snapshot.failures + failure) }
            }
        }
        change {
            when (job.state) {
                JobState.CANCELLING -> {
                    job.items.filter { it.snapshot.state !in settledItems && it.snapshot.state != ItemState.NEEDS_ATTENTION }.forEach {
                        it.snapshot = it.snapshot.copy(state = if (it.intent == null) ItemState.CANCELLED else ItemState.NEEDS_ATTENTION)
                    }
                    job.state = if (job.items.any { it.snapshot.state == ItemState.NEEDS_ATTENTION }) JobState.NEEDS_ATTENTION else JobState.CANCELLED
                }
                JobState.RUNNING -> job.state = when {
                    job.items.any { it.snapshot.state == ItemState.NEEDS_ATTENTION } -> JobState.NEEDS_ATTENTION
                    job.items.all { it.snapshot.state == ItemState.COMPLETED || it.snapshot.state == ItemState.SKIPPED } -> JobState.COMPLETED
                    else -> JobState.PARTIALLY_COMPLETED
                }
                else -> Unit
            }
        }
    }
    private suspend fun create(job: WorkJob, item: WorkItem, request: OperationRequest.Create) {
        val existing = named(request.parent, request.rawName)
        if (existing != null) reject(FailureCode.CONFLICT, "Create destination already exists", existing.location)
        running(job); change { item.intent = "CREATE" }
        val entry = backend(request.parent).create(request.parent, request.rawName, request.kind).value()
        change { item.intent = null; item.snapshot = item.snapshot.copy(destination = entry.location, state = ItemState.COMPLETED) }
    }
    /** Persist the exact direct-operation request and intent under the same owner guard as
     * transfer phases. A lost reply remains unresolved on reopen, never guessed/replayed. */
    private suspend fun beginDirect(job: WorkJob, item: WorkItem, intent: String) = change {
        if (job.state != JobState.RUNNING) throw Stop()
        item.intent = intent
    }
    private suspend fun finishDirect(item: WorkItem, result: DirectoryEntry? = null,
        durability: PublicationDurability = PublicationDurability.NOT_CONFIRMED) = change {
        item.result = result?.let { ObservedObject(it.location, it.evidence) }
        item.durability = durability
        item.intent = null
        item.snapshot = item.snapshot.copy(destination = result?.location, state = ItemState.COMPLETED)
    }
    private fun sameIdentity(actual: DirectoryEntry, expected: SourceObject) {
        if (expected.expected.objectToken == null || actual.evidence.objectToken != expected.expected.objectToken)
            reject(FailureCode.AMBIGUOUS_OUTCOME, "Mutation returned a different object identity", actual.location)
    }
    private suspend fun delete(job: WorkJob, item: WorkItem, source: SourceObject) {
        val entry = inspect(source) // exact evidence copied from the persisted permanent-deletion consent
        when (entry.metadata.type.valueOrNull()) {
            EntryType.REGULAR_FILE, EntryType.SYMBOLIC_LINK -> Unit
            EntryType.DIRECTORY -> {
                var nonempty = false
                backend(source.location).list(source.location) { if (it is ListingEvent.Entries && it.entries.isNotEmpty()) nonempty = true }.value()
                if (nonempty) reject(FailureCode.UNSUPPORTED, "Recursive deletion is not implemented; directory retained", source.location)
            }
            else -> reject(FailureCode.UNSUPPORTED, "Deletion requires a known regular file, link or empty directory", source.location)
        }
        beginDirect(job, item, "DELETE")
        val receipt = backend(source.location).delete(source, job.guarantee).value()
        if (receipt.guarantee != job.guarantee || receipt.observed != null)
            reject(FailureCode.AMBIGUOUS_OUTCOME, "Deletion returned an unexpected receipt", source.location)
        finishDirect(item)
    }
    private suspend fun rename(job: WorkJob, item: WorkItem, request: OperationRequest.Rename) {
        inspect(request.source) // lstat-style evidence; do not read/follow the source link
        val parent = when (val navigation = backend(request.source.location).parent(request.source.location).value()) {
            is ParentNavigation.Available -> navigation.location
            is ParentNavigation.Boundary -> reject(FailureCode.UNSUPPORTED, "Cannot rename a navigation boundary", request.source.location)
        }
        if (item.name == null) change { item.name = request.newRawName }
        destination(job, item, request.source, parent)
        beginDirect(job, item, "RENAME")
        val expected = item.replacement?.let { DestinationExpectation.Existing(it.evidence) } ?: DestinationExpectation.Absent
        val receipt = backend(request.source.location).rename(request.source, parent, item.name!!, expected, job.guarantee).value()
        val result = receipt.observed ?: reject(FailureCode.AMBIGUOUS_OUTCOME, "Rename returned no observed destination", request.source.location)
        if (receipt.guarantee != job.guarantee) reject(FailureCode.AMBIGUOUS_OUTCOME, "Rename changed the requested guarantee", result.location)
        sameIdentity(result, request.source)
        finishDirect(item, result, receipt.durability)
    }
    private fun principalId(principal: Principal?): Int? = principal?.let {
        val id = it.numericId ?: reject(FailureCode.UNSUPPORTED, "A principal name is not a numeric ownership authorization")
        if (id !in 0..Int.MAX_VALUE.toLong()) reject(FailureCode.UNSUPPORTED, "Backend owner/group ID is outside the supported range")
        id.toInt()
    }
    private suspend fun metadataSource(job: WorkJob, source: SourceObject, capability: Capability): DirectoryEntry {
        if (job.guarantee != MutationGuarantee.CHECKED)
            reject(FailureCode.UNSUPPORTED, "Metadata SPI cannot conditionally compare a revision; explicit CHECKED policy required", source.location)
        return inspect(source).also {
            if (it.metadata.type.valueOrNull() !in setOf(EntryType.REGULAR_FILE, EntryType.DIRECTORY))
                reject(FailureCode.UNSUPPORTED, "Metadata actions do not follow or modify symbolic links", source.location)
            if (it.metadata.mode is Metadata.Synthetic || backend(source.location).capabilities(source.location).value()[capability] is CapabilitySupport.Unavailable)
                reject(FailureCode.UNSUPPORTED, "Storage does not authorize this POSIX metadata action", source.location)
        }
    }
    private suspend fun setMode(job: WorkJob, item: WorkItem, request: OperationRequest.SetMode) {
        metadataSource(job, request.source, Capability.CHMOD)
        beginDirect(job, item, "SET_MODE")
        val result = backend(request.source.location).setMode(request.source, request.mode).value()
        sameIdentity(result, request.source)
        if (result.metadata.mode !is Metadata.Reported || result.metadata.mode.valueOrNull() != request.mode)
            reject(FailureCode.AMBIGUOUS_OUTCOME, "Requested mode was not confirmed by storage", result.location)
        finishDirect(item, result)
    }
    private suspend fun setOwner(job: WorkJob, item: WorkItem, request: OperationRequest.SetOwner) {
        metadataSource(job, request.source, Capability.CHOWN)
        val uid = principalId(request.owner); val gid = principalId(request.group)
        beginDirect(job, item, "SET_OWNER")
        val result = backend(request.source.location).setOwner(request.source, uid, gid).value()
        sameIdentity(result, request.source)
        if ((uid != null && (result.metadata.owner !is Metadata.Reported || result.metadata.owner.valueOrNull()?.numericId != uid.toLong())) ||
            (gid != null && (result.metadata.group !is Metadata.Reported || result.metadata.group.valueOrNull()?.numericId != gid.toLong())))
            reject(FailureCode.AMBIGUOUS_OUTCOME, "Requested numeric ownership was not confirmed by storage", result.location)
        finishDirect(item, result)
    }
    private suspend fun createLink(job: WorkJob, item: WorkItem, request: OperationRequest.CreateLink) {
        if (named(request.parent, request.rawName) != null) reject(FailureCode.CONFLICT, "Link destination exists; no implicit replacement", request.parent)
        when (val target = request.target) {
            is LinkTarget.Symbolic -> Unit // raw text, never interpreted as an operation address
            is LinkTarget.Hard -> {
                val source = inspect(target.source)
                if (source.metadata.type.valueOrNull() !in setOf(EntryType.REGULAR_FILE, EntryType.SYMBOLIC_LINK))
                    reject(FailureCode.UNSUPPORTED, "Hard links require a regular file or link object", target.source.location)
            }
        }
        beginDirect(job, item, "CREATE_LINK")
        val result = backend(request.parent).createLink(request.parent, request.rawName, request.target, job.guarantee).value()
        when (val target = request.target) {
            is LinkTarget.Hard -> sameIdentity(result, target.source)
            is LinkTarget.Symbolic -> if (result.metadata.type.valueOrNull() != EntryType.SYMBOLIC_LINK ||
                result.metadata.symlinkTarget.valueOrNull() != target.rawTarget)
                reject(FailureCode.AMBIGUOUS_OUTCOME, "Created symbolic-link text/type was not confirmed", result.location)
        }
        finishDirect(item, result)
    }
    private suspend fun replaceContent(job: WorkJob, item: WorkItem, request: OperationRequest.ReplaceContent) {
        if (request.requireAtomic) reject(FailureCode.UNSUPPORTED, "Guaranteed atomic editor replacement is not implemented", request.source.location)
        val original = inspect(request.source)
        if (original.metadata.type.valueOrNull() != EntryType.REGULAR_FILE)
            reject(FailureCode.UNSUPPORTED, "Editor replacement does not follow links or replace directories", request.source.location)
        val input = item.editorInput ?: reject(FailureCode.AMBIGUOUS_OUTCOME, "Editor input evidence was not captured", request.stagedContent)
        val parent = when (val navigation = backend(original.location).parent(original.location).value()) {
            is ParentNavigation.Available -> navigation.location
            is ParentNavigation.Boundary -> reject(FailureCode.UNSUPPORTED, "Editor destination has no accessible parent", original.location)
        }
        change { item.name = original.rawName; item.replacement = ObservedObject(original.location, request.source.expected) }
        // Original expected evidence is explicit replacement consent, never a blind overwrite.
        // Hash both stage and final bytes; editor input remains untouched, including after failure.
        transfer(job, item, SourceObject(input.location, input.evidence), parent,
            TransferOptions(CopyVerification.SHA256_READ_BACK, preserveModificationTime = false, preservePosixMode = true),
            move = false, metadataSource = original, verifyFinal = true)
    }
    private fun hash(algorithm: ChecksumAlgorithm = ChecksumAlgorithm.SHA256) = MessageDigest.getInstance(if (algorithm == ChecksumAlgorithm.SHA256) "SHA-256" else "SHA-512")
    private fun digest(hash: MessageDigest, algorithm: ChecksumAlgorithm = ChecksumAlgorithm.SHA256) = Digest(algorithm, hash.digest().joinToString("") { "%02x".format(it) })
    private fun prefix(hash: MessageDigest) = digest(hash.clone() as MessageDigest)
    private suspend fun checksum(job: WorkJob, item: WorkItem, source: SourceObject, algorithm: ChecksumAlgorithm) {
        val entry = inspect(source)
        if (entry.metadata.type.valueOrNull() != EntryType.REGULAR_FILE) reject(FailureCode.UNSUPPORTED, "Checksum requires a regular file", source.location)
        val hash = hash(algorithm); var count = 0L
        backend(source.location).openRead(source.location, source.expected, 0).value().use { reader ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                running(job); val n = reader.read(buffer); if (n < 0) break
                if (n == 0) reject(FailureCode.IO, "Reader made no progress")
                hash.update(buffer, 0, n); count = Math.addExact(count, n.toLong())
                change { item.snapshot = item.snapshot.copy(completedBytes = count) }
            }
        }
        inspect(source)
        if (entry.metadata.sizeBytes.valueOrNull()?.let { it != count } == true)
            reject(FailureCode.CHANGED, "Checksum source byte count differs", source.location)
        change { item.snapshot = item.snapshot.copy(state = ItemState.COMPLETED, checksum = digest(hash, algorithm)) }
    }
    private suspend fun named(parent: Location, name: String): DirectoryEntry? {
        val matches = mutableListOf<DirectoryEntry>()
        backend(parent).list(parent) { if (it is ListingEvent.Entries) matches += it.entries.filter { entry -> entry.rawName == name } }.value()
        if (matches.size > 1) reject(FailureCode.CONFLICT, "Multiple provider entries share destination name", parent)
        return matches.singleOrNull()
    }
    private suspend fun destination(job: WorkJob, item: WorkItem, source: SourceObject, parent: Location) {
        val existing = named(parent, item.name!!)
        if (existing?.location == source.location) reject(FailureCode.INVALID_INPUT, "Source and destination are the same location", source.location)
        val approved = item.replacement
        if (approved != null) {
            if (existing == null || existing.location != approved.location) reject(FailureCode.CHANGED, "Approved destination changed", parent)
            strong(existing.evidence, approved.evidence, existing.location)
        } else if (existing != null) {
            change {
                job.conflicts += JobConflict(ConflictId(UUID.randomUUID().toString()), source, ObservedObject(existing.location, existing.evidence))
                item.snapshot = item.snapshot.copy(state = ItemState.NEEDS_ATTENTION)
            }
            throw Stop()
        }
    }
    private suspend fun transfer(job: WorkJob, item: WorkItem, source: SourceObject, parent: Location, options: TransferOptions, move: Boolean,
        metadataSource: DirectoryEntry? = null, verifyFinal: Boolean = false) {
        val entry = inspect(source)
        if (entry.metadata.type.valueOrNull() != EntryType.REGULAR_FILE)
            reject(FailureCode.UNSUPPORTED, "This transfer slice handles regular files only; links/directories are retained", source.location)
        if (item.name == null) change { item.name = entry.rawName }
        destination(job, item, source, parent)
        val dest = backend(parent)
        if (item.snapshot.checkpoint == null) change {
            item.snapshot = item.snapshot.copy(checkpoint = TransferCheckpoint(item.snapshot.id, ObservedObject(source.location, source.expected),
                item.replacement, null, 0, null, TransferPhase.PREPARING, emptyList(), null, null, false))
        }
        if (item.stage == null) {
            phase(job, item, TransferPhase.PREPARING, "STAGE")
            val stage = dest.stage(parent, "${job.id.value}:${item.snapshot.id.value}").value()
            change { item.stage = stage; item.intent = null; item.snapshot = item.snapshot.copy(checkpoint = item.snapshot.checkpoint!!.copy(
                stagingObject = ObservedObject(stage.location, stage.initialEvidence), retainedBytes = 0, retainedPrefixDigest = null)) }
        }
        var stage = item.stage!!
        var cp = item.snapshot.checkpoint!!
        var resumed = cp.retainedPrefixDigest != null
        var writer = dest.openWrite(stage, if (resumed) ResumePoint(cp.stagingObject!!.evidence, cp.retainedBytes, cp.retainedPrefixDigest!!) else null)
        if (writer is Outcome.Failed && writer.failure.code == FailureCode.UNSUPPORTED && resumed) {
            // Retain abandoned stage identities in the journal; never delete an unvalidated partial.
            change { item.abandoned += stage; item.stage = null; item.intent = "STAGE" }
            stage = dest.stage(parent, "${job.id.value}:${item.snapshot.id.value}").value()
            change { item.stage = stage; item.intent = null; item.snapshot = item.snapshot.copy(completedBytes = 0, checkpoint = cp.copy(
                retainedBytes = 0, retainedPrefixDigest = null, stagingObject = ObservedObject(stage.location, stage.initialEvidence))) }
            cp = item.snapshot.checkpoint!!; resumed = false
            writer = dest.openWrite(stage, null)
        }
        val hash = hash(); var count = 0L
        writer.value().use { output ->
            backend(source.location).openRead(source.location, source.expected, 0).value().use { input ->
                val buffer = ByteArray(64 * 1024)
                // Rebuild digest from original source prefix; stage.openWrite separately validated retained bytes.
                while (count < cp.retainedBytes) {
                    running(job); val n = input.read(buffer, 0, minOf(buffer.size.toLong(), cp.retainedBytes - count).toInt())
                    if (n <= 0) reject(FailureCode.CHANGED, "Source retained prefix ended early", source.location)
                    hash.update(buffer, 0, n); count += n
                }
                if (resumed && prefix(hash) != cp.retainedPrefixDigest) reject(FailureCode.CHANGED, "Source prefix differs from checkpoint", source.location)
                phase(job, item, TransferPhase.COPYING)
                while (true) {
                    running(job); val n = input.read(buffer); if (n < 0) break
                    running(job)
                    if (n == 0) reject(FailureCode.IO, "Reader made no progress")
                    output.write(buffer, 0, n); hash.update(buffer, 0, n); count = Math.addExact(count, n.toLong())
                    val evidence = output.checkpoint()
                    change { item.snapshot = item.snapshot.copy(completedBytes = count, checkpoint = item.snapshot.checkpoint!!.copy(
                        stagingObject = ObservedObject(stage.location, evidence), retainedBytes = count, retainedPrefixDigest = prefix(hash))) }
                }
                // Also establish a checkpoint for a zero-byte file.
                val evidence = output.checkpoint()
                change { item.snapshot = item.snapshot.copy(checkpoint = item.snapshot.checkpoint!!.copy(
                    stagingObject = ObservedObject(stage.location, evidence), retainedBytes = count, retainedPrefixDigest = prefix(hash))) }
            }
        }
        val sourceDigest = digest(hash)
        inspect(source)
        val total = entry.metadata.sizeBytes.valueOrNull()
        if (total != null && total != count) reject(FailureCode.CHANGED, "Source byte count changed", source.location)
        phase(job, item, TransferPhase.VERIFYING)
        val stageObserved = item.snapshot.checkpoint!!.stagingObject!!
        val stageNow = dest.inspect(stageObserved.location).value()
        strong(stageNow.evidence, stageObserved.evidence, stageObserved.location)
        val stageSize = stageNow.metadata.sizeBytes.valueOrNull()
        if (stageSize != null && stageSize != count) reject(FailureCode.CHANGED, "Staging byte count differs", stageObserved.location)
        if (move || options.copyVerification == CopyVerification.SHA256_READ_BACK || stageSize == null) {
            val observed = item.snapshot.checkpoint!!.stagingObject!!
            val receipt = readBack(job, observed, sourceDigest, count)
            change { item.snapshot = item.snapshot.copy(checkpoint = item.snapshot.checkpoint!!.copy(verification = receipt)) }
        }
        preserve(job, item, metadataSource ?: entry, options)
        destination(job, item, source, parent)
        inspect(source)
        phase(job, item, TransferPhase.PUBLISHING, "PUBLISH")
        val expectation = item.replacement?.let { DestinationExpectation.Existing(it.evidence) } ?: DestinationExpectation.Absent
        val result = dest.publish(stage, item.snapshot.checkpoint!!.stagingObject!!.evidence, parent, item.name!!, expectation, job.guarantee).value()
        if (result.guarantee != job.guarantee) reject(FailureCode.AMBIGUOUS_OUTCOME, "Backend returned a different mutation guarantee", parent)
        val published = result.observed ?: reject(FailureCode.AMBIGUOUS_OUTCOME, "Publication returned no identity", parent)
        change { item.intent = null; item.durability = result.durability; item.snapshot = item.snapshot.copy(destination = published.location, checkpoint = item.snapshot.checkpoint!!.copy(
            publishedObject = ObservedObject(published.location, published.evidence))) }
        if (move) {
            if (item.durability != PublicationDurability.DATA_AND_NAMESPACE_SYNCED)
                reject(FailureCode.UNSUPPORTED, "Destination data and namespace durability were not acknowledged; source retained", published.location)
            // Read final destination, not merely the stage. Always SHA-256 even for BYTE_COUNT options.
            val verified = readBack(job, ObservedObject(published.location, published.evidence), sourceDigest, count)
            change { item.snapshot = item.snapshot.copy(checkpoint = item.snapshot.checkpoint!!.copy(verification = verified)) }
            inspect(source)
            strong(backend(published.location).inspect(published.location).value().evidence, verified.destination.evidence, published.location)
            phase(job, item, TransferPhase.DELETING_SOURCE, "DELETE_SOURCE")
            val deletion = backend(source.location).delete(source, job.guarantee).value()
            if (deletion.guarantee != job.guarantee) reject(FailureCode.AMBIGUOUS_OUTCOME, "Backend returned a different deletion guarantee", source.location)
            change { item.intent = null; item.snapshot = item.snapshot.copy(checkpoint = item.snapshot.checkpoint!!.copy(sourceDeletionConfirmed = true)) }
        } else if (verifyFinal) {
            if (item.durability != PublicationDurability.DATA_AND_NAMESPACE_SYNCED)
                reject(FailureCode.AMBIGUOUS_OUTCOME, "Editor publication durability was not confirmed; reconcile destination", published.location)
            val verified = readBack(job, ObservedObject(published.location, published.evidence), sourceDigest, count)
            change { item.result = verified.destination; item.snapshot = item.snapshot.copy(checkpoint = item.snapshot.checkpoint!!.copy(verification = verified)) }
        }
        // Backend may retain a hard-linked staging alias. Keep its identity; cleanup is separate journaled work.
        phase(job, item, TransferPhase.FINISHED)
        change { item.snapshot = item.snapshot.copy(state = ItemState.COMPLETED,
            metadataLosses = item.snapshot.metadataLosses + "Staging object retained for separate identity-checked cleanup") }
    }
    private suspend fun readBack(job: WorkJob, observed: ObservedObject, expected: Digest, bytes: Long): VerificationReceipt {
        val backend = backend(observed.location); val hash = hash(); var count = 0L
        strong(backend.inspect(observed.location).value().evidence, observed.evidence, observed.location)
        backend.openRead(observed.location, observed.evidence, 0).value().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                running(job); val n = input.read(buffer); if (n < 0) break
                if (n == 0) reject(FailureCode.IO, "Reader made no progress")
                hash.update(buffer, 0, n); count = Math.addExact(count, n.toLong())
            }
        }
        strong(backend.inspect(observed.location).value().evidence, observed.evidence, observed.location)
        val actual = digest(hash)
        if (actual != expected || count != bytes) reject(FailureCode.CHANGED, "Destination read-back digest or count differs", observed.location)
        return VerificationReceipt(observed, actual, count)
    }
    private suspend fun preserve(job: WorkJob, item: WorkItem, source: DirectoryEntry, options: TransferOptions) {
        suspend fun apply(label: String, action: suspend (SourceObject) -> Outcome<DirectoryEntry>) {
            running(job)
            change { item.intent = "METADATA" }
            val observed = item.snapshot.checkpoint!!.stagingObject!!
            when (val result = action(SourceObject(observed.location, observed.evidence))) {
                is Outcome.Success -> change { item.intent = null; item.snapshot = item.snapshot.copy(checkpoint = item.snapshot.checkpoint!!.copy(
                    stagingObject = ObservedObject(result.value.location, result.value.evidence))) }
                is Outcome.Failed -> {
                    if (result.failure.code !in setOf(FailureCode.UNSUPPORTED, FailureCode.DENIED)) throw Rejected(result.failure)
                    change { item.intent = null; item.snapshot = item.snapshot.copy(metadataLosses = item.snapshot.metadataLosses + label) }
                }
            }
        }
        val backend = backend(item.stage!!.location)
        if (options.preservePosixMode) {
            val mode = source.metadata.mode
            if (mode is Metadata.Reported) apply("POSIX mode could not be preserved") { backend.setMode(it, mode.value) }
            else change { item.snapshot = item.snapshot.copy(metadataLosses = item.snapshot.metadataLosses + "POSIX mode unavailable or synthetic") }
        }
        if (options.preserveModificationTime) {
            val time = source.metadata.modified
            if (time is Metadata.Reported) apply("Modification time could not be preserved") { backend.setModified(it, time.value) }
            else change { item.snapshot = item.snapshot.copy(metadataLosses = item.snapshot.metadataLosses + "Modification time unavailable") }
        }
    }
}
