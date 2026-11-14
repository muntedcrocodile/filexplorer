package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import java.io.*
import java.time.Instant
import java.security.MessageDigest

internal data class DirectoryFinalMetadata(val mode: Metadata<PosixMode>, val modified: Metadata<Instant>,
    val owner: Metadata<Principal>, val group: Metadata<Principal>)
internal enum class StageCleanupState { PENDING, DONE }
internal enum class ObservedCreationMethod { SPLIT_FRESH, STREAMED_CREATE_IF_ABSENT, OWNED_HANDLE_CREATE_IF_ABSENT }
internal data class ObservedCreationPlan(val method: ObservedCreationMethod, val maxPayloadBytes: Long? = null) {
    init { require(if (method == ObservedCreationMethod.SPLIT_FRESH) maxPayloadBytes == null else maxPayloadBytes != null && maxPayloadBytes >= 0) }
}
internal enum class ObservedReplacementMethod { LEGACY_DIRECT, OWNED_HANDLE }
internal data class ObservedReplacementPlan(val method: ObservedReplacementMethod, val maxPayloadBytes: Long? = null) {
    init { require(if (method == ObservedReplacementMethod.LEGACY_DIRECT) maxPayloadBytes == null else maxPayloadBytes != null && maxPayloadBytes >= 0) }
}
internal data class WorkItem(var snapshot: ItemSnapshot, var stage: StagedObject? = null,
    var name: String? = null, var replacement: ObservedObject? = null, var intent: String? = null,
    val abandoned: MutableList<StagedObject> = mutableListOf(), var durability: PublicationDurability = PublicationDurability.NOT_CONFIRMED,
    var result: ObservedObject? = null, var editorInput: ObservedObject? = null,
    var parentBinding: DirectoryBinding? = null, var sourceDirectoryEvidence: ObjectEvidence? = null,
    var sourceDeleted: Boolean = false, var finalDirectory: ObservedObject? = null,
    var finalDirectoryDurability: PublicationDurability = PublicationDurability.NOT_CONFIRMED, var finalDirectoryMetadata: DirectoryFinalMetadata? = null,
    var publicationStage: PublicationStage? = null, var stageCleanup: StageCleanupState? = null,
    var observedOutput: ObservedPathOutput? = null, var observedReplacement: ObservedPathSource? = null,
    var observedCreation: ObservedCreationPlan? = null, var observedReplacementPlan: ObservedReplacementPlan? = null)
internal data class WorkJob(val id: JobId, val request: OperationRequest, val guarantee: MutationGuarantee,
    var state: JobState, val items: MutableList<WorkItem>, val conflicts: MutableList<JobConflict> = mutableListOf(),
    val failures: MutableList<Failure> = mutableListOf(), var binding: DirectoryBinding? = null, val plan: RecursivePlan? = null,
    var observedParentProgress: ObservedPathDirectory? = null, var observedParentRead: Boolean = false) {
    fun snapshot() = JobSnapshot(id, request, state, items.map { it.snapshot }, conflicts.toList(), failures.toList())
}

/** Versioned bounded binary records with a checksum. No Java object deserialization or display-address parsing. */
internal object JournalCodec {
    /** Powerless request envelope, sharing the exact request writer/reader of schema 12. */
    fun encodeRequest(request:OperationRequest):ByteArray {
        val owned=canonicalOperationRequest(request)
        val output=object:ByteArrayOutputStream(){
            override fun write(b:Int){require(count<OperationRequestPersistenceCodec.MAX_BYTES-32);super.write(b)}
            override fun write(b:ByteArray,off:Int,len:Int){require(len>=0&&len<=OperationRequestPersistenceCodec.MAX_BYTES-32-count);super.write(b,off,len)}
        }
        Out(DataOutputStream(output),12).apply{n(0x46584f52);n(12);request(owned)}
        val payload=output.toByteArray()
        return MessageDigest.getInstance("SHA-256").digest(payload)+payload
    }
    fun decodeRequest(bytes:ByteArray):OperationRequest {
        require(bytes.size in 40..OperationRequestPersistenceCodec.MAX_BYTES)
        val owned=bytes.copyOf();val payload=owned.copyOfRange(32,owned.size)
        require(MessageDigest.isEqual(owned.copyOfRange(0,32),MessageDigest.getInstance("SHA-256").digest(payload)))
        return In(DataInputStream(ByteArrayInputStream(payload))).run{
            require(n()==0x46584f52);version=n();require(version==12)
            canonicalOperationRequest(request(version)).also{require(input.available()==0)}
        }
    }
    fun encode(jobs: List<WorkJob>, version: Int = 10): ByteArray = encodeImage(JobJournalImage(jobs, emptyList()), version)
    fun encodeImage(image: JobJournalImage, version: Int = 10): ByteArray {
        val jobs = image.jobs
        require(version>=15||image.incompleteTrees.isEmpty()) { "Cannot discard original incomplete-tree custody" }
        require(version>=14||image.effects.all{it.request is JobRemoteIoRequest&&(it.returnedAddress==null||it.returnedAddress is Location.Remote)}) {"Cannot drop Local IO effects or cross-context returned facts into an older envelope"}
        require(version >= 13 || image.managedTrees.isEmpty()) { "Cannot drop the original tree catalog" }
        require(version >= 13 || jobs.none { it.plan?.nodes?.any { node -> node.targetMetadata != null || node.sourceSha256 != null } == true }) { "Cannot drop original tree destination metadata intent or source hash" }
        require(version >= 12 || jobs.none { (it.request as? OperationRequest.Copy)?.destinationRawName != null }) { "Cannot drop explicit Copy output name" }
        image.validate()
        require(version>=11||(image.effects.isEmpty()&&!image.requiresEffectCustody)) { "Cannot discard original job effect custody into an older envelope" }
        require(version >= 10 || (image.disposedInputs.isEmpty()&&image.managedInputs.all { it.discardAcceptedAt==null&&it.discardCompletedAt==null })) { "Cannot drop actual disposition acknowledgements into an older schema" }
        require(version >= 9 || image.managedInputs.isEmpty()) { "Cannot drop managed catalog into an older schema" }
        require(version >= 5 || jobs.none { it.request.observedPathConsent() != null }) { "Cannot drop observed-path authority into an older schema" }
        require(version >= 6 || jobs.none(::hasV6Facts)) { "Cannot discard v6 interpretation/stream facts" }
        require(version in 3..15) // v3/v4 writers retained for exact migration regression fixtures only.
        require(version >= 7 || jobs.none(::hasV7Facts)) { "Cannot discard v7 owned method/interpretation authority" }
        require(version >= 8 || jobs.none(::hasV8Facts)) { "Cannot discard v8 parent-risk consent" }
        validate(jobs)
        val payload = object : ByteArrayOutputStream() {
            override fun write(b: Int) { require(count.toLong() + 33 <= 64L * 1024 * 1024); super.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) { require(count.toLong() + len + 32 <= 64L * 1024 * 1024); super.write(b, off, len) }
        }.also { bytes -> Out(DataOutputStream(bytes), version).apply {
            n(version); if(version>=12)b(image.requiresEffectCustody||image.effects.isNotEmpty()); list(jobs) { job ->
                s(job.id.value); request(job.request); s(job.guarantee.name); s(job.state.name)
                list(job.items) { item ->
                    val v = item.snapshot
                    s(v.id.value); opt(v.source, ::location); opt(v.destination, ::location); s(v.state.name)
                    l(v.completedBytes); opt(v.totalBytes, ::l); opt(v.checkpoint, ::checkpoint)
                    list(v.failures, ::failure); list(v.metadataLosses, ::s); opt(v.checksum, ::digest)
                    opt(item.stage) { s(it.backendId); s(it.operationId); location(it.location); evidence(it.initialEvidence) }
                    opt(item.name, ::s); opt(item.replacement, ::observed); opt(item.intent, ::s)
                    list(item.abandoned) { s(it.backendId); s(it.operationId); location(it.location); evidence(it.initialEvidence) }
                    s(item.durability.name)
                    opt(item.result, ::observed)
                    opt(item.editorInput, ::observed)
                    opt(item.parentBinding, ::binding); opt(item.sourceDirectoryEvidence, ::evidence); b(item.sourceDeleted)
                    opt(item.finalDirectory, ::observed); s(item.finalDirectoryDurability.name)
                    opt(item.finalDirectoryMetadata) { metadata(it.mode) { n(it.bits) }; metadata(it.modified, ::instant); metadata(it.owner, ::principal); metadata(it.group, ::principal) }
                    if (version >= 4) {
                        opt(item.publicationStage) { v ->
                            val stage = v.stage; s(stage.backendId); s(stage.operationId); location(stage.location); evidence(stage.initialEvidence)
                            s(v.disposition.name); opt(v.observedAlias, ::observed)
                        }
                        opt(item.stageCleanup) { s(it.name) }
                    }
                    if (version >= 5) {
                        opt(v.observedPathResult, ::pathResult)
                        opt(item.observedOutput) { s(it.backendId); s(it.operationId); location(it.location); opt(it.observed, ::pathObservation); if (version >= 6) s(it.interpretation.name) }
                        opt(item.observedReplacement, ::pathSource)
                    }
                    if (version >= 6) opt(item.observedCreation) { s(it.method.name); opt(it.maxPayloadBytes, ::l) }
                    if (version >= 7) opt(item.observedReplacementPlan) { s(it.method.name); opt(it.maxPayloadBytes, ::l) }
                }
                list(job.conflicts) { s(it.id.value); source(it.source); observed(it.destination); if (version >= 5) opt(it.observedPathDestination, ::pathSource) }
                list(job.failures, ::failure)
                opt(job.binding, ::binding); opt(job.plan, ::plan); if (version >= 5) { opt(job.observedParentProgress, ::pathDirectory); b(job.observedParentRead) }
            }
            if (version >= 9) list(image.managedInputs, ::managedInput)
            if (version >= 10) list(image.disposedInputs) { v ->
                managedInput(v.original)
                instant(v.receipt.acceptedAt);instant(v.receipt.completedAt)
            }
            if(version>=14)list(image.effects,::ioEffect)
            else if(version>=11)list(image.effects){remoteEffect(it.remoteOnly())}
            if(version>=13)list(image.managedTrees,::managedTree)
            if(version>=15)list(image.incompleteTrees,::incompleteTree)
        } }.toByteArray()
        require(payload.size <= 64 * 1024 * 1024 - 32) { "Job journal size limit reached" }
        return MessageDigest.getInstance("SHA-256").digest(payload) + payload
    }
    /** Legacy projection refuses to discard a nonempty authoritative managed catalog. */
    fun decode(bytes: ByteArray): List<WorkJob> = decodeImage(bytes).also {
        require(it.managedInputs.isEmpty()&&it.disposedInputs.isEmpty()&&it.effects.isEmpty()&&!it.requiresEffectCustody&&it.managedTrees.isEmpty()&&it.incompleteTrees.isEmpty()) { "Managed journal requires its authoritative catalog" }
    }.jobs
    fun decodeImage(bytes: ByteArray): JobJournalImage {
        require(bytes.size in 36..(64 * 1024 * 1024)) { "Invalid journal length" }
        val payload = bytes.copyOfRange(32, bytes.size)
        require(MessageDigest.isEqual(bytes.copyOfRange(0, 32), MessageDigest.getInstance("SHA-256").digest(payload))) { "Corrupt job journal" }
        return In(DataInputStream(ByteArrayInputStream(payload))).run {
            val version = n()
            this.version = version
            require(version in 1..15) { "Unsupported journal version" }
            val requiresEffects=if(version>=12)b()else version>=11
            val jobs = list {
                val id = JobId(s()); val request = request(version); val guarantee = MutationGuarantee.valueOf(s()); val state = JobState.valueOf(s())
                val items = list {
                    val snapshot = ItemSnapshot(ItemId(s()), opt(::location), opt(::location), ItemState.valueOf(s()), l(), opt(::l),
                        opt(::checkpoint), list(::failure), list(::s), opt(::digest))
                    WorkItem(snapshot, opt { StagedObject(s(), s(), location(), evidence()) }, opt(::s), opt(::observed), opt(::s),
                        list { StagedObject(s(), s(), location(), evidence()) }.toMutableList(), PublicationDurability.valueOf(s()),
                        if (version >= 2) opt(::observed) else null, if (version >= 2) opt(::observed) else null,
                        if (version >= 3) opt(::binding) else null, if (version >= 3) opt(::evidence) else null,
                        if (version >= 3) b() else false, if (version >= 3) opt(::observed) else null,
                        if (version >= 3) PublicationDurability.valueOf(s()) else PublicationDurability.NOT_CONFIRMED,
                        if (version >= 3) opt { DirectoryFinalMetadata(metadata { PosixMode(n()) }, metadata(::instant), metadata(::principal), metadata(::principal)) } else null,
                        if (version >= 4) opt { PublicationStage(StagedObject(s(), s(), location(), evidence()), PublicationStageDisposition.valueOf(s()), opt(::observed)) } else null,
                        if (version >= 4) opt { StageCleanupState.valueOf(s()) } else null).also { item ->
                        if (version >= 5) {
                            item.snapshot = item.snapshot.copy(observedPathResult = opt(::pathResult))
                            item.observedOutput = opt { ObservedPathOutput(s(), s(), location(), opt(::pathObservation), if (version >= 6) ObservedPathInterpretation.valueOf(s()) else ObservedPathInterpretation.REPORTED_REGULAR_FILE) }
                            item.observedReplacement = opt(::pathSource)
                        }
                        item.observedCreation = if (version >= 6) opt { ObservedCreationPlan(ObservedCreationMethod.valueOf(s()), opt(::l)) }
                            else if (request.observedPathConsent() != null && (request is OperationRequest.Copy || request is OperationRequest.Create)) ObservedCreationPlan(ObservedCreationMethod.SPLIT_FRESH) else null
                        item.observedReplacementPlan = if (version >= 7) opt { ObservedReplacementPlan(ObservedReplacementMethod.valueOf(s()), opt(::l)) }
                            else if (request.observedPathConsent() != null && (request is OperationRequest.Copy || request is OperationRequest.ReplaceContent)) ObservedReplacementPlan(ObservedReplacementMethod.LEGACY_DIRECT) else null
                    }
                }.toMutableList()
                WorkJob(id, request, guarantee, state, items,
                    list { JobConflict(ConflictId(s()), source(), observed(), if (version >= 5) opt(::pathSource) else null) }.toMutableList(), list(::failure).toMutableList(),
                    if (version >= 3) opt(::binding) else null, if (version >= 3) opt(::plan) else null,
                    if (version >= 5) opt(::pathDirectory) else null, if (version >= 5) b() else false)
            }
            val managed = if (version >= 9) boundedList(64, ::managedInput) else emptyList()
            val disposed = if(version>=10) boundedList(4096) {
                val original=managedInput()
                ManagedDisposedHistory(original,ManagedInputDiscardReceipt(original.ref,requireNotNull(original.sha256),requireNotNull(original.sizeBytes),instant(),instant(),original.jobId))
            } else emptyList()
            val effects=if(version>=14)boundedList(100_000,::ioEffect)
                else if(version>=11)boundedList(100_000){remoteEffect().ioRecord()}else emptyList()
            val trees=if(version>=13)boundedList(4096,::managedTree)else emptyList()
            val incomplete=if(version>=15)boundedList(4096,::incompleteTree)else emptyList()
            require(input.available() == 0); require(jobs.map { it.id }.distinct().size == jobs.size)
            validate(jobs)
            require(version >= 7 || jobs.none(::hasV7Facts)) { "New authority in older journal" }
            require(version >= 8 || jobs.none(::hasV8Facts)) { "Parent-risk authority in older journal" }
            JobJournalImage(jobs, managed, disposed, effects,requiresEffects,trees,incomplete).also { it.validate() }
        }
    }
    private val parentRiskChecks = setOf(ObservedPathCheck.DAV_PARENT_SUBSTITUTION_RISK_ACCEPTED, ObservedPathCheck.DAV_PARENT_CREATION_TIME_CHANGED_AFTER_ACK)
    private fun hasV8Facts(job: WorkJob) = job.request.observedPathConsent()?.parentPolicy?.let { it != ObservedParentPolicy.ORIGINAL_FACTS } == true ||
        job.items.any { item -> item.snapshot.observedPathResult?.checks?.any { it in parentRiskChecks } == true }
    private fun hasV7Facts(job: WorkJob): Boolean {
        fun source(s: ObservedPathSource?) = s?.interpretation == ObservedPathInterpretation.SFTP_PATH_RESOLUTION
        return job.request.observedPathConsent()?.let { c -> c.outputInterpretation == ObservedPathInterpretation.SFTP_PATH_RESOLUTION || c.sources.any(::source) } == true ||
            job.conflicts.any { source(it.observedPathDestination) } || job.items.any { item ->
                item.observedCreation?.method == ObservedCreationMethod.OWNED_HANDLE_CREATE_IF_ABSENT ||
                item.observedReplacementPlan?.method == ObservedReplacementMethod.OWNED_HANDLE || source(item.observedReplacement) ||
                item.observedOutput?.interpretation == ObservedPathInterpretation.SFTP_PATH_RESOLUTION ||
                item.snapshot.observedPathResult?.let { result -> source(result.actual) || result.checks.any { it in setOf(
                    ObservedPathCheck.SFTP_PATH_RESOLUTION_ACCEPTED, ObservedPathCheck.SFTP_REQUEST_PATH_ATTRIBUTION,
                    ObservedPathCheck.SFTP_OPEN_HANDLE_REGULAR_FILE_CHECKED, ObservedPathCheck.OWNED_EXCLUSIVE_FILE_CREATE) } } == true
            }
    }
    private fun hasV6Facts(job: WorkJob): Boolean {
        fun source(v: ObservedPathSource?) = v != null && v.interpretation != ObservedPathInterpretation.REPORTED_REGULAR_FILE
        val consent = job.request.observedPathConsent()
        return consent?.let { it.outputInterpretation != ObservedPathInterpretation.REPORTED_REGULAR_FILE || it.sources.any(::source) } == true ||
            job.conflicts.any { source(it.observedPathDestination) } || job.items.any { item ->
                item.observedCreation?.method == ObservedCreationMethod.STREAMED_CREATE_IF_ABSENT || source(item.observedReplacement) ||
                item.observedOutput?.interpretation?.let { it != ObservedPathInterpretation.REPORTED_REGULAR_FILE } == true ||
                item.snapshot.observedPathResult?.let { source(it.actual) || it.streamedBodyBytesWritten != null || it.checks.any { check -> check in setOf(
                    ObservedPathCheck.SMB_NON_REPARSE_DISK_FILE_CHECKED, ObservedPathCheck.DAV_NON_COLLECTION_REPRESENTATION_CHECKED, ObservedPathCheck.SINGLE_REQUEST_CONDITIONAL_CREATE) } } == true
            }
    }
    private fun validate(jobs: List<WorkJob>) {
        require(jobs.size <= 1000 && jobs.map { it.id }.distinct().size == jobs.size)
        for (job in jobs) {
            job.request.validateObservedParentPolicy()
            for (item in job.items) if (item.snapshot.observedPathResult?.checks?.any { it in parentRiskChecks } == true) {
                require(job.request.observedPathConsent()?.parentPolicy == ObservedParentPolicy.DAV_SINGLE_CHILD_CREATION_TIME_RISK)
                require(item.observedCreation?.method == ObservedCreationMethod.STREAMED_CREATE_IF_ABSENT)
            }
            require(job.items.size <= 100_000 && job.items.map { it.snapshot.id }.distinct().size == job.items.size)
            require(job.items.all { it.snapshot.completedBytes >= 0 && (it.snapshot.totalBytes == null || it.snapshot.totalBytes!! >= 0) })
            val observedConsent = job.request.observedPathConsent()
            if (observedConsent != null) {
                require(job.binding == null && job.plan == null)
                require(observedConsent.sources.size <= observedConsent.limits.maxFiles)
                require(observedConsent.sources.all { it.interpretation.accepts(it.location) })
                require(observedConsent.parent?.let { observedConsent.outputInterpretation.accepts(it.location) }
                    ?: (observedConsent.outputInterpretation == ObservedPathInterpretation.REPORTED_REGULAR_FILE))
                if (job.request is OperationRequest.Rename || job.request is OperationRequest.ReplaceContent)
                    require(observedConsent.sources.single().interpretation == observedConsent.outputInterpretation)
                if (job.request is OperationRequest.Delete || job.request is OperationRequest.Rename || job.request is OperationRequest.ReplaceContent)
                    require(observedConsent.sources.none { it.interpretation == ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION })
                for (item in job.items) item.observedCreation?.let { creation ->
                    require(job.request is OperationRequest.Copy || job.request is OperationRequest.Create)
                    if (creation.method == ObservedCreationMethod.STREAMED_CREATE_IF_ABSENT) {
                        require(observedConsent.outputInterpretation == ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION)
                        require(creation.maxPayloadBytes!! <= observedConsent.limits.maxBytes)
                    }
                }
                if (job.request is OperationRequest.Delete || job.request is OperationRequest.Rename)
                    require(observedConsent.sources.none { it.interpretation == ObservedPathInterpretation.SFTP_PATH_RESOLUTION })
                for (item in job.items) {
                    item.observedCreation?.takeIf { it.method == ObservedCreationMethod.OWNED_HANDLE_CREATE_IF_ABSENT }?.let {
                        require(observedConsent.outputInterpretation in setOf(ObservedPathInterpretation.SFTP_PATH_RESOLUTION, ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE))
                        require(it.maxPayloadBytes!! <= observedConsent.limits.maxBytes)
                    }
                    item.observedReplacementPlan?.let {
                        require(job.request is OperationRequest.Copy || job.request is OperationRequest.ReplaceContent)
                        if (it.method == ObservedReplacementMethod.OWNED_HANDLE) {
                            require(observedConsent.outputInterpretation in setOf(ObservedPathInterpretation.SFTP_PATH_RESOLUTION, ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE))
                            require(it.maxPayloadBytes!! <= observedConsent.limits.maxBytes)
                        }
                    }
                }
                val selected = when (val request = job.request) {
                    is OperationRequest.Copy -> { require(request.expectedDestinationDirectory == null && observedConsent.parent?.location == request.destinationDirectory); request.sources }
                    is OperationRequest.Create -> { require(request.expectedParent == null && request.kind == CreationKind.EMPTY_FILE && observedConsent.parent?.location == request.parent); emptyList() }
                    is OperationRequest.Rename -> { require(request.expectedParent == null && observedConsent.parent != null); listOf(request.source) }
                    is OperationRequest.Delete -> { require(request.consent.recursiveScope == null && observedConsent.parent == null); request.consent.sources }
                    is OperationRequest.ReplaceContent -> { require(!request.requireAtomic && observedConsent.parent != null); listOf(request.source) }
                    else -> error("Observed request outside file scope")
                }
                val managedCopy=job.request is OperationRequest.Copy && job.items.singleOrNull()?.editorInput!=null
                if(managedCopy){
                    require(observedConsent.sources.isEmpty()&&selected==listOf(checkNotNull(job.items.single().editorInput).let{SourceObject(it.location,it.evidence)}))
                    require(job.request.destinationRawName!=null)
                }else require(selected == observedConsent.sources.map { SourceObject(it.location, it.expected.evidence) })
                require(selected.map { it.location }.distinct().size == selected.size)
                require(job.items.size == maxOf(1, selected.size))
                require(job.items.map { it.snapshot.source } == if (selected.isEmpty()) listOf(null) else selected.map { it.location })
                job.observedParentProgress?.let { progress ->
                    val original = observedConsent.parent ?: error("Parent progress without chosen parent")
                    require(progress.location == original.location && progress.expected.rawName == original.expected.rawName)
                    require(progress.expected.metadata.type == Metadata.Reported(EntryType.DIRECTORY))
                    require(original.expected.evidence.objectToken == null || progress.expected.evidence.objectToken == original.expected.evidence.objectToken)
                }
                require(job.items.all { it.stage == null && it.publicationStage == null && it.abandoned.isEmpty() && !it.sourceDeleted && it.snapshot.checkpoint?.sourceDeletionConfirmed != true })
            } else require(job.observedParentProgress == null && !job.observedParentRead && job.items.all { it.observedOutput == null && it.observedReplacement == null && it.snapshot.observedPathResult == null && it.observedCreation == null && it.observedReplacementPlan == null })
            for (item in job.items) {
                item.publicationStage?.let { proof ->
                    require(proof.stage == item.stage)
                    val published = item.snapshot.checkpoint?.publishedObject ?: error("Publication proof has no observed destination")
                    require(published.evidence.objectToken == proof.stage.initialEvidence.objectToken && published.evidence.revisionToken != null)
                    require(published.location != proof.stage.location && item.stageCleanup != null)
                    if (item.stageCleanup == StageCleanupState.PENDING) {
                        require(proof.disposition == PublicationStageDisposition.RETAINED_ALIAS)
                        require(proof.observedAlias!!.evidence == published.evidence)
                    }
                }
                require(item.stageCleanup == null || item.publicationStage != null)
            }
            val plan = job.plan ?: continue
            require(job.items.size == plan.nodes.size && plan.nodes.isNotEmpty())
            require(plan.nodes.map { it.source.location }.distinct().size == plan.nodes.size)
            var targetTextUnits=0L
            for ((index, node) in plan.nodes.withIndex()) {
                node.targetMetadata?.let { target ->
                    require(job.request is OperationRequest.Copy && target.nativeIndex == index && target == target.owned{units->
                        targetTextUnits=Math.addExact(targetTextUnits,units);require(targetTextUnits<=8L*1024*1024)
                    })
                    require(node.type in setOf(EntryType.DIRECTORY, EntryType.REGULAR_FILE))
                    require(!target.syntheticDirectory || node.type == EntryType.DIRECTORY)
                }
                node.sourceSha256?.let { hash -> require(node.targetMetadata!=null && node.type==EntryType.REGULAR_FILE && hash.length==64 && hash.all{it in 'a'..'f'||it in '0'..'9'}) }
                require(node.index == index && job.items[index].snapshot.source == node.source.location)
                require(node.rawName.isNotEmpty() && node.rawName !in setOf(".", "..") && '\u0000' !in node.rawName)
                require(node.source.expected.objectToken != null && node.source.expected.revisionToken != null)
                require(node.type in setOf(EntryType.DIRECTORY, EntryType.REGULAR_FILE, EntryType.SYMBOLIC_LINK))
                require((node.type == EntryType.SYMBOLIC_LINK) == (node.linkText != null))
                if (node.parent == null) require(node.root == index) else {
                    require(node.parent in 0 until index && plan.nodes[node.parent].type == EntryType.DIRECTORY)
                    require(node.root == plan.nodes[node.parent].root)
                }
                var depth = 0; var parent = node.parent
                while (parent != null) { depth++; parent = plan.nodes[parent].parent }
                require(depth <= plan.limits.maxDepth)
            }
        }
    }
    private class Out(val output: DataOutputStream, val version: Int) {
        fun incompleteTree(v:ManagedIncompleteTreeRecord){
            s(v.ref.value);s(v.phase.name);s(v.rawRootName);n(v.entriesIncludingRoot);s(v.proofSerial)
            opt(v.acceptedAt,::instant);opt(v.completedAt,::instant)
        }
        fun n(v: Int) = output.writeInt(v)
        fun l(v: Long) = output.writeLong(v)
        fun b(v: Boolean) = output.writeBoolean(v)
        fun s(v: String) { require(v.length <= 1024 * 1024); n(v.length); v.forEach { output.writeChar(it.code) } }
        fun <T> opt(v: T?, write: (T) -> Unit) { b(v != null); if (v != null) write(v) }
        fun <T> list(v: List<T>, write: (T) -> Unit) { n(v.size); v.forEach(write) }
        fun instant(v: Instant) { l(v.epochSecond); n(v.nano) }
        fun <T> metadata(v: Metadata<T>, write: (T) -> Unit) { when (v) {
            is Metadata.Reported -> { n(0); write(v.value) }
            is Metadata.Synthetic -> { n(1); write(v.value); s(v.explanation) }
            is Metadata.Unknown -> { n(2); s(v.reason.name) }
        } }
        fun managedInput(v: ManagedInputRecord) {
            s(v.ref.value); s(v.rawName); l(v.maxBytes); s(v.phase.name)
            opt(v.source, ::source); opt(v.sha256, ::s); opt(v.sizeBytes, ::l); opt(v.jobId) { s(it.value) }
            list(v.reads) { read ->
                s(read.scopeId); s(read.phase.name); l(read.cap); opt(read.readId) { s(it.value) }
                l(read.observedBytes); l(read.readCalls); b(read.eofObserved)
            }
            b(v.futureReadsFrozen); b(v.jobScopeJoined)
            if(version>=10){opt(v.discardAcceptedAt,::instant);opt(v.discardCompletedAt,::instant)}
        }
        fun remoteEffect(v:JobRemoteEffectRecord){
            s(v.unit);s(v.job.value);s(v.item.value);s(v.entry);s(v.backendId);s(v.transportOwner)
            val r=v.request;s(r.kind);location(r.location);opt(r.expected,::evidence);opt(r.offsetBytes,::l)
            opt(r.rawName,::s);opt(r.creationKind){s(it.name)};opt(r.operationId,::s)
            opt(r.stage){s(it.backendId);s(it.operationId);location(it.location);evidence(it.initialEvidence)}
            opt(r.resume){evidence(it.expected);l(it.offset);digest(it.prefixSha256)}
            opt(v.returnedAddress,::location);b(v.localRetirementConfirmed);b(v.executionScopeJoined)
        }
        fun ioEffect(v:JobIoEffectRecord){
            when(val r=v.request){
                is JobRemoteIoRequest->{
                    n(0);s(v.unit);s(v.job.value);s(v.item.value);s(v.entry);s(v.backendId);s(v.transportOwner)
                    s(r.kind);location(r.location);opt(r.expected,::evidence);opt(r.offsetBytes,::l)
                    opt(r.rawName,::s);opt(r.creationKind){s(it.name)};opt(r.operationId,::s)
                    opt(r.stage){s(it.backendId);s(it.operationId);location(it.location);evidence(it.initialEvidence)}
                    opt(r.resume){evidence(it.expected);l(it.offset);digest(it.prefixSha256)}
                    opt(v.returnedAddress,::location);b(v.localRetirementConfirmed);b(v.executionScopeJoined)
                }
                is JobLocalIoRequest->{
                    n(1);s(v.unit);s(v.job.value);s(v.item.value);s(v.entry);s(v.backendId);s(v.transportOwner)
                    s(r.kind);location(r.location);opt(r.expected,::evidence);opt(r.offsetBytes,::l);opt(r.rawName,::s)
                    opt(r.creationKind){s(it.name)};opt(r.operationId,::s)
                    opt(r.stage){s(it.backendId);s(it.operationId);location(it.location);evidence(it.initialEvidence)}
                    opt(r.resume){evidence(it.expected);l(it.offset);digest(it.prefixSha256)}
                    opt(r.parent,::binding)
                    opt(r.destination){when(it){DestinationExpectation.Absent->n(0);is DestinationExpectation.Existing->{n(1);evidence(it.expected)}}}
                    opt(r.guarantee){s(it.name)};opt(r.mode){n(it.bits)};opt(r.uid,::n);opt(r.gid,::n);opt(r.modified,::instant)
                    opt(r.linkTarget){when(it){is LinkTarget.Symbolic->{n(0);s(it.rawTarget)};is LinkTarget.Hard->{n(1);source(it.source)}}}
                    opt(r.published,::source)
                    opt(v.returnedAddress,::location);b(v.localRetirementConfirmed);b(v.executionScopeJoined)
                }
            }
        }
        fun managedTree(v:ManagedTreeRecord) {
            s(v.ref.value);s(v.phase.name);source(v.root);s(v.manifestSha256);n(v.nodeCount);l(v.regularBytes);opt(v.job){s(it.value)}
            list(v.reads){read->n(read.node);val r=read.actual;s(r.scopeId);s(r.phase.name);l(r.cap);opt(r.readId){s(it.value)};l(r.observedBytes);l(r.readCalls);b(r.eofObserved)}
            b(v.futureReadsFrozen);b(v.jobScopeJoined)
            opt(v.discardAcceptedAt,::instant);opt(v.discardCompletedAt,::instant)
        }
        fun evidence(v: ObjectEvidence) { opt(v.objectToken, ::s); opt(v.revisionToken, ::s); metadata(v.sizeBytes, ::l); metadata(v.modified, ::instant) }
        fun location(v: Location) { when (v) {
            is Location.Local -> { n(0); s(v.navigationPath.value) }
            is Location.Document -> { n(1); s(v.documentUri); s(v.grantUri) }
            is Location.Remote -> { n(2); val e = v.endpoint; s(e.id.value); s(e.protocol.name); s(e.host); n(e.port); opt(e.share, ::s); s(v.path.value) }
            is Location.Archive -> { n(3); location(v.container); s(v.memberPath) }
        } }
        fun binding(v: DirectoryBinding) { location(v.anchor.location); s(v.anchor.objectToken); list(v.descendants) { location(it.location); s(it.objectToken) } }
        fun plan(v: RecursivePlan) {
            n(v.limits.maxItems); n(v.limits.maxDepth); l(v.limits.maxBytes); n(v.limits.maxBatch); n(v.limits.maxTextUnits); l(v.knownBytes); n(v.unknownSizes)
            list(v.nodes) { node ->
                n(node.index); opt(node.parent, ::n); n(node.root); source(node.source); s(node.rawName); s(node.type.name)
                metadata(node.mode) { n(it.bits) }; metadata(node.modified, ::instant); opt(node.linkText, ::s); metadata(node.owner, ::principal); metadata(node.group, ::principal)
                if(version>=13){opt(node.targetMetadata,::treeTargetMetadata);opt(node.sourceSha256,::s)}
            }
        }
        fun treeTargetMetadata(v:ManagedTreeTargetMetadata) {
            n(v.nativeIndex);opt(v.archiveLocation,::location);b(v.syntheticDirectory);entryMetadata(v.archiveMetadata)
            b(v.preservePosixMode);b(v.preserveModificationTime);s(v.policy.name)
            list(v.knownSourceLosses){s(it.field.name);s(it.reason.name)}
        }
        fun entryMetadata(v: EntryMetadata) {
            metadata(v.type) { s(it.name) }; metadata(v.mode) { n(it.bits) }; metadata(v.linkCount, ::l)
            metadata(v.owner, ::principal); metadata(v.group, ::principal); metadata(v.sizeBytes, ::l)
            metadata(v.modified, ::instant); metadata(v.accessed, ::instant); metadata(v.changed, ::instant); metadata(v.created, ::instant)
            metadata(v.symlinkTarget, ::s); metadata(v.resolvedLocalPath) { s(it.value) }
            metadata(v.inode) { s(it.toString()) }; metadata(v.device) { s(it.toString()) }
            metadata(v.allocatedBlocks) { l(it.count); l(it.unitBytes) }
        }
        fun pathObservation(v: PathObservation) { s(v.rawName); evidence(v.evidence); entryMetadata(v.metadata) }
        fun pathSource(v: ObservedPathSource) { location(v.location); pathObservation(v.expected); if (version >= 6) s(v.interpretation.name) }
        fun pathDirectory(v: ObservedPathDirectory) { location(v.location); pathObservation(v.expected) }
        fun pathConsent(v: ObservedPathConsent) { list(v.sources, ::pathSource); opt(v.parent, ::pathDirectory); instant(v.acceptedAt)
            n(v.limits.maxFiles); l(v.limits.maxBytes); n(v.limits.maxDirectoryEntries); if (version >= 6) s(v.outputInterpretation.name); if (version >= 8) s(v.parentPolicy.name) }
        fun pathResult(v: ObservedPathResult) { opt(v.actual, ::pathSource); opt(v.parentAfter, ::pathDirectory); list(v.checks) { s(it.name) }
            opt(v.verification) { observed(it.destination); digest(it.digest); l(it.readBackBytes) }; s(v.durability.name); l(v.observedReadBytes); if (version >= 6) opt(v.streamedBodyBytesWritten, ::l) }
        fun source(v: SourceObject) { location(v.location); evidence(v.expected) }
        fun principal(v: Principal) { opt(v.numericId, ::l); opt(v.name, ::s) }
        fun link(v: LinkTarget) { when (v) {
            is LinkTarget.Symbolic -> { n(0); s(v.rawTarget) }
            is LinkTarget.Hard -> { n(1); source(v.source) }
        } }
        fun observed(v: ObservedObject) { location(v.location); evidence(v.evidence) }
        fun digest(v: Digest) { s(v.algorithm.name); s(v.hex) }
        fun failure(v: Failure) { s(v.code.name); s(v.message); opt(v.location, ::location) }
        fun options(v: TransferOptions) { s(v.copyVerification.name); b(v.preserveModificationTime); b(v.preservePosixMode) }
        fun request(v: OperationRequest) { when (v) {
            is OperationRequest.Create -> { n(0); location(v.parent); s(v.rawName); s(v.kind.name); opt(v.expectedParent, ::binding) }
            is OperationRequest.Checksum -> { n(1); list(v.sources, ::source); s(v.algorithm.name) }
            is OperationRequest.Copy -> { n(2); list(v.sources, ::source); location(v.destinationDirectory); options(v.options); opt(v.expectedDestinationDirectory, ::binding); if(version>=12)opt(v.destinationRawName,::s) }
            is OperationRequest.Move -> { n(3); list(v.sources, ::source); location(v.destinationDirectory); options(v.options); opt(v.expectedDestinationDirectory, ::binding) }
            is OperationRequest.Rename -> { n(4); source(v.source); s(v.newRawName); opt(v.expectedParent, ::binding) }
            is OperationRequest.Delete -> { n(5); list(v.consent.sources, ::source); instant(v.consent.confirmedAt); opt(v.consent.recursiveScope) { list(it, ::source) } }
            is OperationRequest.SetMode -> { n(6); source(v.source); n(v.mode.bits) }
            is OperationRequest.SetOwner -> { n(7); source(v.source); opt(v.owner, ::principal); opt(v.group, ::principal) }
            is OperationRequest.CreateLink -> { n(8); location(v.parent); s(v.rawName); link(v.target); opt(v.expectedParent, ::binding) }
            is OperationRequest.ReplaceContent -> { n(9); source(v.source); location(v.stagedContent); b(v.requireAtomic) }
        }; if (version >= 5) opt(v.observedPathConsent(), ::pathConsent) }
        fun checkpoint(v: TransferCheckpoint) {
            s(v.itemId.value); observed(v.source); opt(v.destinationBefore, ::observed); opt(v.stagingObject, ::observed)
            l(v.retainedBytes); opt(v.retainedPrefixDigest, ::digest); s(v.phase.name)
            list(v.journal) { s(it.phase.name); instant(it.startedAt); opt(it.completedAt, ::instant) }
            opt(v.verification) { observed(it.destination); digest(it.digest); l(it.readBackBytes) }
            opt(v.publishedObject, ::observed); b(v.sourceDeletionConfirmed)
        }
    }
    private class In(val input: DataInputStream) {
        fun incompleteTree()=ManagedIncompleteTreeRecord(ManagedIncompleteTreeRef(s()),ManagedIncompleteTreePhase.valueOf(s()),s(),n(),s(),opt(::instant),opt(::instant))
        fun managedTree():ManagedTreeRecord = ManagedTreeRecord(ManagedTreeRef(s()),ManagedTreePhase.valueOf(s()),source(),s(),n(),l(),opt{JobId(s())},
            boundedList(40_000){ManagedTreeReadRecord(n(),ManagedReadRecord(s(),ManagedReadPhase.valueOf(s()),l(),opt{StrictReadId(s())},l(),l(),b()))},b(),b(),opt(::instant),opt(::instant))
        var version: Int = 0
        fun n() = input.readInt()
        fun l() = input.readLong()
        fun b() = if(version>=10)flag()else input.readBoolean()
        fun s(): String { val size = n(); require(size in 0..(1024 * 1024) && size <= input.available() / 2); return CharArray(size) { input.readChar() }.concatToString() }
        fun <T> opt(read: () -> T): T? = if (b()) read() else null
        fun <T> list(read: () -> T): List<T> { val count = n(); require(count in 0..100_000); return List(count) { read() } }
        fun flag(): Boolean = when (val byte = input.readUnsignedByte()) { 0 -> false; 1 -> true; else -> error("Noncanonical managed boolean: $byte") }
        fun <T> boundedList(max: Int, read: () -> T): List<T> { val count = n(); require(count in 0..max); return List(count) { read() } }
        fun managedInput() = ManagedInputRecord(ManagedInputRef(s()), s(), l(), ManagedInputPhase.valueOf(s()),
            opt(::source), opt(::s), opt(::l), opt { JobId(s()) }, boundedList(64) {
                ManagedReadRecord(s(), ManagedReadPhase.valueOf(s()), l(), opt { StrictReadId(s()) }, l(), l(), flag())
            }, flag(), flag(), if(version>=10)opt(::instant)else null, if(version>=10)opt(::instant)else null)
        fun instant() = Instant.ofEpochSecond(l(), n().toLong())
        fun <T> metadata(read: () -> T): Metadata<T> = when (n()) {
            0 -> Metadata.Reported(read()); 1 -> Metadata.Synthetic(read(), s()); 2 -> Metadata.Unknown(UnknownReason.valueOf(s())); else -> error("Invalid metadata")
        }
        fun remoteEffect():JobRemoteEffectRecord{
            val unit=s();val job=JobId(s());val item=ItemId(s());val entry=s();val backend=s();val owner=s()
            val request=JobRemoteIoRequest(s(),location() as Location.Remote,opt(::evidence),opt(::l),opt(::s),opt{CreationKind.valueOf(s())},opt(::s),
                opt{StagedObject(s(),s(),location(),evidence())},opt{ResumePoint(evidence(),l(),digest())}).owned()
            return JobRemoteEffectRecord(unit,job,item,entry,backend,owner,request,opt{location() as Location.Remote},flag(),flag()).owned()
        }
        fun ioEffect():JobIoEffectRecord=when(n()){
            0->{
                val unit=s();val job=JobId(s());val item=ItemId(s());val entry=s();val backend=s();val owner=s()
                val request=JobRemoteIoRequest(s(),location() as Location.Remote,opt(::evidence),opt(::l),opt(::s),opt{CreationKind.valueOf(s())},opt(::s),
                    opt{StagedObject(s(),s(),location(),evidence())},opt{ResumePoint(evidence(),l(),digest())}).owned()
                JobIoEffectRecord(unit,job,item,entry,backend,owner,request,opt(::location),flag(),flag()).owned()
            }
            1->{
                val unit=s();val job=JobId(s());val item=ItemId(s());val entry=s();val backend=s();val owner=s()
                val kind=s();val at=location() as Location.Local;val expected=opt(::evidence);val offset=opt(::l);val name=opt(::s)
                val creation=opt{CreationKind.valueOf(s())};val operation=opt(::s)
                val stage=opt{StagedObject(s(),s(),location(),evidence())};val resume=opt{ResumePoint(evidence(),l(),digest())}
                val parent=opt(::binding);val destination=opt{when(n()){0->DestinationExpectation.Absent;1->DestinationExpectation.Existing(evidence());else->error("Invalid destination expectation")}}
                val guarantee=opt{MutationGuarantee.valueOf(s())};val mode=opt{PosixMode(n())};val uid=opt(::n);val gid=opt(::n);val modified=opt(::instant)
                val link=opt{when(n()){0->LinkTarget.Symbolic(s());1->LinkTarget.Hard(source());else->error("Invalid Local link target")}}
                val published=opt(::source)
                val request=JobLocalIoRequest(kind,at,expected,offset,name,creation,operation,stage,resume,parent,destination,guarantee,mode,uid,gid,modified,link,published).owned()
                JobIoEffectRecord(unit,job,item,entry,backend,owner,request,opt(::location),flag(),flag()).owned()
            }
            else->error("Invalid IO effect request family")
        }
        fun evidence() = ObjectEvidence(opt(::s), opt(::s), metadata(::l), metadata(::instant))
        fun location(): Location = locationAt(0)
        fun locationAt(depth: Int): Location { require(depth < 16); return when (n()) {
            0 -> Location.Local(AbsolutePath(s()))
            1 -> Location.Document(s(), s())
            2 -> Location.Remote(RemoteEndpoint(EndpointId(s()), RemoteProtocol.valueOf(s()), s(), n(), opt(::s)), AbsolutePath(s()))
            3 -> Location.Archive(locationAt(depth + 1), s())
            else -> error("Invalid location")
        } }
        fun binding() = DirectoryBinding(DirectoryIdentity(location(), s()), list { DirectoryIdentity(location(), s()) })
        fun plan(): RecursivePlan {
            val limits = RecursiveJobLimits(n(), n(), l(), n(), n()); val bytes = l(); val unknown = n()
            val nodes = list { PlannedNode(n(), opt(::n), n(), source(), s(), EntryType.valueOf(s()), metadata { PosixMode(n()) }, metadata(::instant), opt(::s), metadata(::principal), metadata(::principal),if(version>=13)opt(::treeTargetMetadata)else null,if(version>=13)opt(::s)else null) }
            require(nodes.size <= limits.maxItems && bytes in 0..limits.maxBytes && unknown in 0..nodes.size)
            nodes.forEachIndexed { index, node -> require(node.index == index && (node.parent == null || node.parent in 0 until index) && node.root in 0..index) }
            return RecursivePlan(nodes, limits, bytes, unknown)
        }
        fun treeTargetMetadata():ManagedTreeTargetMetadata {
            val index=n();val origin=opt(::location);require(origin==null||origin is Location.Archive)
            return ManagedTreeTargetMetadata(index,origin as Location.Archive?,b(),entryMetadata(),b(),b(),
                ManagedTreeMetadataPolicy.valueOf(s()),boundedList(2){ManagedTreeMetadataLoss(ManagedTreeMetadataField.valueOf(s()),ManagedTreeSourceLoss.valueOf(s()))}).owned()
        }
        fun entryMetadata() = EntryMetadata(metadata { EntryType.valueOf(s()) }, metadata { PosixMode(n()) }, metadata(::l),
            metadata(::principal), metadata(::principal), metadata(::l), metadata(::instant), metadata(::instant), metadata(::instant), metadata(::instant),
            metadata(::s), metadata { AbsolutePath(s()) }, metadata { java.math.BigInteger(s()) }, metadata { java.math.BigInteger(s()) },
            metadata { BlockCount(l(), l()) })
        fun pathObservation() = PathObservation(s(), evidence(), entryMetadata())
        fun pathSource() = ObservedPathSource(location(), pathObservation(), if (version >= 6) ObservedPathInterpretation.valueOf(s()) else ObservedPathInterpretation.REPORTED_REGULAR_FILE)
        fun pathDirectory() = ObservedPathDirectory(location(), pathObservation())
        fun pathConsent() = ObservedPathConsent(list(::pathSource), opt(::pathDirectory), instant(), ObservedPathLimits(n(), l(), n()), if (version >= 6) ObservedPathInterpretation.valueOf(s()) else ObservedPathInterpretation.REPORTED_REGULAR_FILE, if (version >= 8) ObservedParentPolicy.valueOf(s()) else ObservedParentPolicy.ORIGINAL_FACTS)
        fun pathResult() = ObservedPathResult(opt(::pathSource), opt(::pathDirectory), list { ObservedPathCheck.valueOf(s()) },
            opt { VerificationReceipt(observed(), digest(), l()) }, ObservedPathDurability.valueOf(s()), l(), if (version >= 6) opt(::l) else null)
        fun source() = SourceObject(location(), evidence())
        fun principal() = Principal(opt(::l), opt(::s))
        fun link(): LinkTarget = when (n()) {
            0 -> LinkTarget.Symbolic(s()); 1 -> LinkTarget.Hard(source()); else -> error("Invalid link target")
        }
        fun observed() = ObservedObject(location(), evidence())
        fun digest() = Digest(ChecksumAlgorithm.valueOf(s()), s())
        fun failure() = Failure(FailureCode.valueOf(s()), s(), opt { location() })
        fun options() = TransferOptions(CopyVerification.valueOf(s()), b(), b())
        fun request(version: Int): OperationRequest { val request = when (n()) {
            0 -> OperationRequest.Create(location(), s(), CreationKind.valueOf(s()), if (version >= 3) opt(::binding) else null)
            1 -> OperationRequest.Checksum(list(::source), ChecksumAlgorithm.valueOf(s()))
            2 -> OperationRequest.Copy(list(::source), location(), options(), if (version >= 3) opt(::binding) else null, destinationRawName = if(version>=12)opt(::s)else null)
            3 -> OperationRequest.Move(list(::source), location(), options(), if (version >= 3) opt(::binding) else null)
            4 -> OperationRequest.Rename(source(), s(), if (version >= 3) opt(::binding) else null)
            5 -> OperationRequest.Delete(PermanentDeletionConsent(list(::source), instant(), if (version >= 3) opt { list(::source) } else null))
            6 -> OperationRequest.SetMode(source(), PosixMode(n()))
            7 -> OperationRequest.SetOwner(source(), opt(::principal), opt(::principal))
            8 -> OperationRequest.CreateLink(location(), s(), link(), if (version >= 3) opt(::binding) else null)
            9 -> OperationRequest.ReplaceContent(source(), location(), b())
            else -> error("Invalid request")
        }
            val consent = if (version >= 5) opt(::pathConsent) else null
            if (consent == null) return request
            return when (request) {
                is OperationRequest.Copy -> request.copy(observedPath = consent)
                is OperationRequest.Create -> request.copy(observedPath = consent)
                is OperationRequest.Rename -> request.copy(observedPath = consent)
                is OperationRequest.Delete -> request.copy(observedPath = consent)
                is OperationRequest.ReplaceContent -> request.copy(observedPath = consent)
                else -> error("Observed consent on unsupported request")
            }
        }
        fun checkpoint() = TransferCheckpoint(ItemId(s()), observed(), opt(::observed), opt(::observed), l(), opt(::digest), TransferPhase.valueOf(s()),
            list { PhaseRecord(TransferPhase.valueOf(s()), instant(), opt(::instant)) },
            opt { VerificationReceipt(observed(), digest(), l()) }, opt(::observed), b())
    }
}
