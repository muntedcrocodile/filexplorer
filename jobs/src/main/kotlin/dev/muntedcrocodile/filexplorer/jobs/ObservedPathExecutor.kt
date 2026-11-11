package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

internal class ObservedPathYield : Exception()
internal class ObservedPathFailure(val failure: Failure) : Exception()
/** Separate ADR0008 executor. Never calls the strong transfer/publication/cleanup pipeline.
 * Saved original observations stay frozen; only acknowledged own parent effects advance progress. */
internal class ObservedPathExecutor(private val registry: BackendRegistry,
    private val save: suspend (() -> Unit) -> Unit, private val retain: suspend (() -> Unit) -> Unit,
    private val running: suspend (WorkJob) -> Unit) {
    private fun fail(code: FailureCode, message: String, location: Location? = null): Nothing = throw ObservedPathFailure(Failure(code, message, location))
    private fun <T> Outcome<T>.get(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> throw ObservedPathFailure(failure) }
    private fun backend(location: Location) = registry.resolve(location).get()
    private fun need(location: Location, vararg verbs: ObservedPathVerb) {
        if (!backend(location).observedPathCapabilities().containsAll(verbs.toList())) fail(FailureCode.UNSUPPORTED, "Required observed-path port unavailable; no strong fallback", location)
    }
    private suspend fun checked(source: ObservedPathSource, afterRead: Boolean = false): DirectoryEntry {
        val actual = backend(source.location).inspect(source.location).get()
        observedPathMismatch(actual, source, afterRead)?.let { throw ObservedPathFailure(it) }
        return actual
    }
    private suspend fun file(source: ObservedPathSource, afterRead: Boolean = false) = checked(source, afterRead).also {
        if (it.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE)) fail(FailureCode.UNSUPPORTED, "Observed executor supports explicit regular files only; no recursion/links", source.location)
    }
    private fun raw(name: String) { if (name.isEmpty() || name in setOf(".", "..") || '\u0000' in name) fail(FailureCode.INVALID_INPUT, "Invalid raw file name") }
    private suspend fun parentOf(location: Location) = (backend(location).parent(location).get() as? ParentNavigation.Available)?.location
        ?: fail(FailureCode.UNSUPPORTED, "Backend cannot establish parent within original context", location)
    private fun consent(request: OperationRequest) = request.observedPathConsent() ?: error("Missing explicit observed consent")
    suspend fun prepare(request: OperationRequest): MutableList<WorkItem> {
        val c = consent(request)
        if (c.sources.any { !it.interpretation.accepts(it.location) } || c.parent?.let { !c.outputInterpretation.accepts(it.location) } == true)
            fail(FailureCode.INVALID_INPUT, "Interpretation belongs to another protocol/context")
        if ((request is OperationRequest.Rename || request is OperationRequest.ReplaceContent) &&
            c.sources.singleOrNull()?.interpretation != c.outputInterpretation)
            fail(FailureCode.INVALID_INPUT, "Source/output interpretation must match for direct target mutation")
        // Interim shared seam: never queue semantics the current executor cannot yet honor.
        if (c.outputInterpretation != ObservedPathInterpretation.REPORTED_REGULAR_FILE ||
            c.sources.any { it.interpretation != ObservedPathInterpretation.REPORTED_REGULAR_FILE })
            fail(FailureCode.UNSUPPORTED, "Protocol interpretation executor not yet available; no effects")
        if (c.acceptedAt.isAfter(Instant.now())) fail(FailureCode.INVALID_INPUT, "Observed consent is dated in future")
        if (c.sources.size > c.limits.maxFiles || c.sources.map { it.location }.distinct().size != c.sources.size) fail(FailureCode.INVALID_INPUT, "Duplicate/excessive observed sources")
        val expectedSources: List<SourceObject>
        val outputParent: Location?
        var input: ObservedObject? = null
        when (request) {
            is OperationRequest.Copy -> {
                if (request.expectedDestinationDirectory != null) fail(FailureCode.INVALID_INPUT, "Choose strong binding OR observed parent; neither is ignored")
                expectedSources = request.sources; outputParent = request.destinationDirectory
                need(outputParent, ObservedPathVerb.CREATE_FILE, ObservedPathVerb.WRITE_FRESH, ObservedPathVerb.READ)
                c.sources.forEach { need(it.location, ObservedPathVerb.READ) }
            }
            is OperationRequest.Create -> {
                if (request.expectedParent != null || request.kind != CreationKind.EMPTY_FILE) fail(FailureCode.UNSUPPORTED, "Observed Create is empty-file only with explicit observed parent")
                raw(request.rawName); expectedSources = emptyList(); outputParent = request.parent
                need(outputParent, ObservedPathVerb.CREATE_FILE, ObservedPathVerb.WRITE_FRESH, ObservedPathVerb.READ)
            }
            is OperationRequest.Rename -> {
                if (request.expectedParent != null) fail(FailureCode.INVALID_INPUT, "Strong and observed parents cannot be mixed")
                raw(request.newRawName); expectedSources = listOf(request.source); outputParent = parentOf(request.source.location)
                need(request.source.location, ObservedPathVerb.RENAME)
            }
            is OperationRequest.Delete -> {
                if (request.consent.recursiveScope != null) fail(FailureCode.UNSUPPORTED, "Observed recursive deletion not implemented; no effects")
                if (request.consent.confirmedAt.isAfter(Instant.now())) fail(FailureCode.INVALID_INPUT, "Deletion consent is dated in future")
                expectedSources = request.consent.sources; outputParent = null
                c.sources.forEach { need(it.location, ObservedPathVerb.DELETE) }
            }
            is OperationRequest.ReplaceContent -> {
                if (request.requireAtomic) fail(FailureCode.UNSUPPORTED, "Atomic editor save remains unsupported independently of observed consent")
                expectedSources = listOf(request.source); outputParent = parentOf(request.source.location)
                need(request.source.location, ObservedPathVerb.REPLACE_FILE, ObservedPathVerb.READ)
                val actual = backend(request.stagedContent).inspect(request.stagedContent).get()
                if (actual.evidence.objectToken == null || actual.evidence.revisionToken == null || actual.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE))
                    fail(FailureCode.UNSUPPORTED, "Immutable editor input still requires strong object/version evidence")
                if (actual.location == request.source.location || (backend(actual.location).id == backend(request.source.location).id && actual.evidence.objectToken == request.source.expected.objectToken))
                    fail(FailureCode.INVALID_INPUT, "Editor input and original target overlap")
                if ((actual.evidence.sizeBytes.valueOrNull() ?: 0L) > c.limits.maxBytes / 3) fail(FailureCode.UNSUPPORTED, "Editor prehash/copy/readback exceeds chosen budget")
                input = ObservedObject(actual.location, actual.evidence)
            }
            else -> fail(FailureCode.UNSUPPORTED, "Observed mode not supported for this operation")
        }
        if (expectedSources != c.sources.map { SourceObject(it.location, it.expected.evidence) }) fail(FailureCode.INVALID_INPUT, "Consent must exactly preserve original request addresses/evidence")
        if (outputParent != c.parent?.location) fail(FailureCode.INVALID_INPUT, "Exact separately observed chosen parent required")
        c.parent?.let {
            val actual = checked(ObservedPathSource(it.location, it.expected))
            if (actual.metadata.type != Metadata.Reported(EntryType.DIRECTORY)) fail(FailureCode.UNSUPPORTED, "Observed parent is not a reported directory")
        }
        var knownBytes = 0L
        for (source in c.sources) {
            file(source)
            val size = source.expected.evidence.sizeBytes.valueOrNull() ?: source.expected.metadata.sizeBytes.valueOrNull()
            if (size != null) { if (size < 0 || size > c.limits.maxBytes - knownBytes) fail(FailureCode.UNSUPPORTED, "Known source byte budget exhausted"); knownBytes += size }
        }
        if (request is OperationRequest.Copy && knownBytes > c.limits.maxBytes / 2) fail(FailureCode.UNSUPPORTED, "Source plus mandatory output readback exceeds chosen byte budget")
        return (if (c.sources.isEmpty()) listOf<ObservedPathSource?>(null) else c.sources).map { source ->
            WorkItem(ItemSnapshot(ItemId(UUID.randomUUID().toString()), source?.location, null, ItemState.PENDING, 0,
                input?.evidence?.sizeBytes?.valueOrNull() ?: source?.expected?.evidence?.sizeBytes?.valueOrNull(), null, emptyList(), emptyList()), editorInput = input,
                observedCreation = if (request is OperationRequest.Copy || request is OperationRequest.Create) ObservedCreationPlan(ObservedCreationMethod.SPLIT_FRESH) else null)
        }.toMutableList()
    }
    private fun parent(job: WorkJob): ObservedPathDirectory = job.observedParentProgress ?: consent(job.request).parent
        ?: fail(FailureCode.INVALID_INPUT, "Missing saved observed parent")
    private fun checkParentIdentity(original: ObservedPathDirectory, actual: ObservedPathDirectory) {
        if (actual.location != original.location || actual.expected.rawName != original.expected.rawName || actual.expected.metadata.type != Metadata.Reported(EntryType.DIRECTORY))
            fail(FailureCode.AMBIGUOUS_OUTCOME, "Known parent effect changed original address/type/context")
        val token = original.expected.evidence.objectToken
        if (token != null && actual.expected.evidence.objectToken != token) fail(FailureCode.AMBIGUOUS_OUTCOME, "Original available parent identity changed; never adopted")
        val a = original.expected.metadata; val b = actual.expected.metadata
        for ((before, after) in listOf(a.mode to b.mode, a.linkCount to b.linkCount, a.owner to b.owner, a.group to b.group,
            a.created to b.created, a.symlinkTarget to b.symlinkTarget, a.resolvedLocalPath to b.resolvedLocalPath, a.inode to b.inode, a.device to b.device))
            if (before !is Metadata.Unknown && before != after) fail(FailureCode.AMBIGUOUS_OUTCOME, "Own child effect does not explain changed parent metadata; never adopted")
    }
    private suspend fun checkedParent(job: WorkJob, afterScan: Boolean = false): ObservedPathDirectory {
        val chosen = parent(job); val actual = checked(ObservedPathSource(chosen.location, chosen.expected), afterScan || job.observedParentRead)
        if (actual.metadata.type != Metadata.Reported(EntryType.DIRECTORY)) fail(FailureCode.CHANGED, "Chosen parent is not a directory")
        checkParentIdentity(consent(job.request).parent!!, ObservedPathDirectory(actual.location, PathObservation.from(actual)))
        return chosen
    }
    private suspend fun intent(job: WorkJob, item: WorkItem, label: String) { running(job); save { if (job.state != JobState.RUNNING) throw ObservedPathYield(); item.intent = label } }
    private suspend fun output(job: WorkJob, item: WorkItem, output: ObservedPathOutput) = retain {
        if (output.backendId != backend(output.location).id || output.operationId != "${job.id.value}:${item.snapshot.id.value}") fail(FailureCode.AMBIGUOUS_OUTCOME, "Returned output attribution changed")
        item.observedOutput = output
        val old = item.snapshot.observedPathResult
        item.snapshot = item.snapshot.copy(destination = output.location, observedPathResult = ObservedPathResult(
            output.observed?.let { ObservedPathSource(output.location, it) }, old?.parentAfter, old?.checks ?: emptyList(), observedReadBytes = old?.observedReadBytes ?: 0))
    }
    private suspend fun receipt(job: WorkJob, item: WorkItem, value: ObservedPathResult) {
        value.parentAfter?.let { actual -> consent(job.request).parent?.let { checkParentIdentity(it, actual) } }
        save {
            val old = item.snapshot.observedPathResult
            if (consent(job.request).parent != null) value.parentAfter?.let { job.observedParentProgress = it }
            item.snapshot = item.snapshot.copy(destination = value.actual?.location ?: item.snapshot.destination,
                observedPathResult = value.copy(parentAfter = value.parentAfter ?: old?.parentAfter, checks = ((old?.checks ?: emptyList()) + value.checks +
                    if (job.observedParentRead) listOf(ObservedPathCheck.READ_ACCESS_TIME_MAY_CHANGE) else emptyList()).distinct(), observedReadBytes = old?.observedReadBytes ?: 0), checkpoint = item.snapshot.checkpoint?.copy(
                    publishedObject = value.actual?.let { ObservedObject(it.location, it.expected.evidence) } ?: item.snapshot.checkpoint!!.publishedObject))
        }
    }
    private suspend fun named(job: WorkJob, name: String): DirectoryEntry? {
        val chosen = checkedParent(job); val entries = ArrayList<DirectoryEntry>(2); val seen = HashSet<Location>(); var count = 0; var text = 0L
        save { job.observedParentRead = true }
        backend(chosen.location).list(chosen.location) { event -> when (event) {
            is ListingEvent.Incomplete -> throw ObservedPathFailure(event.failure)
            is ListingEvent.Entries -> for (entry in event.entries) {
                running(job); if (++count > consent(job.request).limits.maxDirectoryEntries) fail(FailureCode.UNSUPPORTED, "Complete-name scan budget exhausted")
                text += entry.rawName.length.toLong() + entry.location.toString().length + (entry.evidence.objectToken?.length ?: 0) + (entry.evidence.revisionToken?.length ?: 0)
                if (text > 8L * 1024 * 1024) fail(FailureCode.UNSUPPORTED, "Complete-name scan text budget exhausted")
                if (!seen.add(entry.location)) fail(FailureCode.CHANGED, "Duplicate listing address")
                if (entry.rawName == name) { entries += entry; if (entries.size > 1) fail(FailureCode.CONFLICT, "Duplicate raw destination names") }
            }
            else -> Unit
        } }.get()
        checkedParent(job, afterScan = true)
        if (entries.size > 1) fail(FailureCode.CONFLICT, "Duplicate raw destination names; no unambiguous overwrite choice")
        return entries.singleOrNull()
    }
    private suspend fun destination(job: WorkJob, item: WorkItem, source: ObservedPathSource, name: String): ObservedPathSource? {
        val found = named(job, name)
        if (item.replacement != null) {
            val expected = item.observedReplacement ?: fail(FailureCode.CHANGED, "Observed conflict metadata was not retained")
            if (item.replacement != ObservedObject(expected.location, expected.expected.evidence) || found == null) fail(FailureCode.CHANGED, "Approved conflict destination changed/disappeared")
            file(expected); return expected
        }
        if (found == null) return null
        val offered = ObservedPathSource(found.location, PathObservation.from(found))
        save {
            item.observedReplacement = offered
            job.conflicts += JobConflict(ConflictId(UUID.randomUUID().toString()), SourceObject(source.location, source.expected.evidence),
                ObservedObject(found.location, found.evidence), offered)
        }
        fail(FailureCode.CONFLICT, "Destination exists; explicit exact observed conflict choice required", found.location)
    }
    private suspend fun checkpoint(item: WorkItem, source: ObservedObject, destination: ObservedObject? = null) = save {
        if (item.snapshot.checkpoint == null) item.snapshot = item.snapshot.copy(checkpoint = TransferCheckpoint(item.snapshot.id,
            source, destination, null, 0, null, TransferPhase.PREPARING,
            listOf(PhaseRecord(TransferPhase.PREPARING, Instant.now(), null)), null, null, false),
            observedPathResult = item.snapshot.observedPathResult ?: ObservedPathResult(null, null, emptyList()))
    }
    private fun phaseValue(value: TransferCheckpoint, phase: TransferPhase): TransferCheckpoint {
        val now = Instant.now()
        return value.copy(phase = phase, journal = value.journal.map { if (it.completedAt == null) it.copy(completedAt = now) else it } +
            PhaseRecord(phase, now, if (phase == TransferPhase.FINISHED) now else null))
    }
    private suspend fun phase(item: WorkItem, value: TransferPhase) = save {
        item.snapshot.checkpoint?.let { item.snapshot = item.snapshot.copy(checkpoint = phaseValue(it, value)) }
    }
    private suspend fun complete(item: WorkItem) = save { item.intent = null; item.snapshot = item.snapshot.copy(state = ItemState.COMPLETED,
        checkpoint = item.snapshot.checkpoint?.let { phaseValue(it, TransferPhase.FINISHED) }) }
    private fun remaining(job: WorkJob): Long = consent(job.request).limits.maxBytes - job.items.sumOf { it.snapshot.observedPathResult?.observedReadBytes ?: 0 }
    private suspend fun countRead(job: WorkJob, item: WorkItem, count: Int) = save {
        val old = item.snapshot.observedPathResult ?: ObservedPathResult(null, null, emptyList())
        if (count.toLong() > remaining(job)) fail(FailureCode.UNSUPPORTED, "Actual observed source/readback byte budget exhausted")
        item.snapshot = item.snapshot.copy(observedPathResult = old.copy(observedReadBytes = Math.addExact(old.observedReadBytes, count.toLong())))
    }
    private suspend fun read(job: WorkJob, item: WorkItem, input: ContentReader, buffer: ByteArray): Int {
        running(job); val left = remaining(job)
        if (left <= 0) fail(FailureCode.UNSUPPORTED, "Observed byte budget exhausted before EOF proof; not successful completion")
        val requested = minOf(buffer.size.toLong(), left).toInt()
        val n = input.read(buffer, 0, requested)
        if (n < -1 || n == 0 || n > requested)
            fail(FailureCode.IO, "Observed reader returned an invalid count; EOF and byte accounting not established")
        if (n > 0) countRead(job, item, n)
        return n
    }
    private fun digest(hash: MessageDigest) = Digest(ChecksumAlgorithm.SHA256, hash.digest().joinToString("") { "%02x".format(it) })
    private suspend fun readback(job: WorkJob, item: WorkItem, source: ObservedPathSource, expected: Digest, bytes: Long): VerificationReceipt {
        need(source.location, ObservedPathVerb.READ); file(source, afterRead = true)
        var count = 0L; val hash = MessageDigest.getInstance("SHA-256")
        backend(source.location).openReadObserved(source).get().use { input ->
            val buffer = ByteArray(65536)
            while (true) { val n = read(job, item, input, buffer); if (n < 0) break
                if (n.toLong() > bytes - count) fail(FailureCode.CHANGED, "Observed output has extra bytes")
                hash.update(buffer, 0, n); count += n
            }
        }
        val actual = file(source, afterRead = true)
        if (count != bytes || digest(hash) != expected) fail(FailureCode.CHANGED, "Observed destination readback bytes/hash mismatch")
        return VerificationReceipt(ObservedObject(actual.location, actual.evidence), expected, count)
    }
    suspend fun execute(job: WorkJob, item: WorkItem, index: Int) {
        val c = consent(job.request)
        if (c.outputInterpretation != ObservedPathInterpretation.REPORTED_REGULAR_FILE ||
            c.sources.any { it.interpretation != ObservedPathInterpretation.REPORTED_REGULAR_FILE } ||
            item.observedCreation?.method == ObservedCreationMethod.STREAMED_CREATE_IF_ABSENT)
            fail(FailureCode.UNSUPPORTED, "v6 executor pending; original choice retained without effects")
        when (val request = job.request) {
            is OperationRequest.Copy -> copy(job, item, consent(request).sources[index], request.options)
            is OperationRequest.Create -> copy(job, item, null, TransferOptions(CopyVerification.SHA256_READ_BACK, false, false), request.rawName)
            is OperationRequest.ReplaceContent -> replace(job, item, request)
            is OperationRequest.Delete -> {
                val source = consent(request).sources[index]; need(source.location, ObservedPathVerb.DELETE); file(source)
                intent(job, item, "OBS_DELETE")
                val deleted = backend(source.location).deleteObserved(source, consent(request).limits.maxDirectoryEntries).get().result
                if (deleted.actual != null || ObservedPathCheck.DELETE_ACKNOWLEDGED !in deleted.checks || ObservedPathCheck.POST_DELETE_ADDRESS_ABSENT !in deleted.checks) fail(FailureCode.AMBIGUOUS_OUTCOME, "Delete did not return a truthful acknowledgement")
                receipt(job, item, deleted); complete(item)
            }
            is OperationRequest.Rename -> {
                val source = consent(request).sources.single(); need(source.location, ObservedPathVerb.RENAME); file(source)
                val name = item.name ?: request.newRawName; raw(name)
                val replace = destination(job, item, source, name)
                intent(job, item, "OBS_RENAME")
                val result = backend(source.location).renameObserved(source, checkedParent(job, true), name,
                    replace?.let { ObservedPathDestinationExpectation.Existing(it) } ?: ObservedPathDestinationExpectation.Absent,
                    consent(request).limits.maxDirectoryEntries, afterOwnDirectoryRead = job.observedParentRead) { actual -> output(job, item, ObservedPathOutput(backend(actual).id, "${job.id.value}:${item.snapshot.id.value}", actual)) }.get()
                val renamed = result.result.actual
                if (renamed?.expected?.rawName != name || renamed?.expected?.metadata?.type != Metadata.Reported(EntryType.REGULAR_FILE) ||
                    renamed.location != item.observedOutput?.location) fail(FailureCode.AMBIGUOUS_OUTCOME, "Rename result does not match actual retained output")
                receipt(job, item, result.result); complete(item)
            }
            else -> fail(FailureCode.UNSUPPORTED, "Observed request executor unavailable")
        }
    }
    private suspend fun copy(job: WorkJob, item: WorkItem, source: ObservedPathSource?, options: TransferOptions, emptyName: String? = null) {
        val chosen = checkedParent(job); val name = item.name ?: emptyName ?: source!!.expected.rawName
        val dest = backend(chosen.location)
        need(chosen.location, ObservedPathVerb.CREATE_FILE, ObservedPathVerb.WRITE_FRESH, ObservedPathVerb.READ)
        source?.let { need(it.location, ObservedPathVerb.READ); file(it) }
        val replacement = if (source != null) destination(job, item, source, name) else { if (named(job, name) != null) fail(FailureCode.CONFLICT, "Empty-file output already exists"); null }
        source?.let { checkpoint(item, ObservedObject(it.location, it.expected.evidence), replacement?.let { target -> ObservedObject(target.location, target.expected.evidence) }) }
        if (replacement != null) {
            need(replacement.location, ObservedPathVerb.REPLACE_FILE)
            if (replacement.location == source!!.location || (backend(source.location).id == backend(replacement.location).id &&
                    (source.expected.evidence.objectToken == null || replacement.expected.evidence.objectToken == null || source.expected.evidence.objectToken == replacement.expected.evidence.objectToken)))
                fail(FailureCode.UNSUPPORTED, "Copy replacement cannot rule out a source alias with available observations; source retained")
            file(replacement)
            intent(job, item, "OBS_OPEN_TRUNCATE")
        } else {
            intent(job, item, "OBS_CREATE")
            val created = dest.createFileObserved(checkedParent(job, true), name, "${job.id.value}:${item.snapshot.id.value}", consent(job.request).limits.maxDirectoryEntries, afterOwnDirectoryRead = job.observedParentRead) { output(job, item, it) }.get()
            receipt(job, item, created.result)
            val actual = created.result.actual ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Created output observation missing")
            if (actual.expected.rawName != name || actual.expected.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE) ||
                actual.location != item.observedOutput?.location || parentOf(actual.location) != chosen.location ||
                consent(job.request).sources.any { it.location == actual.location || (it.expected.evidence.objectToken != null &&
                    backend(it.location).id == backend(actual.location).id && it.expected.evidence.objectToken == actual.expected.evidence.objectToken) })
                fail(FailureCode.AMBIGUOUS_OUTCOME, "Created output differs from chosen parent/name or overlaps original input; no writing/cleanup")
            intent(job, item, "OBS_WRITE_NEW")
        }
        // Capabilities/source may change AFTER create. Keep actual returned output on refusal.
        source?.let { need(it.location, ObservedPathVerb.READ); file(it) }
        need(chosen.location, ObservedPathVerb.READ)
        val writer = if (replacement == null) { need(chosen.location, ObservedPathVerb.WRITE_FRESH); dest.openWriteObserved(item.observedOutput!!).get() }
            else backend(replacement.location).openReplaceObserved(replacement).get()
        phase(item, TransferPhase.COPYING)
        var count = 0L; val hash = MessageDigest.getInstance("SHA-256")
        val result = writer.use { out ->
            if (source != null) backend(source.location).openReadObserved(source).get().use { input ->
                val buffer = ByteArray(65536)
                while (true) { val n = read(job, item, input, buffer); if (n < 0) break
                    running(job); out.write(buffer, 0, n); hash.update(buffer, 0, n); count = Math.addExact(count, n.toLong())
                    save { item.snapshot = item.snapshot.copy(completedBytes = count, checkpoint = item.snapshot.checkpoint?.copy(retainedBytes = count)) }
                }
            }
            out.finish().result
        }
        val beforeWrite = replacement ?: item.observedOutput?.observed?.let { ObservedPathSource(item.observedOutput!!.location, it) }
            ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Original fresh output observation missing")
        val actualWrite = result.actual ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Written output facts unavailable")
        observedWriteResultMismatch(DirectoryEntry(actualWrite.location, actualWrite.expected.rawName, actualWrite.expected.metadata, actualWrite.expected.evidence), beforeWrite)?.let { throw ObservedPathFailure(it) }
        receipt(job, item, result)
        source?.let { file(it, afterRead = true) }
        val published = result.actual ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Observed writer returned no output facts")
        phase(item, TransferPhase.VERIFYING)
        val verification = readback(job, item, published, digest(hash), count)
        val finalName = named(job, name) ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Final output disappeared from chosen namespace")
        observedPathMismatch(finalName, published, afterRead = true)?.let { throw ObservedPathFailure(it) }
        save {
            val prior = item.snapshot.observedPathResult!!
            item.snapshot = item.snapshot.copy(checkpoint = item.snapshot.checkpoint?.copy(verification = verification, publishedObject = verification.destination), observedPathResult = prior.copy(verification = verification,
                checks = (prior.checks + listOf(ObservedPathCheck.READ_ACCESS_TIME_MAY_CHANGE, ObservedPathCheck.DESTINATION_SHA256_READ_BACK) +
                    if (source != null) listOf(ObservedPathCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_READ, ObservedPathCheck.ORIGINAL_AVAILABLE_FACTS_AFTER_READ) else emptyList()).distinct()),
                metadataLosses = item.snapshot.metadataLosses + listOfNotNull(
                    "Observed-path output is directly visible during non-atomic writing; verification is not a source snapshot or durability proof",
                    if (options.preservePosixMode) "Observed-path POSIX mode preservation unavailable in this executor" else null,
                    if (options.preserveModificationTime) "Observed-path mtime preservation unavailable in this executor" else null))
        }
        complete(item)
    }
    private suspend fun strongInput(input: ObservedObject): DirectoryEntry = backend(input.location).inspect(input.location).get().also {
        if (input.evidence.objectToken == null || input.evidence.revisionToken == null || it.evidence.objectToken != input.evidence.objectToken || it.evidence.revisionToken != input.evidence.revisionToken)
            fail(FailureCode.CHANGED, "Immutable editor input changed; never refreshed or deleted")
    }
    private suspend fun replace(job: WorkJob, item: WorkItem, request: OperationRequest.ReplaceContent) {
        if (request.requireAtomic) fail(FailureCode.UNSUPPORTED, "Atomic save is unsupported")
        val target = consent(request).sources.single(); val input = item.editorInput ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Captured immutable editor input missing")
        need(target.location, ObservedPathVerb.REPLACE_FILE, ObservedPathVerb.READ); checkedParent(job); file(target); strongInput(input)
        val original = MessageDigest.getInstance("SHA-256"); var size = 0L
        backend(input.location).openRead(input.location, input.evidence, 0).get().use { reader ->
            val buffer = ByteArray(65536); while (true) { val n = read(job, item, reader, buffer); if (n < 0) break; original.update(buffer, 0, n); size += n }
        }
        strongInput(input); file(target); checkedParent(job)
        val expected = digest(original)
        checkpoint(item, input, ObservedObject(target.location, target.expected.evidence))
        intent(job, item, "OBS_OPEN_TRUNCATE")
        phase(item, TransferPhase.COPYING)
        var count = 0L; val copied = MessageDigest.getInstance("SHA-256")
        val result = backend(target.location).openReplaceObserved(target).get().use { writer ->
            backend(input.location).openRead(input.location, input.evidence, 0).get().use { reader ->
                val buffer = ByteArray(65536); while (true) { val n = read(job, item, reader, buffer); if (n < 0) break
                    running(job); writer.write(buffer, 0, n); copied.update(buffer, 0, n); count += n
                    save { item.snapshot = item.snapshot.copy(completedBytes = count, checkpoint = item.snapshot.checkpoint?.copy(retainedBytes = count)) }
                }
            }
            writer.finish().result
        }
        val actualWrite = result.actual ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Written editor target facts unavailable")
        observedWriteResultMismatch(DirectoryEntry(actualWrite.location, actualWrite.expected.rawName, actualWrite.expected.metadata, actualWrite.expected.evidence), target)?.let { throw ObservedPathFailure(it) }
        receipt(job, item, result); strongInput(input)
        if (count != size || digest(copied) != expected) fail(FailureCode.CHANGED, "Immutable input bytes changed during save")
        phase(item, TransferPhase.VERIFYING)
        val verification = readback(job, item, result.actual ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "No final target facts"), expected, size)
        strongInput(input)
        save { val prior = item.snapshot.observedPathResult!!
            item.snapshot = item.snapshot.copy(checkpoint = item.snapshot.checkpoint?.copy(verification = verification, publishedObject = verification.destination), observedPathResult = prior.copy(verification = verification,
                checks = (prior.checks + listOf(ObservedPathCheck.DIRECT_NON_ATOMIC_WRITE, ObservedPathCheck.DESTINATION_SHA256_READ_BACK,
                    ObservedPathCheck.READ_ACCESS_TIME_MAY_CHANGE)).distinct()), metadataLosses = item.snapshot.metadataLosses +
                "Explicit observed non-atomic save: replacement races, partial visibility and unknown durability remain; immutable editor input retained") }
        complete(item)
    }
}
