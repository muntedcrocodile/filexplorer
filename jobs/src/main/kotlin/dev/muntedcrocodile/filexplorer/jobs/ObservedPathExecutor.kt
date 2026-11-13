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
    private val running: suspend (WorkJob) -> Unit, private val streams: ObservedStreamOwnership,
    private val openInput: (suspend (WorkJob, ObservedObject) -> ContentReader)? = null,
    private val managedInputCheck: ((WorkJob, ObservedObject) -> Boolean)? = null) {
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
    private suspend fun file(source: ObservedPathSource, afterRead: Boolean = false): DirectoryEntry {
        val target = backend(source.location)
        if (!source.interpretation.accepts(source.location) || source.interpretation !in target.observedPathInterpretations())
            fail(FailureCode.UNSUPPORTED, "Exact observed interpretation unavailable for this context", source.location)
        val actual = if (source.interpretation == ObservedPathInterpretation.REPORTED_REGULAR_FILE) target.inspect(source.location).get()
            else target.inspectObservedFile(source, afterRead).get()
        observedPathMismatch(actual, source, afterRead)?.let { throw ObservedPathFailure(it) }
        if (source.interpretation == ObservedPathInterpretation.REPORTED_REGULAR_FILE) {
            if (actual.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE)) fail(FailureCode.UNSUPPORTED, "Reported regular file required; provenance retained", source.location)
        } else if (actual.metadata.type.valueOrNull() != EntryType.REGULAR_FILE)
            fail(FailureCode.UNSUPPORTED, "Protocol inspection did not establish an eligible file representation", source.location)
        return actual
    }
    private fun creation(location: Location, interpretation: ObservedPathInterpretation, limit: Long): ObservedCreationPlan {
        val target = backend(location)
        if (!interpretation.accepts(location) || interpretation !in target.observedPathInterpretations())
            fail(FailureCode.UNSUPPORTED, "Chosen output interpretation unavailable", location)
        need(location, ObservedPathVerb.READ)
        return if (interpretation == ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION) {
            need(location, ObservedPathVerb.CREATE_FILE_STREAM)
            ObservedCreationPlan(ObservedCreationMethod.STREAMED_CREATE_IF_ABSENT, limit)
        } else if (interpretation in ownedKinds) {
            need(location, ObservedPathVerb.CREATE_FILE_OWNED)
            ObservedCreationPlan(ObservedCreationMethod.OWNED_HANDLE_CREATE_IF_ABSENT, limit)
        } else {
            need(location, ObservedPathVerb.CREATE_FILE, ObservedPathVerb.WRITE_FRESH)
            ObservedCreationPlan(ObservedCreationMethod.SPLIT_FRESH)
        }
    }
    private val ownedKinds = setOf(ObservedPathInterpretation.SFTP_PATH_RESOLUTION, ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE)
    private fun replacementPlan(kind: ObservedPathInterpretation, cap: Long) =
        if (kind in ownedKinds) ObservedReplacementPlan(ObservedReplacementMethod.OWNED_HANDLE, cap)
        else ObservedReplacementPlan(ObservedReplacementMethod.LEGACY_DIRECT)
    private fun replacementVerb(item: WorkItem): ObservedPathVerb = when (item.observedReplacementPlan?.method) {
        ObservedReplacementMethod.LEGACY_DIRECT -> ObservedPathVerb.REPLACE_FILE
        ObservedReplacementMethod.OWNED_HANDLE -> ObservedPathVerb.REPLACE_FILE_OWNED
        null -> fail(FailureCode.AMBIGUOUS_OUTCOME, "Original replacement method missing; no capability inference")
    }
    private fun raw(name: String) { if (name.isEmpty() || name in setOf(".", "..") || '\u0000' in name) fail(FailureCode.INVALID_INPUT, "Invalid raw file name") }
    private suspend fun parentOf(location: Location) = (backend(location).parent(location).get() as? ParentNavigation.Available)?.location
        ?: fail(FailureCode.UNSUPPORTED, "Backend cannot establish parent within original context", location)
    private fun consent(request: OperationRequest) = request.observedPathConsent() ?: error("Missing explicit observed consent")
    suspend fun prepare(request: OperationRequest, managedInput: ObservedObject? = null): MutableList<WorkItem> {
        val c = consent(request)
        request.validateObservedParentPolicy()
        if (c.sources.any { !it.interpretation.accepts(it.location) } || c.parent?.let { !c.outputInterpretation.accepts(it.location) } == true)
            fail(FailureCode.INVALID_INPUT, "Interpretation belongs to another protocol/context")
        if ((request is OperationRequest.Rename || request is OperationRequest.ReplaceContent) &&
            c.sources.singleOrNull()?.interpretation != c.outputInterpretation)
            fail(FailureCode.INVALID_INPUT, "Source/output interpretation must match for direct target mutation")
        if (c.acceptedAt.isAfter(Instant.now())) fail(FailureCode.INVALID_INPUT, "Observed consent is dated in future")
        if (c.sources.size > c.limits.maxFiles || c.sources.map { it.location }.distinct().size != c.sources.size) fail(FailureCode.INVALID_INPUT, "Duplicate/excessive observed sources")
        val expectedSources: List<SourceObject>
        val outputParent: Location?
        var input: ObservedObject? = null
        var creationPlan: ObservedCreationPlan? = null
        if ((request is OperationRequest.Delete || request is OperationRequest.Rename) && c.sources.any { it.interpretation == ObservedPathInterpretation.SFTP_PATH_RESOLUTION })
            fail(FailureCode.UNSUPPORTED, "SFTP path-resolution choice grants only regular-file reads/writes")
        if (request is OperationRequest.Delete && c.outputInterpretation != ObservedPathInterpretation.REPORTED_REGULAR_FILE)
            fail(FailureCode.INVALID_INPUT, "Delete has no output interpretation")
        if ((request is OperationRequest.Delete || request is OperationRequest.Rename || request is OperationRequest.ReplaceContent) &&
            c.sources.any { it.interpretation == ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION })
            fail(FailureCode.UNSUPPORTED, "DAV destructive collection/type exclusion is not implemented")
        when (request) {
            is OperationRequest.Copy -> {
                if (request.expectedDestinationDirectory != null) fail(FailureCode.INVALID_INPUT, "Choose strong binding OR observed parent; neither is ignored")
                expectedSources = request.sources; outputParent = request.destinationDirectory
                creationPlan = creation(outputParent, c.outputInterpretation, c.limits.maxBytes)
                if(managedInput!=null){
                    if(request.sources!=listOf(SourceObject(managedInput.location,managedInput.evidence))||c.sources.isNotEmpty()||request.destinationRawName==null)
                        fail(FailureCode.INVALID_INPUT,"Managed Copy input is separately catalog-bound; observed consent chooses only output")
                    if(creationPlan.method==ObservedCreationMethod.SPLIT_FRESH)fail(FailureCode.UNSUPPORTED,"Managed Copy requires an actual owned/streamed output")
                    input=managedInput
                    if(c.limits.maxBytes==0L||(input.evidence.sizeBytes.valueOrNull()?:Long.MAX_VALUE)>(c.limits.maxBytes-1)/3)
                        fail(FailureCode.UNSUPPORTED,"Managed prehash/copy/readback plus actual EOF exceeds chosen budget")
                }else c.sources.forEach { need(it.location, ObservedPathVerb.READ) }
            }
            is OperationRequest.Create -> {
                if (request.expectedParent != null || request.kind != CreationKind.EMPTY_FILE) fail(FailureCode.UNSUPPORTED, "Observed Create is empty-file only with explicit observed parent")
                raw(request.rawName); expectedSources = emptyList(); outputParent = request.parent
                creationPlan = creation(outputParent, c.outputInterpretation, c.limits.maxBytes)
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
                need(request.source.location, if (c.outputInterpretation in ownedKinds) ObservedPathVerb.REPLACE_FILE_OWNED else ObservedPathVerb.REPLACE_FILE, ObservedPathVerb.READ)
                val actual = if (managedInput != null) {
                    require(managedInput.location == request.stagedContent)
                    managedInput // Actual native sealed regular producer; no invented entry/facts.
                } else {
                    val entry = backend(request.stagedContent).inspect(request.stagedContent).get()
                    if (entry.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE))
                        fail(FailureCode.UNSUPPORTED, "Immutable editor input requires a reported regular file")
                    ObservedObject(entry.location, entry.evidence)
                }
                if (actual.evidence.objectToken == null || actual.evidence.revisionToken == null)
                    fail(FailureCode.UNSUPPORTED, "Immutable editor input still requires strong object/version evidence")
                if (actual.location == request.source.location || (backend(actual.location).id == backend(request.source.location).id && actual.evidence.objectToken == request.source.expected.objectToken))
                    fail(FailureCode.INVALID_INPUT, "Editor input and original target overlap")
                if ((actual.evidence.sizeBytes.valueOrNull() ?: 0L) > c.limits.maxBytes / 3) fail(FailureCode.UNSUPPORTED, "Editor prehash/copy/readback exceeds chosen budget")
                input = ObservedObject(actual.location, actual.evidence)
            }
            else -> fail(FailureCode.UNSUPPORTED, "Observed mode not supported for this operation")
        }
        if (!(request is OperationRequest.Copy && managedInput!=null) && expectedSources != c.sources.map { SourceObject(it.location, it.expected.evidence) }) fail(FailureCode.INVALID_INPUT, "Consent must exactly preserve original request addresses/evidence")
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
            WorkItem(ItemSnapshot(ItemId(UUID.randomUUID().toString()), source?.location ?: input?.location, null, ItemState.PENDING, 0,
                input?.evidence?.sizeBytes?.valueOrNull() ?: source?.expected?.evidence?.sizeBytes?.valueOrNull(), null, emptyList(), emptyList()), editorInput = input,
                observedCreation = creationPlan, observedReplacementPlan = if (request is OperationRequest.Copy || request is OperationRequest.ReplaceContent)
                    replacementPlan(c.outputInterpretation, c.limits.maxBytes) else null)
        }.toMutableList()
    }
    private fun parent(job: WorkJob): ObservedPathDirectory = job.observedParentProgress ?: consent(job.request).parent
        ?: fail(FailureCode.INVALID_INPUT, "Missing saved observed parent")
    private fun checkParentIdentity(original: ObservedPathDirectory, actual: ObservedPathDirectory, acceptedDavCreationTimeRisk: Boolean = false) {
        if (actual.location != original.location || actual.expected.rawName != original.expected.rawName || actual.expected.metadata.type != Metadata.Reported(EntryType.DIRECTORY))
            fail(FailureCode.AMBIGUOUS_OUTCOME, "Known parent effect changed original address/type/context")
        val token = original.expected.evidence.objectToken
        if (token != null && actual.expected.evidence.objectToken != token) fail(FailureCode.AMBIGUOUS_OUTCOME, "Original available parent identity changed; never adopted")
        val a = original.expected.metadata; val b = actual.expected.metadata
        for ((before, after) in listOf(a.mode to b.mode, a.linkCount to b.linkCount, a.owner to b.owner, a.group to b.group,
            a.symlinkTarget to b.symlinkTarget, a.resolvedLocalPath to b.resolvedLocalPath, a.inode to b.inode, a.device to b.device) +
            if (acceptedDavCreationTimeRisk && a.created is Metadata.Reported && b.created is Metadata.Reported) emptyList() else listOf(a.created to b.created))
            if (before !is Metadata.Unknown && before != after) fail(FailureCode.AMBIGUOUS_OUTCOME, "Own child effect does not explain changed parent metadata; never adopted")
    }
    private suspend fun checkedParent(job: WorkJob, afterScan: Boolean = false): ObservedPathDirectory {
        val chosen = parent(job); val actual = checked(ObservedPathSource(chosen.location, chosen.expected), afterScan || job.observedParentRead)
        if (actual.metadata.type != Metadata.Reported(EntryType.DIRECTORY)) fail(FailureCode.CHANGED, "Chosen parent is not a directory")
        checkParentIdentity(consent(job.request).parent!!, ObservedPathDirectory(actual.location, PathObservation.from(actual)),
            consent(job.request).parentPolicy == ObservedParentPolicy.DAV_SINGLE_CHILD_CREATION_TIME_RISK && job.observedParentProgress != null &&
                job.items.singleOrNull()?.snapshot?.observedPathResult?.checks?.contains(ObservedPathCheck.DAV_PARENT_SUBSTITUTION_RISK_ACCEPTED) == true)
        return chosen
    }
    private suspend fun intent(job: WorkJob, item: WorkItem, label: String) { running(job); save { if (job.state != JobState.RUNNING) throw ObservedPathYield(); item.intent = label } }
    private fun safeCustodyAddress(location: Location, originalParent: Location, depth: Int = 0): Boolean {
        if (depth >= 16) return false
        return when (location) {
            is Location.Local -> location.navigationPath.value.length <= 16384
            is Location.Document -> location.documentUri.length <= 16384 && location.grantUri.length <= 16384 &&
                (originalParent is Location.Document || listOf(location.documentUri, location.grantUri).all { value -> runCatching {
                    val uri = java.net.URI(value); uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null
                }.getOrDefault(false) })
            is Location.Remote -> location.path.value.length <= 16384 && location.endpoint.host.length <= 1024 && location.endpoint.id.value.length <= 1024 &&
                ((location.endpoint.protocol != RemoteProtocol.HTTPS_WEBDAV && (originalParent as? Location.Remote)?.endpoint?.protocol != RemoteProtocol.HTTPS_WEBDAV) || runCatching {
                    val uri = java.net.URI(location.path.value)
                    uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null && uri.rawAuthority == null && uri.rawPath == location.path.value
                }.getOrDefault(false))
            is Location.Archive -> location.memberPath.length <= 16384 && safeCustodyAddress(location.container, originalParent, depth + 1)
        }
    }
    private suspend fun output(job: WorkJob, item: WorkItem, raw: ObservedPathOutput) {
        val chosen = consent(job.request)
        val port = backend(chosen.parent!!.location) // ORIGINAL port, never resolve a returned address
        val operation = "${job.id.value}:${item.snapshot.id.value}"
        val location = raw.location
        val bounded = safeCustodyAddress(location, chosen.parent!!.location)
        if (!bounded) fail(FailureCode.AMBIGUOUS_OUTCOME, "Returned address is unrepresentable as bounded non-secret custody; original intent retained")
        val captured = if (raw.backendId == port.id && raw.operationId == operation) raw else raw.copy(backendId = port.id, operationId = operation)
        retain {
            item.observedOutput = captured
            val old = item.snapshot.observedPathResult
            item.snapshot = item.snapshot.copy(destination = captured.location, observedPathResult = ObservedPathResult(
                captured.observed?.let { ObservedPathSource(captured.location, it, captured.interpretation) }, old?.parentAfter, old?.checks ?: emptyList(), observedReadBytes = old?.observedReadBytes ?: 0))
        }
        // Facts remain held even if scope/attribution is rejected AFTER capture.
        val sameContext = when (val expected = chosen.parent!!.location) {
            is Location.Local -> location is Location.Local
            is Location.Document -> location is Location.Document && location.grantUri == expected.grantUri
            is Location.Remote -> location is Location.Remote && location.endpoint == expected.endpoint
            is Location.Archive -> false
        }
        if (raw.backendId != port.id || raw.operationId != operation || raw.interpretation != chosen.outputInterpretation || !sameContext || !port.accepts(location))
            fail(FailureCode.AMBIGUOUS_OUTCOME, "Returned output differs from original port/interpretation/context; custody retained")
    }
    private suspend fun receipt(job: WorkJob, item: WorkItem, value: ObservedPathResult) {
        if (item.observedCreation?.method != ObservedCreationMethod.STREAMED_CREATE_IF_ABSENT && value.streamedBodyBytesWritten != null)
            fail(FailureCode.AMBIGUOUS_OUTCOME, "Non-stream result cannot claim a streamed body counter")
        val acknowledged = value.actual
        val davRisk = consent(job.request).parentPolicy == ObservedParentPolicy.DAV_SINGLE_CHILD_CREATION_TIME_RISK &&
            item.observedCreation?.method == ObservedCreationMethod.STREAMED_CREATE_IF_ABSENT &&
            acknowledged != null && acknowledged.location == item.observedOutput?.location &&
            acknowledged.interpretation == ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION &&
            ObservedPathCheck.SINGLE_REQUEST_CONDITIONAL_CREATE in value.checks
        val parentChanged = davRisk && value.parentAfter?.expected?.metadata?.created != consent(job.request).parent?.expected?.metadata?.created
        val riskChecks = if (davRisk) listOf(ObservedPathCheck.DAV_PARENT_SUBSTITUTION_RISK_ACCEPTED) +
            (if (parentChanged) listOf(ObservedPathCheck.DAV_PARENT_CREATION_TIME_CHANGED_AFTER_ACK) else emptyList()) else emptyList()
        // Retain actual acknowledged facts before a later invariant may reject them.
        // Do not advance the parent used for further checks until validation succeeds.
        if (davRisk) save {
            val prior = item.snapshot.observedPathResult
            item.snapshot = item.snapshot.copy(observedPathResult = value.copy(checks = ((prior?.checks ?: emptyList()) + value.checks + riskChecks).distinct(),
                observedReadBytes = prior?.observedReadBytes ?: 0))
        }
        value.parentAfter?.let { actual -> consent(job.request).parent?.let { checkParentIdentity(it, actual, davRisk) } }
        save {
            val old = item.snapshot.observedPathResult
            if (consent(job.request).parent != null) value.parentAfter?.let { job.observedParentProgress = it }
            item.snapshot = item.snapshot.copy(destination = value.actual?.location ?: item.snapshot.destination,
                observedPathResult = value.copy(parentAfter = value.parentAfter ?: old?.parentAfter, checks = ((old?.checks ?: emptyList()) + value.checks +
                    (if (job.observedParentRead) listOf(ObservedPathCheck.READ_ACCESS_TIME_MAY_CHANGE) else emptyList()) +
                    riskChecks).distinct(), observedReadBytes = old?.observedReadBytes ?: 0), checkpoint = item.snapshot.checkpoint?.copy(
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
        return destinationSource(job,item,SourceObject(source.location,source.expected.evidence),name)
    }
    private suspend fun destinationSource(job:WorkJob,item:WorkItem,source:SourceObject,name:String):ObservedPathSource? {
        val found = named(job, name)
        if (item.replacement != null) {
            val expected = item.observedReplacement ?: fail(FailureCode.CHANGED, "Observed conflict metadata was not retained")
            if (item.replacement != ObservedObject(expected.location, expected.expected.evidence) || found == null) fail(FailureCode.CHANGED, "Approved conflict destination changed/disappeared")
            file(expected); return expected
        }
        if (found == null) return null
        val offered = ObservedPathSource(found.location, PathObservation.from(found), consent(job.request).outputInterpretation)
        save {
            item.observedReplacement = offered
            job.conflicts += JobConflict(ConflictId(UUID.randomUUID().toString()), source,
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
        backend(source.location).openReadObserved(source).get().useJobInput { input ->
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
        if (c.sources.any { !it.interpretation.accepts(it.location) } || c.parent?.let { !c.outputInterpretation.accepts(it.location) } == true)
            fail(FailureCode.UNSUPPORTED, "Saved interpretation context is invalid")
        if ((job.request is OperationRequest.Rename || job.request is OperationRequest.ReplaceContent) && c.sources.single().interpretation != c.outputInterpretation)
            fail(FailureCode.UNSUPPORTED, "Saved direct-mutation interpretations differ")
        if ((job.request is OperationRequest.Delete || job.request is OperationRequest.Rename) && c.sources.any { it.interpretation == ObservedPathInterpretation.SFTP_PATH_RESOLUTION })
            fail(FailureCode.UNSUPPORTED, "SFTP path-resolution destructive operations are outside consent")
        if ((job.request is OperationRequest.Delete || job.request is OperationRequest.Rename || job.request is OperationRequest.ReplaceContent) &&
            c.sources.any { it.interpretation == ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION })
            fail(FailureCode.UNSUPPORTED, "DAV destructive file-kind exclusion unavailable")
        if (c.sources.any { it.interpretation !in backend(it.location).observedPathInterpretations() } ||
            c.parent?.let { c.outputInterpretation !in backend(it.location).observedPathInterpretations() } == true)
            fail(FailureCode.UNSUPPORTED, "Saved interpretation no longer available; no fallback")
        when (val request = job.request) {
            is OperationRequest.Copy -> if(item.editorInput!=null)copyManaged(job,item,request)
                else copy(job, item, consent(request).sources[index], request.options, request.destinationRawName)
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
                    consent(request).limits.maxDirectoryEntries, afterOwnDirectoryRead = job.observedParentRead) { actual -> output(job, item, ObservedPathOutput(backend(source.location).id, "${job.id.value}:${item.snapshot.id.value}", actual, interpretation = source.interpretation)) }.get()
                val renamed = result.result.actual
                if (renamed?.expected?.rawName != name || renamed?.interpretation != consent(job.request).outputInterpretation ||
                    renamed.location != item.observedOutput?.location) fail(FailureCode.AMBIGUOUS_OUTCOME, "Rename result does not match actual retained output")
                file(renamed)
                receipt(job, item, result.result)
                val current = named(job, name) ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Renamed output is absent from original chosen parent")
                observedPathMismatch(current, renamed)?.let { throw ObservedPathFailure(it) }
                complete(item)
            }
            else -> fail(FailureCode.UNSUPPORTED, "Observed request executor unavailable")
        }
    }
    private suspend fun copy(job: WorkJob, item: WorkItem, source: ObservedPathSource?, options: TransferOptions, emptyName: String? = null) {
        val chosen = checkedParent(job); val name = item.name ?: emptyName ?: source!!.expected.rawName
        val dest = backend(chosen.location)
        val plan = item.observedCreation ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Saved creation method missing; no new authority")
        val outputKind = consent(job.request).outputInterpretation
        if (outputKind !in dest.observedPathInterpretations() || !outputKind.accepts(chosen.location)) fail(FailureCode.UNSUPPORTED, "Saved output interpretation unavailable")
        need(chosen.location, ObservedPathVerb.READ)
        when (plan.method) {
            ObservedCreationMethod.OWNED_HANDLE_CREATE_IF_ABSENT -> need(chosen.location, ObservedPathVerb.CREATE_FILE_OWNED)
            ObservedCreationMethod.SPLIT_FRESH -> need(chosen.location, ObservedPathVerb.CREATE_FILE, ObservedPathVerb.WRITE_FRESH)
            ObservedCreationMethod.STREAMED_CREATE_IF_ABSENT -> need(chosen.location, ObservedPathVerb.CREATE_FILE_STREAM)
        }
        source?.let { need(it.location, ObservedPathVerb.READ); file(it) }
        val replacement = if (source != null) destination(job, item, source, name) else { if (named(job, name) != null) fail(FailureCode.CONFLICT, "Empty-file output already exists"); null }
        source?.let { checkpoint(item, ObservedObject(it.location, it.expected.evidence), replacement?.let { target -> ObservedObject(target.location, target.expected.evidence) }) }
        if (replacement == null && plan.method != ObservedCreationMethod.SPLIT_FRESH) {
            streamCopy(job, item, source, options, name, plan); return
        }
        if (replacement != null) {
            if (outputKind == ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION) fail(FailureCode.UNSUPPORTED, "DAV existing-target write is not authorized by streamed creation")
            need(replacement.location, replacementVerb(item))
            if (replacement.location == source!!.location || (backend(source.location).id == backend(replacement.location).id &&
                    (source.expected.evidence.objectToken == null || replacement.expected.evidence.objectToken == null || source.expected.evidence.objectToken == replacement.expected.evidence.objectToken)))
                fail(FailureCode.UNSUPPORTED, "Copy replacement cannot rule out a source alias with available observations; source retained")
            file(replacement)
            if (item.observedReplacementPlan?.method == ObservedReplacementMethod.OWNED_HANDLE) {
                streamCopy(job, item, source, options, name, plan, replacement); return
            }
            intent(job, item, "OBS_OPEN_TRUNCATE")
        } else {
            intent(job, item, "OBS_CREATE")
            val created = dest.createFileObserved(checkedParent(job, true), name, "${job.id.value}:${item.snapshot.id.value}", consent(job.request).limits.maxDirectoryEntries, afterOwnDirectoryRead = job.observedParentRead, interpretation = outputKind) { output(job, item, it) }.get()
            receipt(job, item, created.result)
            val actual = created.result.actual ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Created output observation missing")
            if (actual.expected.rawName != name || actual.interpretation != outputKind ||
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
            if (source != null) backend(source.location).openReadObserved(source).get().useJobInput { input ->
                val buffer = ByteArray(65536)
                while (true) { val n = read(job, item, input, buffer); if (n < 0) break
                    running(job); out.write(buffer, 0, n); hash.update(buffer, 0, n); count = Math.addExact(count, n.toLong())
                    save { item.snapshot = item.snapshot.copy(completedBytes = count, checkpoint = item.snapshot.checkpoint?.copy(retainedBytes = count)) }
                }
            }
            out.finish().result
        }
        val beforeWrite = replacement ?: item.observedOutput?.observed?.let { ObservedPathSource(item.observedOutput!!.location, it, item.observedOutput!!.interpretation) }
            ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Original fresh output observation missing")
        val actualWrite = result.actual ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Written output facts unavailable")
        observedWriteResultMismatch(DirectoryEntry(actualWrite.location, actualWrite.expected.rawName, actualWrite.expected.metadata, actualWrite.expected.evidence), beforeWrite)?.let { throw ObservedPathFailure(it) }
        finishCopy(job, item, source, options, name, result, digest(hash), count)
    }
    private suspend fun finishCopy(job: WorkJob, item: WorkItem, source: ObservedPathSource?, options: TransferOptions,
        name: String, result: ObservedPathResult, expected: Digest, count: Long) {
        val publishedResult = result.actual ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Output facts missing")
        if (publishedResult.interpretation != consent(job.request).outputInterpretation) fail(FailureCode.AMBIGUOUS_OUTCOME, "Output interpretation changed")
        file(publishedResult, afterRead = true)
        receipt(job, item, result)
        source?.let { file(it, afterRead = true) }
        val published = result.actual ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Observed writer returned no output facts")
        phase(item, TransferPhase.VERIFYING)
        val verification = readback(job, item, published, expected, count)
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
    private suspend fun copyManaged(job:WorkJob,item:WorkItem,request:OperationRequest.Copy){
        val input=checkNotNull(item.editorInput)
        if(managedInputCheck?.invoke(job,input)!=true||request.sources!=listOf(SourceObject(input.location,input.evidence))||consent(request).sources.isNotEmpty())
            fail(FailureCode.AMBIGUOUS_OUTCOME,"Original managed Copy consumer unavailable; no fallback")
        val name=item.name?:checkNotNull(request.destinationRawName);raw(name)
        strongInput(job,input);checkedParent(job)
        val hash=MessageDigest.getInstance("SHA-256");var bytes=0L
        inputReader(job,input).useJobInput { reader ->
            val buffer=ByteArray(32768)
            try{while(true){val n=read(job,item,reader,buffer);if(n<0)break;hash.update(buffer,0,n);bytes+=n}}finally{buffer.fill(0)}
        }
        strongInput(job,input)
        if(bytes!=input.evidence.sizeBytes.valueOrNull())fail(FailureCode.CHANGED,"Original managed Copy size changed")
        val replacing=destinationSource(job,item,request.sources.single(),name)
        if(replacing!=null&&item.observedReplacementPlan?.method!=ObservedReplacementMethod.OWNED_HANDLE)
            fail(FailureCode.UNSUPPORTED,"Selected managed Copy replacement requires an owned target handle")
        checkpoint(item,input,replacing?.let{ObservedObject(it.location,it.expected.evidence)})
        streamCopy(job,item,null,request.options,name,checkNotNull(item.observedCreation),replacing,input,digest(hash))
        strongInput(job,input)
    }
    private suspend fun streamCopy(job: WorkJob, item: WorkItem, source: ObservedPathSource?, options: TransferOptions,
        name: String, plan: ObservedCreationPlan, replacing: ObservedPathSource? = null, managed:ObservedObject?=null, managedDigest:Digest?=null) {
        val c = consent(job.request)
        val owned = replacing != null || plan.method == ObservedCreationMethod.OWNED_HANDLE_CREATE_IF_ABSENT
        if (if (owned) c.outputInterpretation !in ownedKinds else c.outputInterpretation != ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION)
            fail(FailureCode.UNSUPPORTED, "Saved owned/streaming method is not valid for this interpretation")
        val cap = (if (replacing == null) plan.maxPayloadBytes else item.observedReplacementPlan?.maxPayloadBytes) ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Original upload limit missing")
        if (cap > c.limits.maxBytes) fail(FailureCode.INVALID_INPUT, "Upload cap exceeds original choice")
        val chosen = checkedParent(job, true); val port = backend(chosen.location)
        val verb = if (replacing != null) ObservedPathVerb.REPLACE_FILE_OWNED else if (owned) ObservedPathVerb.CREATE_FILE_OWNED else ObservedPathVerb.CREATE_FILE_STREAM
        intent(job, item, if (replacing != null) "OBS_OWNED_REPLACE" else if (owned) "OBS_OWNED_CREATE_IF_ABSENT" else "OBS_STREAM_CREATE_IF_ABSENT")
        val request = ObservedPathCreateRequest(chosen, name, "${job.id.value}:${item.snapshot.id.value}", c.outputInterpretation,
            c.limits.maxDirectoryEntries, cap, job.observedParentRead)
        var lease: ObservedStreamOwnership.Lease? = null
        var primary: Throwable? = null
        val hash = MessageDigest.getInstance("SHA-256"); var count = 0L
        val result: ObservedPathResult
        try {
            // No effects allowed during open. Publish ownership in the IO context BEFORE
            // cancellation can discard delivery back to this worker.
            withContext(Dispatchers.IO) {
                val writer = if (replacing == null) port.openCreateObserved(request) { output(job, item, it) }.get()
                    else port.openReplaceOwnedObserved(ObservedPathReplaceRequest(replacing, chosen, request.operationId, request.maxDirectoryEntries,
                        cap, job.observedParentRead)) { output(job, item, it) }.get()
                lease = streams.register(writer, job.id)
            }
            val writer = lease!!.writer
            running(job); phase(item, TransferPhase.COPYING)
            save { item.snapshot = item.snapshot.copy(metadataLosses = item.snapshot.metadataLosses +
                if (owned) "Owned remote progress counts acknowledged application payload, not wire transfer, snapshot or persistence" else "Stream progress counts request-body sink accepted bytes, not wire transfer or persistence") }
            need(chosen.location, ObservedPathVerb.READ, verb)
            source?.let { need(it.location, ObservedPathVerb.READ); file(it) }
            if (source != null || managed!=null) (if(managed!=null)inputReader(job,managed) else backend(checkNotNull(source).location).openReadObserved(source).get()).useJobInput { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    val n = read(job, item, input, buffer); if (n < 0) break
                    if (n.toLong() > cap - count) fail(FailureCode.UNSUPPORTED, "Original streamed upload cap exhausted")
                    need(chosen.location, ObservedPathVerb.READ, verb)
                    running(job); writer.write(buffer, 0, n); hash.update(buffer, 0, n); count += n
                    save { item.snapshot = item.snapshot.copy(completedBytes = count, checkpoint = item.snapshot.checkpoint?.copy(retainedBytes = count)) }
                }
            }
            source?.let { file(it, afterRead = true) }
            managed?.let {
                strongInput(job,it)
                if(count!=it.evidence.sizeBytes.valueOrNull()||digest(hash.clone() as MessageDigest)!=managedDigest)
                    fail(FailureCode.CHANGED,"Managed Copy bytes differ from original prehash")
            }
            need(chosen.location, ObservedPathVerb.READ, verb)
            result = writer.finish().result
            running(job)
            val actual = result.actual ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Stream acknowledgement omitted observed output")
            if ((if (owned) result.streamedBodyBytesWritten != null || (replacing == null && ObservedPathCheck.OWNED_EXCLUSIVE_FILE_CREATE !in result.checks)
                else result.streamedBodyBytesWritten != count || ObservedPathCheck.SINGLE_REQUEST_CONDITIONAL_CREATE !in result.checks) ||
                actual.interpretation != c.outputInterpretation || actual.expected.rawName != name ||
                actual.location != item.observedOutput?.location || !port.accepts(actual.location) || parentOf(actual.location) != chosen.location)
                fail(FailureCode.AMBIGUOUS_OUTCOME, "Owned/stream result/count/name/context does not match retained actual output")
            replacing?.let { observedWriteResultMismatch(DirectoryEntry(actual.location, actual.expected.rawName, actual.expected.metadata, actual.expected.evidence), it)?.let { failure -> throw ObservedPathFailure(failure) } }
        } catch (failure: Throwable) {
            primary = failure
            // An output request aborted by JobControl.Cancel can cancel its own await
            // without cancelling this queue worker. Convert that requested stop at the
            // actual job-state gate; preserve genuine caller/owner cancellation.
            if (failure is CancellationException && currentCoroutineContext().isActive) {
                try { running(job) } catch (stop: Throwable) { primary = stop; throw stop }
            }
            throw failure
        }
        finally {
            lease?.let { owned ->
                try { streams.close(owned) }
                catch (failure: Throwable) {
                    if (primary == null) throw failure
                    primary!!.addSuppressed(IllegalStateException("Stream ownership join unconfirmed"))
                }
            }
        }
        running(job)
        finishCopy(job, item, source, options, name, result, digest(hash), count)
    }
    private suspend fun ownedReplace(job: WorkJob, item: WorkItem, target: ObservedPathSource, input: ObservedObject,
        hash: MessageDigest, progress: suspend (Int) -> Unit): ObservedPathResult {
        val c = consent(job.request); val plan = item.observedReplacementPlan ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Replacement plan missing")
        val cap = plan.maxPayloadBytes ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Original upload cap missing")
        if (cap > c.limits.maxBytes || target.interpretation !in ownedKinds) fail(FailureCode.UNSUPPORTED, "Saved replacement plan does not match consent")
        intent(job, item, "OBS_OWNED_REPLACE")
        var lease: ObservedStreamOwnership.Lease? = null; var primary: Throwable? = null
        try {
            val chosen = checkedParent(job)
            withContext(Dispatchers.IO) {
                val writer = backend(target.location).openReplaceOwnedObserved(ObservedPathReplaceRequest(target, chosen,
                    "${job.id.value}:${item.snapshot.id.value}", c.limits.maxDirectoryEntries, cap, job.observedParentRead)) { output(job, item, it) }.get()
                lease = streams.register(writer, job.id)
            }
            var count = 0L
            strongInput(job, input); file(target); need(target.location, ObservedPathVerb.READ, ObservedPathVerb.REPLACE_FILE_OWNED)
            inputReader(job, input).useJobInput { reader ->
                val buffer = ByteArray(65536)
                while (true) {
                    val n = read(job, item, reader, buffer); if (n < 0) break
                    if (n.toLong() > cap - count) fail(FailureCode.UNSUPPORTED, "Original replacement upload cap exhausted")
                    need(target.location, ObservedPathVerb.READ, ObservedPathVerb.REPLACE_FILE_OWNED); running(job)
                    lease!!.writer.write(buffer, 0, n); hash.update(buffer, 0, n); count += n; progress(n)
                }
            }
            strongInput(job, input)
            val result = lease!!.writer.finish().result
            if (result.streamedBodyBytesWritten != null || result.actual?.location != target.location ||
                item.observedOutput?.location != target.location || result.actual?.interpretation != target.interpretation)
                fail(FailureCode.AMBIGUOUS_OUTCOME, "Owned replacement acknowledgement differs from retained original address")
            running(job); return result
        } catch (failure: Throwable) {
            primary = failure
            if (failure is CancellationException && currentCoroutineContext().isActive) {
                try { running(job) } catch (stop: Throwable) { primary = stop; throw stop }
            }
            throw failure
        } finally {
            lease?.let { try { streams.close(it) } catch (failure: Throwable) {
                if (primary == null) throw failure else primary!!.addSuppressed(IllegalStateException("Owned replacement join unconfirmed"))
            } }
        }
    }
    private suspend fun strongInput(job: WorkJob, input: ObservedObject) {
        if (managedInputCheck?.invoke(job, input) == true) return
        val actual = backend(input.location).inspect(input.location).get()
        if (input.evidence.objectToken == null || input.evidence.revisionToken == null || actual.evidence.objectToken != input.evidence.objectToken || actual.evidence.revisionToken != input.evidence.revisionToken)
            fail(FailureCode.CHANGED, "Immutable editor input changed; never refreshed or deleted")
    }
    private suspend fun inputReader(job: WorkJob, input: ObservedObject): ContentReader =
        openInput?.invoke(job, input) ?: backend(input.location).openRead(input.location, input.evidence, 0).get()
    private suspend fun replace(job: WorkJob, item: WorkItem, request: OperationRequest.ReplaceContent) {
        if (request.requireAtomic) fail(FailureCode.UNSUPPORTED, "Atomic save is unsupported")
        val target = consent(request).sources.single(); val input = item.editorInput ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Captured immutable editor input missing")
        need(target.location, replacementVerb(item), ObservedPathVerb.READ); checkedParent(job); file(target); strongInput(job, input)
        val original = MessageDigest.getInstance("SHA-256"); var size = 0L
        inputReader(job, input).useJobInput { reader ->
            val buffer = ByteArray(65536); while (true) { val n = read(job, item, reader, buffer); if (n < 0) break; original.update(buffer, 0, n); size += n }
        }
        strongInput(job, input); file(target); checkedParent(job)
        val expected = digest(original)
        checkpoint(item, input, ObservedObject(target.location, target.expected.evidence))
        intent(job, item, "OBS_OPEN_TRUNCATE")
        phase(item, TransferPhase.COPYING)
        var count = 0L; val copied = MessageDigest.getInstance("SHA-256")
        val result = if (item.observedReplacementPlan?.method == ObservedReplacementMethod.OWNED_HANDLE) {
            ownedReplace(job, item, target, input, copied) { n ->
                count += n
                save { item.snapshot = item.snapshot.copy(completedBytes = count, checkpoint = item.snapshot.checkpoint?.copy(retainedBytes = count)) }
            }
        } else backend(target.location).openReplaceObserved(target).get().use { writer ->
            inputReader(job, input).useJobInput { reader ->
                val buffer = ByteArray(65536); while (true) { val n = read(job, item, reader, buffer); if (n < 0) break
                    running(job); writer.write(buffer, 0, n); copied.update(buffer, 0, n); count += n
                    save { item.snapshot = item.snapshot.copy(completedBytes = count, checkpoint = item.snapshot.checkpoint?.copy(retainedBytes = count)) }
                }
            }
            writer.finish().result
        }
        val actualWrite = result.actual ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Written editor target facts unavailable")
        observedWriteResultMismatch(DirectoryEntry(actualWrite.location, actualWrite.expected.rawName, actualWrite.expected.metadata, actualWrite.expected.evidence), target)?.let { throw ObservedPathFailure(it) }
        receipt(job, item, result); strongInput(job, input)
        if (count != size || digest(copied) != expected) fail(FailureCode.CHANGED, "Immutable input bytes changed during save")
        phase(item, TransferPhase.VERIFYING)
        val verification = readback(job, item, result.actual ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "No final target facts"), expected, size)
        strongInput(job, input)
        save { val prior = item.snapshot.observedPathResult!!
            item.snapshot = item.snapshot.copy(checkpoint = item.snapshot.checkpoint?.copy(verification = verification, publishedObject = verification.destination), observedPathResult = prior.copy(verification = verification,
                checks = (prior.checks + listOf(ObservedPathCheck.DIRECT_NON_ATOMIC_WRITE, ObservedPathCheck.DESTINATION_SHA256_READ_BACK,
                    ObservedPathCheck.READ_ACCESS_TIME_MAY_CHANGE)).distinct()), metadataLosses = item.snapshot.metadataLosses +
                "Explicit observed non-atomic save: replacement races, partial visibility and unknown durability remain; immutable editor input retained") }
        complete(item)
    }
}
