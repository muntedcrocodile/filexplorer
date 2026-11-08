package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import java.io.*
import java.time.Instant
import java.security.MessageDigest

internal data class WorkItem(var snapshot: ItemSnapshot, var stage: StagedObject? = null,
    var name: String? = null, var replacement: ObservedObject? = null, var intent: String? = null,
    val abandoned: MutableList<StagedObject> = mutableListOf(), var durability: PublicationDurability = PublicationDurability.NOT_CONFIRMED,
    var result: ObservedObject? = null, var editorInput: ObservedObject? = null)
internal data class WorkJob(val id: JobId, val request: OperationRequest, val guarantee: MutationGuarantee,
    var state: JobState, val items: MutableList<WorkItem>, val conflicts: MutableList<JobConflict> = mutableListOf(),
    val failures: MutableList<Failure> = mutableListOf()) {
    fun snapshot() = JobSnapshot(id, request, state, items.map { it.snapshot }, conflicts.toList(), failures.toList())
}

/** Versioned bounded binary records with a checksum. No Java object deserialization or display-address parsing. */
internal object JournalCodec {
    fun encode(jobs: List<WorkJob>): ByteArray {
        val payload = ByteArrayOutputStream().also { bytes -> Out(DataOutputStream(bytes)).apply {
            n(2); list(jobs) { job ->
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
                }
                list(job.conflicts) { s(it.id.value); source(it.source); observed(it.destination) }
                list(job.failures, ::failure)
            }
        } }.toByteArray()
        require(payload.size <= 64 * 1024 * 1024 - 32) { "Job journal size limit reached" }
        return MessageDigest.getInstance("SHA-256").digest(payload) + payload
    }
    fun decode(bytes: ByteArray): List<WorkJob> {
        require(bytes.size in 36..(64 * 1024 * 1024)) { "Invalid journal length" }
        val payload = bytes.copyOfRange(32, bytes.size)
        require(MessageDigest.isEqual(bytes.copyOfRange(0, 32), MessageDigest.getInstance("SHA-256").digest(payload))) { "Corrupt job journal" }
        return In(DataInputStream(ByteArrayInputStream(payload))).run {
            val version = n()
            require(version in 1..2) { "Unsupported journal version" }
            val jobs = list {
                val id = JobId(s()); val request = request(); val guarantee = MutationGuarantee.valueOf(s()); val state = JobState.valueOf(s())
                val items = list {
                    val snapshot = ItemSnapshot(ItemId(s()), opt(::location), opt(::location), ItemState.valueOf(s()), l(), opt(::l),
                        opt(::checkpoint), list(::failure), list(::s), opt(::digest))
                    WorkItem(snapshot, opt { StagedObject(s(), s(), location(), evidence()) }, opt(::s), opt(::observed), opt(::s),
                        list { StagedObject(s(), s(), location(), evidence()) }.toMutableList(), PublicationDurability.valueOf(s()),
                        if (version >= 2) opt(::observed) else null, if (version >= 2) opt(::observed) else null)
                }.toMutableList()
                WorkJob(id, request, guarantee, state, items,
                    list { JobConflict(ConflictId(s()), source(), observed()) }.toMutableList(), list(::failure).toMutableList())
            }
            require(input.available() == 0); require(jobs.map { it.id }.distinct().size == jobs.size)
            jobs
        }
    }
    private class Out(val output: DataOutputStream) {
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
        fun evidence(v: ObjectEvidence) { opt(v.objectToken, ::s); opt(v.revisionToken, ::s); metadata(v.sizeBytes, ::l); metadata(v.modified, ::instant) }
        fun location(v: Location) { when (v) {
            is Location.Local -> { n(0); s(v.navigationPath.value) }
            is Location.Document -> { n(1); s(v.documentUri); s(v.grantUri) }
            is Location.Remote -> { n(2); val e = v.endpoint; s(e.id.value); s(e.protocol.name); s(e.host); n(e.port); opt(e.share, ::s); s(v.path.value) }
            is Location.Archive -> { n(3); location(v.container); s(v.memberPath) }
        } }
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
            is OperationRequest.Create -> { n(0); location(v.parent); s(v.rawName); s(v.kind.name) }
            is OperationRequest.Checksum -> { n(1); list(v.sources, ::source); s(v.algorithm.name) }
            is OperationRequest.Copy -> { n(2); list(v.sources, ::source); location(v.destinationDirectory); options(v.options) }
            is OperationRequest.Move -> { n(3); list(v.sources, ::source); location(v.destinationDirectory); options(v.options) }
            is OperationRequest.Rename -> { n(4); source(v.source); s(v.newRawName) }
            is OperationRequest.Delete -> { n(5); list(v.consent.sources, ::source); instant(v.consent.confirmedAt) }
            is OperationRequest.SetMode -> { n(6); source(v.source); n(v.mode.bits) }
            is OperationRequest.SetOwner -> { n(7); source(v.source); opt(v.owner, ::principal); opt(v.group, ::principal) }
            is OperationRequest.CreateLink -> { n(8); location(v.parent); s(v.rawName); link(v.target) }
            is OperationRequest.ReplaceContent -> { n(9); source(v.source); location(v.stagedContent); b(v.requireAtomic) }
        } }
        fun checkpoint(v: TransferCheckpoint) {
            s(v.itemId.value); observed(v.source); opt(v.destinationBefore, ::observed); opt(v.stagingObject, ::observed)
            l(v.retainedBytes); opt(v.retainedPrefixDigest, ::digest); s(v.phase.name)
            list(v.journal) { s(it.phase.name); instant(it.startedAt); opt(it.completedAt, ::instant) }
            opt(v.verification) { observed(it.destination); digest(it.digest); l(it.readBackBytes) }
            opt(v.publishedObject, ::observed); b(v.sourceDeletionConfirmed)
        }
    }
    private class In(val input: DataInputStream) {
        fun n() = input.readInt()
        fun l() = input.readLong()
        fun b() = input.readBoolean()
        fun s(): String { val size = n(); require(size in 0..(1024 * 1024)); return CharArray(size) { input.readChar() }.concatToString() }
        fun <T> opt(read: () -> T): T? = if (b()) read() else null
        fun <T> list(read: () -> T): List<T> { val count = n(); require(count in 0..100_000); return List(count) { read() } }
        fun instant() = Instant.ofEpochSecond(l(), n().toLong())
        fun <T> metadata(read: () -> T): Metadata<T> = when (n()) {
            0 -> Metadata.Reported(read()); 1 -> Metadata.Synthetic(read(), s()); 2 -> Metadata.Unknown(UnknownReason.valueOf(s())); else -> error("Invalid metadata")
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
        fun source() = SourceObject(location(), evidence())
        fun principal() = Principal(opt(::l), opt(::s))
        fun link(): LinkTarget = when (n()) {
            0 -> LinkTarget.Symbolic(s()); 1 -> LinkTarget.Hard(source()); else -> error("Invalid link target")
        }
        fun observed() = ObservedObject(location(), evidence())
        fun digest() = Digest(ChecksumAlgorithm.valueOf(s()), s())
        fun failure() = Failure(FailureCode.valueOf(s()), s(), opt { location() })
        fun options() = TransferOptions(CopyVerification.valueOf(s()), b(), b())
        fun request(): OperationRequest = when (n()) {
            0 -> OperationRequest.Create(location(), s(), CreationKind.valueOf(s()))
            1 -> OperationRequest.Checksum(list(::source), ChecksumAlgorithm.valueOf(s()))
            2 -> OperationRequest.Copy(list(::source), location(), options())
            3 -> OperationRequest.Move(list(::source), location(), options())
            4 -> OperationRequest.Rename(source(), s())
            5 -> OperationRequest.Delete(PermanentDeletionConsent(list(::source), instant()))
            6 -> OperationRequest.SetMode(source(), PosixMode(n()))
            7 -> OperationRequest.SetOwner(source(), opt(::principal), opt(::principal))
            8 -> OperationRequest.CreateLink(location(), s(), link())
            9 -> OperationRequest.ReplaceContent(source(), location(), b())
            else -> error("Invalid request")
        }
        fun checkpoint() = TransferCheckpoint(ItemId(s()), observed(), opt(::observed), opt(::observed), l(), opt(::digest), TransferPhase.valueOf(s()),
            list { PhaseRecord(TransferPhase.valueOf(s()), instant(), opt(::instant)) },
            opt { VerificationReceipt(observed(), digest(), l()) }, opt(::observed), b())
    }
}
