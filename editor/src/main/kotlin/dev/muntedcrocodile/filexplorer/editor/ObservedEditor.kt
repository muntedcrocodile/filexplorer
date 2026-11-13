package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import java.util.UUID

/** Immutable original opening choice and actual completed, non-snapshot read. New evidence
 * appearing later never promotes this draft into the strong editor mode. */
data class ObservedDraftOrigin(val read: ObservedReadReceipt, val operative: ObservedPathSource? = null) {
    init {
        require(read.request.maxObservedBytes > 0 && read.request.offsetBytes == 0L)
        require(read.request.source.location !is Location.Archive && read.request.source.interpretation.accepts(read.request.source.location))
        require(read.eofObserved)
        require(read.checks.containsAll(listOf(ObservedReadCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_READ,
            ObservedReadCheck.ACTUAL_ELIGIBILITY_ON_OWNED_READER,
            ObservedReadCheck.ORIGINAL_AVAILABLE_FACTS_AFTER_READ)))
        val before = requireNotNull(read.before); val after = requireNotNull(read.after)
        require(observedPathMismatch(before, read.request.source) == null)
        require(observedPathMismatch(after, read.request.source,
            afterRead = ObservedReadCheck.READ_ACCESS_TIME_MAY_CHANGE in read.checks) == null)
        if (operative != null) {
            require(operative.location == read.request.source.location && operative.interpretation == read.request.source.interpretation)
            require(read.request.source.expected.evidence.revisionToken == null || operative.expected.evidence.revisionToken != null) {
                "Own write cannot erase an originally available revision expectation"
            }
            require(observedWriteResultMismatch(DirectoryEntry(operative.location, operative.expected.rawName, operative.expected.metadata, operative.expected.evidence), read.request.source) == null)
            ObservedReadRequest(operative,read.request.acceptedAt,1).owned()
        }
        require(if (read.request.source.interpretation == ObservedPathInterpretation.REPORTED_REGULAR_FILE)
            before.metadata.type == Metadata.Reported(EntryType.REGULAR_FILE) && after.metadata.type == Metadata.Reported(EntryType.REGULAR_FILE)
        else before.metadata.type.valueOrNull() == EntryType.REGULAR_FILE && after.metadata.type.valueOrNull() == EntryType.REGULAR_FILE)
    }
    /** Only own-read access time advances here; original request and supplied tokens survive.
     * This is a separate operative check baseline, never replacement opening authority. */
    val afterOwnRead: ObservedPathSource get() {
        val original = read.request.source
        return if (ObservedReadCheck.READ_ACCESS_TIME_MAY_CHANGE !in read.checks) original
        else original.copy(expected = original.expected.copy(metadata = original.expected.metadata.copy(accessed = read.after!!.metadata.accessed)))
    }
    val currentSource: ObservedPathSource get() = operative ?: afterOwnRead
    override fun toString() = "ObservedDraftOrigin(nonSnapshot=true, bytes=${read.observedBytes})"
}

@JvmInline value class EditorReadHandle(val value: String) { init { require(UUID.fromString(value).toString() == value) } }
/** Memory custody of an ACTUAL reader, not a durable recovery or remote termination claim. */
data class EditorReadAttention(val handle: EditorReadHandle, val reader: ObservedReadSnapshot?, val failure: Failure?) {
    override fun toString() = "EditorReadAttention(handle=$handle, state=${reader?.state})"
}

/** Exact explicit per-save choice, separate from non-atomic SavePolicy and the immutable
 * original opening. Owned before suspension; no source/interpretation refresh or token removal. */
class ObservedSaveAuthorization private constructor(val readId: ObservedReadId,
    val consent: ObservedPathConsent, val inputSource: SourceObject) {
    companion object {
        fun owned(readId: ObservedReadId, consent: ObservedPathConsent, inputSource: SourceObject): ObservedSaveAuthorization {
            val frozen = freezeConsent(consent)
            require(inputSource.location is Location.Local && !inputSource.expected.objectToken.isNullOrBlank() && !inputSource.expected.revisionToken.isNullOrBlank())
            val input = boundSource(ObservedPathSource(inputSource.location, PathObservation("private-input",inputSource.expected,EntryMetadata())), consent.acceptedAt)
            return ObservedSaveAuthorization(readId, frozen,
                SourceObject(input.location, input.expected.evidence))
        }
        internal fun freezeConsent(consent: ObservedPathConsent): ObservedPathConsent {
            val iterator = consent.sources.iterator(); require(iterator.hasNext()); val first = iterator.next(); require(!iterator.hasNext())
            val chosen = boundSource(first, consent.acceptedAt); val parent = requireNotNull(consent.parent)
            val p = boundSource(ObservedPathSource(parent.location, parent.expected), consent.acceptedAt)
            require(chosen.interpretation == consent.outputInterpretation && chosen.interpretation.accepts(chosen.location))
            return consent.copy(sources = java.util.Collections.singletonList(chosen), parent = ObservedPathDirectory(p.location,p.expected))
        }
        private fun boundSource(value: ObservedPathSource, at: java.time.Instant) = ObservedReadRequest(value,at,1).owned().source
    }
    override fun equals(other: Any?) = other is ObservedSaveAuthorization && readId == other.readId && consent == other.consent && inputSource == other.inputSource
    override fun hashCode() = listOf(readId,consent,inputSource).hashCode()
    override fun toString() = "ObservedSaveAuthorization(read=$readId, nonAtomic=true)"
}

/** Process-issued preparation only. The durable draft/input remain authoritative if this return
 * is discarded. It never auto-submits, selects CHECKED or promises an actual queue record. */
class PreparedObservedSave internal constructor(internal val issuer: Any, val token: String,
    val draft: DraftId, val request: OperationRequest.ReplaceContent, val inputSource: SourceObject,
    internal val attempt: SaveAttempt, internal val managedInput: PreparedManagedInput?,
    private val originalFiles: FileWorkspace) {
    internal val used = java.util.concurrent.atomic.AtomicBoolean(false)
    internal val gatewayEntered = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile internal var committed = false
    @Volatile internal var gatewayActive = false
    private val originalSubmitEntered = java.util.concurrent.atomic.AtomicBoolean(false)
    val draftRevision:Long get()=attempt.draftRevision
    val inputId:String get()=attempt.input.id
    val inputBytes:Long get()=attempt.input.bytes
    val inputDigest:Digest get()=attempt.input.digest
    val policy:SavePolicy get()=attempt.policy
    /** Own service only; copied request/read consumers are NOT excluded by this fact. */
    val wasAttemptedByService:Boolean get()=used.get()
    /** Executes only from this preparation's actual service admission callback. The App
     * places its original invocation witness around this call, never a copied request. */
    suspend fun submitOriginalInput(files: FileWorkspace, exactRequest: OperationRequest.ReplaceContent): Outcome<JobId> {
        if (!committed || !used.get() || !gatewayEntered.get() || !gatewayActive || files !== originalFiles || exactRequest != request)
            return Outcome.Failed(Failure(FailureCode.CHANGED, "Original editor service admission is not active"))
        if (!originalSubmitEntered.compareAndSet(false,true))
            return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Original editor input submission already attempted"))
        return managedInput?.let { files.submitManagedInput(request, it) } ?: files.submit(request)
    }
    override fun toString() = "PreparedObservedSave(token=$token, draft=$draft)"
}
