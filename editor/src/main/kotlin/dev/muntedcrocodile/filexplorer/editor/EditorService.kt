package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.util.UUID

sealed interface OpenedDocument {
    data class Editable(val id: DraftId) : OpenedDocument
    data class ReadOnly(val reason: ReadOnlyReason, val viewer: StreamedViewer) : OpenedDocument
}
enum class ReadOnlyReason { NOT_REGULAR, TOO_LARGE, BINARY, INVALID_ENCODING, WEAK_EVIDENCE }
data class EditorSnapshot(val id: DraftId, val source: ObservedObject, val text: String, val format: TextFormat,
    val revision: Long, val dirty: Boolean, val canUndo: Boolean, val canRedo: Boolean,
    val historyLimited: Boolean, val save: SaveAttempt?, val observedOrigin: ObservedDraftOrigin? = null) {
    override fun toString() = "EditorSnapshot(id=$id, revision=$revision, dirty=$dirty)"
}
enum class SaveAvailability { AVAILABLE_WITH_EXPLICIT_RISK, EXPLICIT_WEAKER_CHOICE_REQUIRED, UNAVAILABLE }
data class SaveCapability(val availability: SaveAvailability, val reason: String)
data class LineSegment(val line: Long, val column: Int, val text: String, val newline: String?, val continued: Boolean) {
    override fun toString() = "LineSegment(line=$line, column=$column, length=${text.length}, continued=$continued)"
}
enum class Newline(val raw: String) { LF("\n"), CRLF("\r\n"), CR("\r") }

/** Non-UI editor. All operated-on content uses FileWorkspace; DraftStore is private app state.
 * One service per store; methods serialize commits and never resubmit an uncertain save. */
class EditorService private constructor(private val workspace: FileWorkspace, private val store: DraftStore,
    private val limits: EditorLimits,private val preparationRoute:PreparationRoute) {
    constructor(workspace:FileWorkspace,store:DraftStore,limits:EditorLimits=EditorLimits()):
        this(workspace,store,limits,PreparationRoute.LEGACY)
    private enum class PreparationRoute { LEGACY, RESERVED }
    companion object {
        /** Explicit algorithm selection, never a Native/graph/admission proof.
         * The original App factory must supply its SAME registered store/view. */
        fun withOwnedInputReservations(workspace:FileWorkspace,store:DraftStore,limits:EditorLimits=EditorLimits())=
            EditorService(workspace,store,limits,PreparationRoute.RESERVED)
    }
    private val mutex = Mutex()
    private val indexes = mutableMapOf<DraftId, Pair<Long, LineIndex>>()
    private class ReadCustody(val handle: EditorReadHandle, val request: ObservedReadRequest) {
        @Volatile var reader: OwnedObservedRead? = null
        @Volatile var failure: Failure? = null
        @Volatile var operation: Job? = null
    }
    private val ownedReads = java.util.concurrent.ConcurrentHashMap<EditorReadHandle, ReadCustody>()
    private val readLifecycleLock = Any()
    private val viewerCustody=OwnedObservedViewers(workspace)
    private val saveIssuer = Any()
    private val preparedObserved = java.util.concurrent.ConcurrentHashMap<String, PreparedObservedSave>()
    private val ownedInputs = java.util.concurrent.ConcurrentHashMap<String, OwnedEditorInput>()
    private val strongInputs = java.util.concurrent.ConcurrentHashMap<String, String>()
    private class InputPreparationContext(record:DraftRecord,val policy:SavePolicy,val expectedBytes:Long,
        val expectedDigest:Digest,val observedConsent:ObservedPathConsent?=null) {
        val draft=record.id
        val revision=record.revision
        val source=SourceObject(record.source.location,record.source.evidence)
        val observedOpening=record.observedOrigin?.read
        var stageReturned=false
        var recoveredInput:PrivateEditorInput?=null
        var recoveredAuthority:EditorInputAuthority?=null
        var qualificationPublished=false // Guarded by stagingLock; positive private ledger/commit ACK only.
        var explicitReservation=false
        var unstartedSettlementAttempted=false
        var unstartedSettlement:OwnedEditorInputUnstartedSettlement?=null
    }
    private val stagingLock=Any()
    private var stagingStopped=false
    private val inputContexts=java.util.concurrent.ConcurrentHashMap<String,InputPreparationContext>()
    private val recoveredInputs=java.util.concurrent.ConcurrentHashMap<String,String>()
    /** Negative admission fence ONLY. Decline leaves this actual service usable;
     * success never asserts resource closure, consumer settlement or graph coverage. */
    fun beginRetirement():Outcome<Unit> {
        if(EditorInputProducerContext.onThread()!=null)return Outcome.Failed(Failure(FailureCode.CONFLICT,"Editor producer cannot retire its own service"))
        return synchronized(stagingLock) {
            if(inputContexts.values.any{!it.qualificationPublished})
                Outcome.Failed(Failure(FailureCode.CONFLICT,"Original unqualified editor preparation must settle before retirement"))
            else { stagingStopped=true;Outcome.Success(Unit) }
        }
    }
    private fun reserveInputContext(token:String,context:InputPreparationContext)=synchronized(stagingLock){
        if(stagingStopped)fail(FailureCode.CONFLICT,"Original editor staging admission is stopped")
        if(inputContexts.size>=64)fail(FailureCode.UNSUPPORTED,"Retained editor preparation capacity is full")
        check(inputContexts.putIfAbsent(token,context)==null)
    }
    private fun acknowledgeInputContext(token:String,context:InputPreparationContext)=synchronized(stagingLock){
        check(inputContexts[token]===context);context.qualificationPublished=true
    }
    private fun retireInputContext(token:String)=synchronized(stagingLock){inputContexts.remove(token)}
    private val inputFailures = java.util.concurrent.ConcurrentHashMap<String, Failure>()
    private val inputReviews = linkedMapOf<String, PrivateInputDispositionReview>()
    @Volatile private var unusable = false
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
    private suspend fun <T> operation(action: suspend () -> T): Outcome<T> {
        if(currentCoroutineContext()[EditorInputProducerContext]!=null||EditorInputProducerContext.onThread()!=null)
            return Outcome.Failed(Failure(FailureCode.CONFLICT,"Cannot reenter Editor operations from its owned producer"))
        return withContext(Dispatchers.IO) { result {
            mutex.withLock { if (unusable) fail(FailureCode.IO, "Editor owner is closed or private commit failed; reopen drafts"); action() }
        } }
    }
    private suspend fun stageInput(token:String,context:InputPreparationContext,bytes:ByteArray):PrivateEditorInput {
        fun retain(owner:OwnedEditorInput){
            if(ownedInputs.putIfAbsent(token,owner)!=null)fail(FailureCode.CHANGED,"Private stage retained more than one original owner")
            check(inputContexts[token]===context)
        }
        if(preparationRoute==PreparationRoute.LEGACY)return store.stageOwned(bytes,::retain)
        context.explicitReservation=true
        val negative=currentCoroutineContext().negativeRetirementContext() // BEFORE invocation scope or synchronous factory.
        return withContext(EditorInputProducerContext(negative)){
            val original=store.reserveOwnedInput(context.expectedBytes,context.expectedDigest,::retain).get()
            if(ownedInputs[token]!==original)fail(FailureCode.CHANGED,"Reservation returned another original owner")
            currentCoroutineContext().ensureActive() // Never start production merely to settle cancelled delivery.
            store.prepareReservedOwnedInput(original,bytes)
        }
    }
    private suspend fun commit(record: DraftRecord, changedOffset: Int? = null) {
        try { store.commit(record) } catch (e: Exception) { unusable = true; throw e }
        indexes[record.id]?.let { (_, index) -> if (changedOffset != null) index.invalidate(changedOffset); indexes[record.id] = record.revision to index }
    }
    private suspend fun load(id: DraftId) = store.load(id)?.also {
        if (TextCodec.encode(it.text, it.format).size > limits.editingBytes) fail(FailureCode.UNSUPPORTED, "Draft exceeds the configured editing limit; retain it and increase the limit explicitly")
    } ?: fail(FailureCode.NOT_FOUND, "Draft not found")
    private fun snapshot(record: DraftRecord) = EditorSnapshot(record.id, record.source, record.text, record.format, record.revision,
        record.contentDigest != record.baselineDigest, record.undo.isNotEmpty(), record.redo.isNotEmpty(), record.historyLimited, record.save, record.observedOrigin)
    suspend fun drafts(): Outcome<List<DraftId>> = operation { store.ids() }
    suspend fun snapshot(id: DraftId): Outcome<EditorSnapshot> = operation { snapshot(load(id)) }
    suspend fun open(location: Location, choice: EncodingChoice = EncodingChoice.AutoUnicode): Outcome<OpenedDocument> = openBound(location, null, choice)
    /** Bind an explicitly selected observation before any content read or draft staging.
     * Weak observations remain weak/read-only; no refreshed token becomes save authority. */
    suspend fun open(source: SourceObject, choice: EncodingChoice = EncodingChoice.AutoUnicode): Outcome<OpenedDocument> = openBound(source.location, source.expected, choice)
    private suspend fun openBound(location: Location, expected: ObjectEvidence?, choice: EncodingChoice): Outcome<OpenedDocument> = operation {
        val entry = workspace.inspect(location).get()
        if (expected != null && (entry.location != location || entry.evidence != expected)) fail(FailureCode.CHANGED, "Selected editor source changed before opening")
        val observed = ObservedObject(entry.location, expected ?: entry.evidence)
        val viewer = StreamedViewer(workspace, observed)
        if (entry.metadata.type.valueOrNull() != EntryType.REGULAR_FILE) return@operation OpenedDocument.ReadOnly(ReadOnlyReason.NOT_REGULAR, viewer)
        if (entry.evidence.objectToken == null || entry.evidence.revisionToken == null) return@operation OpenedDocument.ReadOnly(ReadOnlyReason.WEAK_EVIDENCE, viewer)
        if (entry.metadata.sizeBytes.valueOrNull()?.let { it > limits.editingBytes } == true) return@operation OpenedDocument.ReadOnly(ReadOnlyReason.TOO_LARGE, viewer)
        val bytes = ByteArrayOutputStream()
        var exceeded = false
        workspace.openRead(location, observed.evidence, 0).get().useContent({ actual -> withContext(NonCancellable) { withContext(Dispatchers.IO) { actual.closeContent() } } }) { reader ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val requested = minOf(buffer.size, limits.editingBytes - bytes.size() + 1)
                val count = reader.read(buffer, 0, requested)
                if (count < -1 || count == 0 || count > requested)
                    fail(FailureCode.IO, "Editor reader returned an invalid count; EOF not established")
                if (count == -1) break
                if (count > limits.editingBytes - bytes.size()) { exceeded = true; break }
                bytes.write(buffer, 0, count)
            }
        }
        if (exceeded) return@operation OpenedDocument.ReadOnly(ReadOnlyReason.TOO_LARGE, viewer)
        val after = workspace.inspect(location).get()
        checkEvidence(after.evidence, observed.evidence)
        if (expected != null && (after.location != location || after.evidence != expected)) fail(FailureCode.CHANGED, "Selected editor source changed while opening")
        val raw = bytes.toByteArray()
        if (TextCodec.hasBinarySignature(raw)) return@operation OpenedDocument.ReadOnly(ReadOnlyReason.BINARY, viewer)
        val decoded = try { TextCodec.decode(raw, choice) }
        catch (e: java.nio.charset.CharacterCodingException) { return@operation OpenedDocument.ReadOnly(ReadOnlyReason.INVALID_ENCODING, viewer) }
        catch (e: EditorFailure) { return@operation OpenedDocument.ReadOnly(ReadOnlyReason.INVALID_ENCODING, viewer) }
        if (TextCodec.looksBinary(decoded.text)) return@operation OpenedDocument.ReadOnly(ReadOnlyReason.BINARY, viewer)
        val id = DraftId(UUID.randomUUID().toString()); val digest = sha(raw)
        commit(DraftRecord(id, observed, decoded.text, decoded.format, 0, digest, digest, emptyList(), emptyList()))
        OpenedDocument.Editable(id)
    }
    /** Explicit as-observed import. No strong-open failure fallback or automatic viewer retry.
     * Exact-cap exhaustion is partial: EOF needs its own actual read within the chosen cap. */
    suspend fun openObservedDraft(request: ObservedReadRequest,
        choice: EncodingChoice = EncodingChoice.AutoUnicode): Outcome<DraftId> {
        val frozen = try { request.owned() } catch (_: IllegalArgumentException) {
            return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Observed editor choice exceeds bounded contract"))
        }
        val frozenChoice = when (choice) {
            is EncodingChoice.Legacy -> {
                if (choice.charsetName.length > 128) return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Encoding choice exceeds bound"))
                choice.copy()
            }
            else -> choice
        }
        return operation {
            if (frozen.maxObservedBytes == 0L || frozen.offsetBytes != 0L || frozen.source.location is Location.Archive ||
                !frozen.source.interpretation.accepts(frozen.source.location))
                fail(FailureCode.UNSUPPORTED, "Observed editor requires positive explicit cap and supported initial context")
            if (ownedReads.size >= 16) fail(FailureCode.UNSUPPORTED, "Retained reader attention capacity is full")
            val slot = ReadCustody(EditorReadHandle(UUID.randomUUID().toString()), frozen)
            slot.operation = currentCoroutineContext()[Job]
            synchronized(readLifecycleLock) {
                if (unusable || closed.get()) fail(FailureCode.IO, "Editor shutdown already owns reader custody")
                ownedReads[slot.handle] = slot // linearized BEFORE acquisition/dispatch and shutdown snapshot
            }
            var primary: Throwable? = null
            val raw: ByteArray
            val origin: ObservedDraftOrigin
            try {
                workspace.openReadObserved(frozen) { reader ->
                    check(slot.reader == null) { "Observed editor acquisition callback repeated" }
                    slot.reader = reader // actual holder first, even validation/return delivery fails
                    val opening = reader.snapshot()
                    check(opening.id == reader.id && opening.request == frozen && opening.state == ObservedReadState.OPENING &&
                        opening.observedBytes == 0L && opening.readCalls == 0L && !opening.eofObserved)
                }.get()
                val reader = slot.reader ?: fail(FailureCode.IO, "Owned reader was not retained")
                val ready = reader.snapshot()
                if (ready.id != reader.id || ready.state != ObservedReadState.OPEN || ready.receipt != null || ready.request != frozen || ready.observedBytes != 0L || ready.readCalls != 0L || ready.eofObserved)
                    fail(FailureCode.IO, "Owned reader did not establish an unused ready lease")
                val output = ByteArrayOutputStream(); val buffer = ByteArray(65536)
                var calls = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val remaining = frozen.maxObservedBytes - output.size()
                    if (remaining == 0L) fail(FailureCode.UNSUPPORTED, "Observed editor byte limit reached; partial input, EOF not established")
                    val allowed = minOf(buffer.size.toLong(), remaining, limits.editingBytes.toLong() - output.size() + 1).toInt()
                    calls = Math.addExact(calls, 1)
                    val n = reader.read(buffer, 0, allowed)
                    if (n < -1 || n == 0 || n > allowed) fail(FailureCode.IO, "Owned editor reader returned invalid count; import stopped")
                    if (n == -1) break
                    if (n > limits.editingBytes - output.size()) fail(FailureCode.UNSUPPORTED, "Observed file exceeds editing limit; no automatic reread or viewer conversion")
                    output.write(buffer, 0, n)
                }
                val receipt = reader.finish().get()
                if (receipt.id != reader.id || receipt.request != frozen || receipt.observedBytes != output.size().toLong() || receipt.readCalls != calls)
                    fail(FailureCode.IO, "Owned editor receipt does not match actual read calls/bytes")
                origin = try { ObservedDraftOrigin(receipt) } catch (_: IllegalArgumentException) {
                    fail(FailureCode.CHANGED, "Owned editor receipt lacks original checks, EOF or regular-file eligibility")
                }
                raw = output.toByteArray()
            } catch (error: Throwable) { primary = error; throw error }
            finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    val reader = slot.reader
                    if (reader == null) ownedReads.remove(slot.handle, slot)
                    else {
                        val closed = settleObservedRead(slot, signalAbort = primary != null)
                        when (closed) {
                            is Outcome.Success -> ownedReads.remove(slot.handle, slot)
                            is Outcome.Failed -> {
                                slot.failure = Failure(closed.failure.code, "Owned reader close/join requires attention; actual holder retained")
                                if (primary == null) fail(FailureCode.IO, "Owned reader did not settle; no editable draft committed")
                            }
                        }
                    }
                }
            }
            if (TextCodec.hasBinarySignature(raw)) fail(FailureCode.UNSUPPORTED, "Observed binary input is read-only; no automatic reopen")
            val decoded = TextCodec.decode(raw, frozenChoice)
            if (TextCodec.looksBinary(decoded.text)) fail(FailureCode.UNSUPPORTED, "Observed binary control input is read-only")
            val id = DraftId(UUID.randomUUID().toString()); val digest = sha(raw)
            val source = origin.read.request.source
            commit(DraftRecord(id, ObservedObject(source.location, source.expected.evidence), decoded.text, decoded.format,
                0, digest, digest, emptyList(), emptyList(), observedOrigin = origin))
            id // durable draft stays discoverable in drafts() if return delivery is cancelled
        }
    }
    /** A bare successful no-op cannot clear sticky uncertainty. Only this SAME concrete
     * holder's positive CLOSED snapshot plus successful joined closure is acknowledged here.
     * The issuer owns safe retry proof; the service never touches/retries raw FD integers. */
    private suspend fun settleObservedRead(slot: ReadCustody, signalAbort: Boolean): Outcome<Unit> {
        val reader = slot.reader ?: return Outcome.Failed(Failure(FailureCode.IO, "Actual opening holder unavailable"))
        if (signalAbort) try { reader.abort() } catch (_: Throwable) { /* Signal is not closure proof. */ }
        val result = try { reader.closeAndJoin() } catch (_: Throwable) {
            Outcome.Failed(Failure(FailureCode.IO, "Owned reader close/join is uncertain"))
        }
        if (result is Outcome.Failed) return result
        val snapshot = try { reader.snapshot() } catch (_: Throwable) { null }
        return if (snapshot?.id == reader.id && snapshot.request == slot.request && snapshot.state == ObservedReadState.CLOSED)
            Outcome.Success(Unit)
        else Outcome.Failed(Failure(FailureCode.IO, "Successful close lacks same-holder settled CLOSED acknowledgement"))
    }
    fun observedReadAttention(): List<EditorReadAttention> = ownedReads.values.map {
        EditorReadAttention(it.handle, it.reader?.snapshot(), it.failure)
    }
    suspend fun openObservedViewer(request:ObservedReadRequest,
        retain:(ObservedViewerSession)->Unit):Outcome<ObservedViewerSession> {
        if(unusable||closed.get())return Outcome.Failed(Failure(FailureCode.IO,"Editor owner is unavailable"))
        return viewerCustody.open(request,retain)
    }
    fun observedViewerSessions():List<ObservedViewerSnapshot> = viewerCustody.snapshots()
    suspend fun closeObservedViewer(id:ObservedViewerId):Outcome<Unit> = viewerCustody.close(id)
    /** Exact concrete failed owner only. Never re-resolve/reopen by address or reset its cap. */
    suspend fun retryObservedReadClose(handle: EditorReadHandle): Outcome<Unit> = withContext(NonCancellable + Dispatchers.IO) { result { mutex.withLock {
        val slot = ownedReads[handle] ?: fail(FailureCode.NOT_FOUND, "Retained reader not found")
        when (val closed = settleObservedRead(slot, signalAbort = true)) {
            is Outcome.Failed -> { slot.failure = Failure(closed.failure.code, "Owned reader close/join remains uncertain"); throw EditorFailure(slot.failure!!) }
            is Outcome.Success -> { ownedReads.remove(handle, slot); Unit }
        }
    } } }
    private fun boundary(text: String, offset: Int) {
        require(offset in 0..text.length)
        if (offset > 0 && offset < text.length && text[offset - 1].isHighSurrogate() && text[offset].isLowSurrogate())
            fail(FailureCode.INVALID_INPUT, "An edit cannot split a Unicode surrogate pair")
    }
    private fun encoded(text: String, format: TextFormat): ByteArray {
        if (text.length.toLong() > limits.editingBytes.toLong() * 2) fail(FailureCode.UNSUPPORTED, "Edit exceeds configured budget")
        if (TextCodec.looksBinary(text)) fail(FailureCode.UNSUPPORTED, "Binary control characters are read-only")
        return TextCodec.encode(text, format).also { if (it.size > limits.editingBytes) fail(FailureCode.UNSUPPORTED, "Edit exceeds configured byte limit") }
    }
    private fun historyCost(delta: EditDelta) = (delta.removed.length.toLong() + delta.inserted.length) * 2 + 128
    private suspend fun edited(record: DraftRecord, delta: EditDelta, text: String, format: TextFormat): EditorSnapshot {
        val bytes = encoded(text, format); val undo = (record.undo + delta).toMutableList(); var cost = undo.sumOf(::historyCost); var limited = record.historyLimited
        while (cost > limits.historyBytes || undo.size > 100_000) { cost -= historyCost(undo.removeAt(0)); limited = true }
        val updated = record.copy(text = text, format = format, revision = Math.addExact(record.revision, 1),
            contentDigest = sha(bytes), undo = undo, redo = emptyList(), historyLimited = limited)
        commit(updated, delta.offset); return snapshot(updated)
    }
    suspend fun edit(id: DraftId, range: TextRange, replacement: String): Outcome<EditorSnapshot> = operation {
        val record = load(id); boundary(record.text, range.start); boundary(record.text, range.end)
        if (replacement.length.toLong() + record.text.length - (range.end - range.start) > limits.editingBytes.toLong() * 2) fail(FailureCode.UNSUPPORTED, "Edit exceeds configured budget")
        edited(record, EditDelta(range.start, record.text.substring(range.start, range.end), replacement), record.text.replaceRange(range.start, range.end, replacement), record.format)
    }
    suspend fun changeFormat(id: DraftId, format: TextFormat): Outcome<EditorSnapshot> = operation {
        val record = load(id)
        edited(record, EditDelta(0, "", "", record.format, format), record.text, format)
    }
    suspend fun changeNewlines(id: DraftId, newline: Newline): Outcome<EditorSnapshot> = operation {
        val record = load(id); val text = StringBuilder(); var i = 0; var work = 0
        while (i < record.text.length) {
            if (work++ % 2048 == 0) { currentCoroutineContext().ensureActive(); yield() }
            when (val c = record.text[i++]) {
                '\r' -> { if (i < record.text.length && record.text[i] == '\n') i++; text.append(newline.raw) }
                '\n' -> text.append(newline.raw)
                else -> text.append(c)
            }
            if (text.length.toLong() > limits.editingBytes.toLong() * 2) fail(FailureCode.UNSUPPORTED, "Newline conversion exceeds budget")
        }
        val changed = text.toString(); edited(record, EditDelta(0, record.text, changed), changed, record.format)
    }
    suspend fun undo(id: DraftId): Outcome<EditorSnapshot> = history(id, true)
    suspend fun redo(id: DraftId): Outcome<EditorSnapshot> = history(id, false)
    private suspend fun history(id: DraftId, undo: Boolean): Outcome<EditorSnapshot> = operation {
        val record = load(id); val from = if (undo) record.undo else record.redo
        val delta = from.lastOrNull() ?: fail(FailureCode.INVALID_INPUT, "No history entry available")
        val old = if (undo) delta.inserted else delta.removed; val replacement = if (undo) delta.removed else delta.inserted
        require(delta.offset >= 0 && delta.offset + old.length <= record.text.length)
        if (record.text.substring(delta.offset, delta.offset + old.length) != old) fail(FailureCode.CHANGED, "History does not match current draft")
        val text = record.text.replaceRange(delta.offset, delta.offset + old.length, replacement)
        val format = (if (undo) delta.beforeFormat else delta.afterFormat) ?: record.format
        val bytes = encoded(text, format)
        val updated = record.copy(text = text, format = format, revision = Math.addExact(record.revision, 1), contentDigest = sha(bytes),
            undo = if (undo) from.dropLast(1) else record.undo + delta, redo = if (undo) record.redo + delta else from.dropLast(1))
        commit(updated, delta.offset); snapshot(updated)
    }
    suspend fun find(id: DraftId, query: FindQuery, maxMatches: Int = 4096): Outcome<FindResult> = operation {
        val record = load(id); FindEngine.find(record.text, record.revision, query, maxMatches)
    }
    /** Ordinary document replacement accepts document-literal results only. */
    suspend fun replaceFound(id: DraftId, found: FindResult, replacement: String): Outcome<EditorSnapshot> = replaceMatches(id, found, replacement, false)
    /** Explicit scoped operation: replaces fixed-window matches, not whole-document regex matches. */
    suspend fun replaceWindowMatches(id: DraftId, found: FindResult, replacement: String): Outcome<EditorSnapshot> = replaceMatches(id, found, replacement, true)
    private suspend fun replaceMatches(id: DraftId, found: FindResult, replacement: String, windowOperation: Boolean): Outcome<EditorSnapshot> = operation {
        val record = load(id)
        if (found.revision != record.revision) fail(FailureCode.CHANGED, "Find results are stale")
        if ((found.scope == FindScope.FIXED_WINDOWS) != windowOperation) fail(FailureCode.UNSUPPORTED, "Fixed-window results require the explicit replaceWindowMatches operation")
        if (!found.completeForScope) fail(FailureCode.UNSUPPORTED, "Find result limit reached; narrow the query before replacement")
        require(found.ranges.size <= 100_000)
        var previous = 0; var size = record.text.length.toLong()
        for (range in found.ranges) { boundary(record.text, range.start); boundary(record.text, range.end); require(range.start >= previous); previous = range.end; size += replacement.length - (range.end - range.start) }
        if (size > limits.editingBytes.toLong() * 2) fail(FailureCode.UNSUPPORTED, "Replace-all exceeds budget")
        val text = StringBuilder(size.toInt()); previous = 0
        for (range in found.ranges) { currentCoroutineContext().ensureActive(); text.append(record.text, previous, range.start); text.append(replacement); previous = range.end }
        text.append(record.text, previous, record.text.length)
        val changed = text.toString(); edited(record, EditDelta(0, record.text, changed), changed, record.format)
    }
    private fun index(record: DraftRecord): LineIndex = indexes.getOrPut(record.id) { record.revision to LineIndex() }.let {
        if (it.first != record.revision) LineIndex().also { index -> indexes[record.id] = record.revision to index } else it.second
    }
    suspend fun goToLine(id: DraftId, line: Long): Outcome<Int> = operation { val record = load(id); index(record).offset(record.text, line) }
    suspend fun lineSegment(id: DraftId, line: Long, column: Int = 0, maxChars: Int = 4096): Outcome<LineSegment> = operation {
        require(column >= 0 && maxChars in 1..8192)
        val record = load(id); val start = index(record).offset(record.text, line); var i = start; var col = 0
        while (col < column && i < record.text.length && record.text[i] !in "\r\n") { if (col % 4096 == 0) currentCoroutineContext().ensureActive(); i++; col++ }
        if (col != column) fail(FailureCode.INVALID_INPUT, "Column is beyond end of line")
        boundary(record.text, i); val segmentStart = i
        while (i < record.text.length && i - segmentStart < maxChars && record.text[i] !in "\r\n") i++
        if (i < record.text.length && i > segmentStart && record.text[i - 1].isHighSurrogate() && record.text[i].isLowSurrogate()) i--
        if (i == segmentStart && i < record.text.length && record.text[i] !in "\r\n") fail(FailureCode.INVALID_INPUT, "Segment budget cannot fit a complete Unicode character")
        val newline = if (i < record.text.length && record.text[i] == '\r') { if (i + 1 < record.text.length && record.text[i + 1] == '\n') "\r\n" else "\r" }
            else if (i < record.text.length && record.text[i] == '\n') "\n" else null
        LineSegment(line, column, record.text.substring(segmentStart, i), newline, i < record.text.length && newline == null)
    }
    suspend fun syntax(id: DraftId, cursor: SyntaxCursor, chars: Int = 4096): Outcome<SyntaxChunk> = operation {
        val record = load(id); SyntaxScanner.scan(record.text, record.revision, cursor, chars)
    }
    fun privateInputLedger(): List<PrivateInputFacts> = store.privateInputFacts()
    private suspend fun retainInputAuthority(value:EditorInputAuthority) {
        try{store.recordInputAuthority(value)}catch(error:Throwable){unusable=true;throw error}
    }
    /** Preserve actual original authority/known receipt BEFORE replacing the sole SaveAttempt.
     * Sparse orphan metadata is never upgraded from its pathname/hash or queue equality. */
    private suspend fun preservePriorInput(record:DraftRecord) {
        val attempt=record.save ?: return
        val auth=attempt.observedAuthorization ?: fail(FailureCode.UNSUPPORTED,"Original observed input authority is unavailable")
        val existing=store.inputAuthority(attempt.input.id)
        if(existing!=null&&existing.phase==PrivateInputPhase.COMPLETED){
            require(existing.input==attempt.input&&existing.draft==record.id&&existing.revision==attempt.draftRevision&&existing.authorization==auth&&existing.job==attempt.jobId)
            return
        }
        val id=attempt.jobId ?: fail(FailureCode.AMBIGUOUS_OUTCOME,"Original input has no actual known job ID; prior facts retained")
        val exact=OperationRequest.ReplaceContent(attempt.source,attempt.input.location,false,auth.consent)
        val actualJob=workspace.jobs().get().singleOrNull{it.id==id&&it.request==exact}
            ?: fail(FailureCode.AMBIGUOUS_OUTCOME,"Original known job/input facts are unavailable; no new preparation")
        store.validate(attempt.input)
        val actualInput=workspace.inspect(auth.inputSource.location).get()
        if(actualInput.location!=auth.inputSource.location||actualInput.evidence!=auth.inputSource.expected)
            fail(FailureCode.CHANGED,"Recorded prior immutable input changed; authority is not refreshed")
        val retained=EditorInputAuthority.retained(record,attempt,actualJob)
        withContext(NonCancellable){
            if(existing?.phase==PrivateInputPhase.UNKNOWN)retainInputAuthority(existing.update(PrivateInputPhase.TRACKING,id,actualJob.state))
            retainInputAuthority(retained)
        }
    }
    /** The engine's original issuer enforces consumer admission; own-service CAS facts
     * alone never authorize cleanup. Reopened/legacy records remain facts-only. */
    suspend fun reviewPrivateInputDisposition(inputId:String):Outcome<PrivateInputDispositionReview> = operation {
        val authority=store.inputAuthority(inputId) ?: fail(FailureCode.UNSUPPORTED,"Legacy sparse input has no recorded positive authority; no pathname adoption")
        val prepared=preparedObserved.values.singleOrNull{it.attempt.input.id==inputId}
        val recoveredNever=recoveredInputs[inputId]?.let{token->inputContexts[token]?.let{context->
            ownedInputs.containsKey(token)&&!context.stageReturned&&context.recoveredInput===authority.input&&context.recoveredAuthority===authority
        }}==true
        val never=!authority.isStrong&&authority.phase==PrivateInputPhase.PREPARED&&(recoveredNever||
            prepared!=null&&prepared.committed&&!prepared.used.get()&&!prepared.gatewayEntered.get()&&
            prepared.attempt.observedAuthorization==authority.authorization&&prepared.attempt.input==authority.input)
        val facts=store.privateInputFacts().single{it.inputId==inputId}
        val managed=if(authority.capture!=InputAuthorityCapture.REOPENED)store.managedInput(authority.input) else null
        inputReviews.values.firstOrNull{it.authority===authority&&!it.used.get()}?.let{return@operation it}
        if(inputReviews.size>=16)fail(FailureCode.UNSUPPORTED,"Original input review custody is full; close an actual unused review first")
        val review=PrivateInputDispositionReview(saveIssuer,UUID.randomUUID().toString(),facts,authority,prepared?.token?:"",never,managed)
        inputReviews[review.token]=review // Actual holder BEFORE allocation/wait/cancellable delivery.
        val neverEligible=authority.phase==PrivateInputPhase.PREPARED||
            (authority.isStrong&&authority.job==null&&authority.phase in setOf(PrivateInputPhase.SUBMITTING,PrivateInputPhase.UNKNOWN))
        withContext(NonCancellable){
            if(managed!=null&&(neverEligible||authority.phase==PrivateInputPhase.COMPLETED)){
                requireManagedSeal(authority,managed)
                when(val result=workspace.reviewManagedInputDiscard(managed)){
                    is Outcome.Failed->review.qualify(result.failure)
                    is Outcome.Success->{
                        val candidate=result.value
                        review.captureActual(candidate) // Capture SAME actual review BEFORE any getters.
                        val proof=candidate.facts
                        val matches=proof.ref==managed.seal.ref&&proof.sha256==authority.input.digest.hex&&proof.sizeBytes==authority.input.bytes&&
                            (if(neverEligible)proof.eligibility==ManagedDiscardEligibility.NEVER_ADMITTED&&proof.actualJob==null
                             else proof.eligibility==ManagedDiscardEligibility.VERIFIED_COMPLETED_JOB&&proof.actualJob==authority.job)
                        review.qualify(if(matches)null else Failure(FailureCode.CHANGED,"Managed disposition review differs from original editor authority"))
                    }
                }
            }else review.qualify(Failure(FailureCode.UNSUPPORTED,"Original managed input authority is unavailable; private copy retained"))
        }
        review
    }

    private fun requireManagedSeal(authority:EditorInputAuthority,managed:PreparedManagedInput){
        val seal=managed.seal
        if(authority.input.managedRef!=seal.ref||seal.source!=authority.inputSource||seal.sha256!=authority.input.digest.hex||seal.sizeBytes!=authority.input.bytes)
            fail(FailureCode.CHANGED,"Original managed input seal differs; no adoption or refresh")
    }
    private suspend fun acknowledgePrivateDisposition(authority:EditorInputAuthority,receipt:ManagedInputDiscardReceipt):PrivateInputDispositionReceipt{
        if(authority.phase!=PrivateInputPhase.DISPOSING||receipt.ref!=authority.input.managedRef||receipt.sha256!=authority.input.digest.hex||
            receipt.sizeBytes!=authority.input.bytes||receipt.acceptedAt!=authority.discardAcceptedAt||receipt.actualJob!=authority.job)
            fail(FailureCode.CHANGED,"Acknowledged disposition differs from original editor intent")
        val own=PrivateInputDispositionReceipt(authority.input.id,authority.draft,authority.input.bytes,authority.input.digest,
            receipt.acceptedAt,receipt.completedAt,PrivateInputDispositionAck.PRIVATE_ALIAS_UNLINKED_AND_NAMESPACE_SYNCED)
        retainInputAuthority(authority.disposed(own))
        finishPrivateDispositionRecord(authority)
        return own
    }
    private suspend fun finishPrivateDispositionRecord(authority:EditorInputAuthority){
        val record=load(authority.draft)
        if(record.save?.input?.id==authority.input.id)commit(record.copy(save=null))
        preparedObserved.entries.filter{it.value.attempt.input.id==authority.input.id}.forEach{(token,prepared)->
            preparedObserved.remove(token,prepared);ownedInputs.remove(token);inputFailures.remove(token);retireInputContext(token)
        }
        strongInputs.remove(authority.input.id)?.let{token->ownedInputs.remove(token);inputFailures.remove(token);retireInputContext(token)}
        recoveredInputs.remove(authority.input.id)?.let{token->ownedInputs.remove(token);inputFailures.remove(token);retireInputContext(token)}
        // Positive Native/durable disposition + editor acknowledgement settle only
        // these SAME used review references; unknown/unused reviews are never evicted.
        inputReviews.entries.removeIf{it.value.used.get()&&it.value.authority.input===authority.input}
    }
    suspend fun discardPrivateInput(review:PrivateInputDispositionReview,choice:ExplicitPrivateInputDiscard):Outcome<PrivateInputDispositionReceipt> = operation {
        if(review.issuer!==saveIssuer||inputReviews[review.token]!==review)fail(FailureCode.CHANGED,"Private input review belongs to another or expired owner")
        review.refusal?.let{throw EditorFailure(it)}
        if(!choice.acceptLossOfRecoveryCopy)fail(FailureCode.INVALID_INPUT,"Explicit loss-of-recovery-copy choice is required")
        val managed=review.managed ?: fail(FailureCode.UNSUPPORTED,"Original managed input is unavailable")
        val actual=review.actualReview ?: fail(FailureCode.UNSUPPORTED,"Original engine disposition review is unavailable")
        val authority=store.inputAuthority(review.facts.inputId) ?: fail(FailureCode.CHANGED,"Original input authority is missing")
        if(authority!==review.authority||store.managedInput(authority.input)!==managed)fail(FailureCode.CHANGED,"Private input review is stale; no copied capability adoption")
        requireManagedSeal(authority,managed)
        if(!review.used.compareAndSet(false,true))fail(FailureCode.AMBIGUOUS_OUTCOME,"Disposition already attempted; inspect acknowledged receipt instead of replaying")
        val disposing=authority.disposing(choice.acceptedAt)
        withContext(NonCancellable){
            retainInputAuthority(disposing) // Durable editor intent BEFORE the engine can unlink.
            val receipt=workspace.discardManagedInput(actual,ManagedInputDiscardChoice(choice.acceptedAt,true)).get()
            acknowledgePrivateDisposition(disposing,receipt)
        }
    }
    /** Read-only lookup can acknowledge a lost response; it never repeats native deletion
     * or reconstructs a managed admission from persisted lookup metadata. */
    suspend fun reconcilePrivateInputDisposition(inputId:String):Outcome<PrivateInputDispositionReceipt> = operation {
        val authority=store.inputAuthority(inputId) ?: fail(FailureCode.NOT_FOUND,"Private input authority is unavailable")
        authority.disposition?.let{receipt->withContext(NonCancellable){finishPrivateDispositionRecord(authority)};return@operation receipt}
        if(authority.phase!=PrivateInputPhase.DISPOSING)fail(FailureCode.UNSUPPORTED,"No original durable private disposition intent")
        val ref=authority.input.managedRef ?: fail(FailureCode.UNSUPPORTED,"Legacy private input has no managed receipt lookup")
        val receipt=workspace.inspectManagedInputDiscard(ref).get()
        withContext(NonCancellable){acknowledgePrivateDisposition(authority,receipt)}
    }
    suspend fun closePrivateInputReview(review:PrivateInputDispositionReview):Outcome<Boolean> = operation {
        if(review.issuer!==saveIssuer||inputReviews[review.token]!==review)return@operation false
        if(review.used.get())fail(FailureCode.AMBIGUOUS_OUTCOME,"Original disposition was attempted; reconcile its actual receipt")
        val actual=review.actualReview
        if(actual!=null){
            if(!workspace.closeManagedInputDiscardReview(actual).get())fail(FailureCode.CHANGED,"Actual unused review closure was not acknowledged")
        }else if(!review.querySettled)fail(FailureCode.AMBIGUOUS_OUTCOME,"Original review allocation/return remains unsettled")
        inputReviews.remove(review.token)===review
    }
    fun preparedObservedSaves(): List<PreparedObservedSave> = preparedObserved.values.toList()
    private fun preparationSnapshot(token:String,context:InputPreparationContext):EditorInputSnapshot {
        val current=ownedInputs[token]?.snapshot()?:EditorInputSnapshot(token,EditorInputPhase.PREPARING,context.expectedBytes,null,false,null)
        return inputFailures[token]?.let{current.copy(phase=EditorInputPhase.ATTENTION,failure=it)}?:current
    }
    fun inputPreparationAttention(): List<EditorInputSnapshot> =
        (inputContexts.entries.map{(token,context)->preparationSnapshot(token,context)}+store.inputPreparations()).distinctBy{it.id}
    /** Original service membership selects retained resources; supplied IDs never
     * reconstruct an owner, input capability, prior consent or staging context. */
    fun inputPreparationAttention(id:DraftId):List<EditorInputSnapshot> = inputContexts.entries.mapNotNull{(token,context)->
        if(context.draft!=id)null else preparationSnapshot(token,context)
    }
    /** Metadata/custody retirement only for this service's explicit original unused
     * reservation. No input deletion, fallback, submission or public-facts adoption. */
    suspend fun settleUnstartedInputPreparation(ownerId:String):Outcome<Unit> = operation {
        if(preparationRoute!=PreparationRoute.RESERVED)fail(FailureCode.UNSUPPORTED,"Original reservation mode is not selected")
        if(inputContexts.containsKey(ownerId)&&!ownedInputs.containsKey(ownerId))
            fail(FailureCode.AMBIGUOUS_OUTCOME,"Original opening was not captured; no absence-based retirement")
        val original=ownedInputs.entries.singleOrNull{it.value.snapshot().id==ownerId}
            ?:fail(FailureCode.NOT_FOUND,"Original reserved opening unavailable")
        val token=original.key;val owner=original.value
        val context=inputContexts[token]?:fail(FailureCode.CHANGED,"Original reservation context unavailable")
        if(!context.explicitReservation||context.stageReturned||context.recoveredInput!=null||context.recoveredAuthority!=null||context.qualificationPublished)
            fail(FailureCode.CHANGED,"Original context cannot be retired as unstarted")
        if(!context.unstartedSettlementAttempted){
            context.unstartedSettlementAttempted=true // BEFORE issuer/callback/await; never retry unknown delivery.
            store.settleUnstartedOwnedInput(owner){actual->
                if(context.unstartedSettlement!=null&&context.unstartedSettlement!==actual)
                    fail(FailureCode.CHANGED,"Original unstarted receipt changed")
                context.unstartedSettlement=actual
            }.get()
        }
        val receipt=context.unstartedSettlement?:fail(FailureCode.AMBIGUOUS_OUTCOME,"Original settlement delivery is unconfirmed")
        store.verifyUnstartedOwnedInputSettlement(owner,receipt).get()
        // Only SAME actual issuer receipt after all original outer/Core joins/ACKs.
        synchronized(stagingLock){
            check(inputContexts[token]===context&&ownedInputs[token]===owner)
            inputContexts.remove(token);ownedInputs.remove(token);inputFailures.remove(token)
        }
    }
    /** Qualify a lost staging result for private custody/discard only. Never submit,
     * re-encode, reread the source, rewrite the edited draft or infer an invocation. */
    suspend fun recoverInputPreparation(ownerId:String):Outcome<PrivateInputFacts> = operation {
        if(inputContexts.containsKey(ownerId)&&!ownedInputs.containsKey(ownerId))
            fail(FailureCode.AMBIGUOUS_OUTCOME,"Original preparation has no confirmed owner capture; no absence-based recovery")
        val original=ownedInputs.entries.singleOrNull{it.value.snapshot().id==ownerId}
            ?:fail(FailureCode.NOT_FOUND,"Original retained preparation is unavailable")
        val token=original.key;val owner=original.value
        val context=inputContexts[token]?:fail(FailureCode.UNSUPPORTED,"Original staging context is unavailable")
        if(context.stageReturned)fail(FailureCode.AMBIGUOUS_OUTCOME,"Original stage was delivered; reconcile its existing save/input instead")
        if(!store.supportsInputLedger())fail(FailureCode.UNSUPPORTED,"Original private input ledger is unavailable")
        context.recoveredAuthority?.let{known->
            if(store.inputAuthority(known.input.id)!==known||store.managedInput(known.input)==null)
                fail(FailureCode.CHANGED,"Original recovered input authority changed")
            return@operation known.facts(false)
        }
        store.recoverOwnedInput(owner){actual->
            if(context.recoveredInput!=null&&context.recoveredInput!==actual)
                fail(FailureCode.CHANGED,"Recovery returned another input object")
            context.recoveredInput=actual // Capture BEFORE getters or cancellable delivery.
        }.get()
        val input=context.recoveredInput?:fail(FailureCode.IO,"Recovery did not capture its actual input")
        if(input.bytes!=context.expectedBytes||input.digest!=context.expectedDigest||input.location !is Location.Local)
            fail(FailureCode.CHANGED,"Recovered input differs from original encoded bytes")
        store.validate(input)
        val managed=store.managedInput(input)?:fail(FailureCode.UNSUPPORTED,"Recovery requires the original live managed capability")
        val seal=workspace.inspectManagedInput(managed).get()
        if(managed.seal!==seal||seal.ref!=input.managedRef||seal.source.location!=input.location||
            seal.sizeBytes!=context.expectedBytes||seal.sha256!=context.expectedDigest.hex||store.managedInput(input)!==managed)
            fail(FailureCode.CHANGED,"Original recovered Native seal differs")
        val consent=context.observedConsent
        val authority=if(consent==null)EditorInputAuthority.storedStrong(input,context.draft,context.revision,context.source,context.policy,seal.source,
            PrivateInputPhase.PREPARED,null,null,null,null,null,InputAuthorityCapture.FRESH_OWNED)
        else {
            val opening=context.observedOpening?:fail(FailureCode.CHANGED,"Original observed staging origin is unavailable")
            val authorization=ObservedSaveAuthorization.owned(opening.id,consent,seal.source)
            EditorInputAuthority.stored(input,context.draft,context.revision,opening,authorization,PrivateInputPhase.PREPARED,
                null,null,null,null,null,null,InputAuthorityCapture.FRESH_OWNED)
        }
        requireManagedSeal(authority,managed)
        withContext(NonCancellable){
            // No draft SaveAttempt is replaced and no PreparedObservedSave is issued:
            // this original never-delivered preparation is recovery custody only.
            retainInputAuthority(authority)
            context.recoveredAuthority=authority;recoveredInputs[input.id]=token;inputFailures.remove(token)
            acknowledgeInputContext(token,context)
        }
        authority.facts(false)
    }
    /** Prepare only. Explicit non-atomic policy and separately chosen exact target consent are
     * BOTH required. Private input custody/strong evidence commit happens before any submit. */
    suspend fun prepareObservedSave(id: DraftId, policy: SavePolicy,
        consent: ObservedPathConsent): Outcome<PreparedObservedSave> {
        val frozen = try { ObservedSaveAuthorization.freezeConsent(consent) } catch (_: IllegalArgumentException) {
            return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Invalid bounded per-save observed choice"))
        }
        return operation {
            if (policy != SavePolicy.EXPLICIT_NON_ATOMIC_RISK) fail(FailureCode.UNSUPPORTED, "Atomic save is unavailable; separate non-atomic choice required")
            if(!store.supportsInputLedger())fail(FailureCode.UNSUPPORTED,"Owned private input authority ledger is unavailable")
            val record = load(id); val origin = record.observedOrigin ?: fail(FailureCode.UNSUPPORTED, "Observed save requires an explicitly observed draft")
            if (record.save != null && record.save.state != SaveState.COMPLETED) fail(FailureCode.AMBIGUOUS_OUTCOME, "Previous preparation/admission must settle; never resubmit")
            if(record.save!=null)preservePriorInput(record)
            val target = frozen.sources.single(); val baseline = origin.currentSource
            if (target.interpretation != baseline.interpretation) fail(FailureCode.CHANGED, "Save interpretation differs from original chosen mode")
            observedPathMismatch(DirectoryEntry(target.location,target.expected.rawName,target.expected.metadata,target.expected.evidence),baseline)?.let { throw EditorFailure(it) }
            if (preparedObserved.size >= 64 || ownedInputs.size >= 64) fail(FailureCode.UNSUPPORTED, "Retained save preparation capacity is full")
            val bytes = encoded(record.text,record.format)
            if (frozen.limits.maxBytes < bytes.size.toLong() * 3) fail(FailureCode.UNSUPPORTED, "Save cap cannot cover known input hash/copy/final readback cost")
            val token = UUID.randomUUID().toString()
            val context=InputPreparationContext(record,policy,bytes.size.toLong(),sha(bytes),frozen)
            try{reserveInputContext(token,context)}catch(primary:Throwable){bytes.fill(0);throw primary}
            try {
            val input = try { stageInput(token,context,bytes) } finally { bytes.fill(0) }
            context.stageReturned=true
            val owner = ownedInputs[token] ?: fail(FailureCode.IO, "Private stage returned without its actual retained owner")
            val sealed = owner.snapshot()
            if (sealed.phase != EditorInputPhase.SEALED || sealed.input != input || sealed.expectedBytes != input.bytes ||
                input.bytes!=context.expectedBytes||input.digest!=context.expectedDigest||input.location !is Location.Local)
                fail(FailureCode.UNSUPPORTED, "Private stage lacks a sealed actual Local input; no remote/path fallback")
            store.validate(input)
            val managed = store.managedInput(input)
            val inputSource = if (managed != null) {
                val seal = managed.seal
                if (seal.source.location != input.location || seal.sizeBytes != input.bytes ||
                    input.digest.algorithm != ChecksumAlgorithm.SHA256 || seal.sha256 != input.digest.hex ||
                    (input.managedRef!=null&&input.managedRef!=seal.ref))
                    fail(FailureCode.CHANGED, "Original managed input seal differs from the staged bytes")
                store.validate(input) // Actual store validates SAME retained native producer, no generic reopen.
                if (store.managedInput(input) !== managed) fail(FailureCode.CHANGED, "Original managed input issuer changed")
                seal.source
            } else {
                if(input.managedRef!=null)fail(FailureCode.CHANGED,"Original managed input issuer is unavailable; no path fallback")
                val actual = workspace.inspect(input.location).get()
                if (actual.location != input.location || actual.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE) ||
                    actual.evidence.objectToken.isNullOrBlank() || actual.evidence.revisionToken.isNullOrBlank() ||
                    actual.evidence.sizeBytes.valueOrNull() != input.bytes)
                    fail(FailureCode.UNSUPPORTED, "Private input lacks actual positive Local file evidence")
                store.validate(input)
                val after = workspace.inspect(input.location).get()
                if (after.location != input.location || after.evidence != actual.evidence) fail(FailureCode.CHANGED, "Private immutable input changed during evidence capture")
                SourceObject(actual.location,actual.evidence)
            }
            val authorization = ObservedSaveAuthorization.owned(origin.read.id,frozen,inputSource)
            val attempt = SaveAttempt(input,SourceObject(target.location,target.expected.evidence),record.revision,policy,SaveState.PREPARED,
                observedAuthorization = authorization)
            val request = OperationRequest.ReplaceContent(attempt.source,input.location,false,authorization.consent)
            val prepared = PreparedObservedSave(saveIssuer,token,id,request,authorization.inputSource,attempt,managed,workspace)
            preparedObserved[token] = prepared // actual retained before durable commit/return delivery
            withContext(NonCancellable) { retainInputAuthority(EditorInputAuthority.prepared(record,attempt));commit(record.copy(save = attempt)); prepared.committed = true;acknowledgeInputContext(token,context) }
            prepared
            } catch (error: Throwable) {
                if (inputContexts.containsKey(token)) inputFailures[token] = Failure(FailureCode.IO,
                    "Private input qualification/draft commit failed; actual preparation retained")
                throw error
            }
        }
    }
    /** Caller must compose the ORIGINAL runtime's actual invocation/admission witness around
     * submit. No default naked gateway, equality-only ID inference, automatic policy or replay. */
    suspend fun submitObservedSave(prepared: PreparedObservedSave,
        submit: suspend (OperationRequest.ReplaceContent) -> Outcome<JobId>): Outcome<EditorSnapshot> = operation {
        if (prepared.issuer !== saveIssuer || preparedObserved[prepared.token] !== prepared || !prepared.committed)
            fail(FailureCode.CHANGED, "Prepared save is stale or belongs to another editor owner")
        val record = load(prepared.draft)
        if (record.save != prepared.attempt || !prepared.used.compareAndSet(false,true)) fail(FailureCode.AMBIGUOUS_OUTCOME, "Prepared save already attempted or changed; never replay")
        store.validate(prepared.attempt.input)
        val managed = store.managedInput(prepared.attempt.input)
        if (managed !== prepared.managedInput) fail(FailureCode.CHANGED, "Original managed input admission is unavailable; no path adoption")
        if (managed != null) {
            if (managed.seal.source != prepared.inputSource || managed.seal.sha256 != prepared.inputDigest.hex || managed.seal.sizeBytes != prepared.inputBytes)
                fail(FailureCode.CHANGED, "Original managed input seal changed before admission")
        } else {
            if(prepared.attempt.input.managedRef!=null)fail(FailureCode.CHANGED,"Original managed input is unavailable; no path fallback")
            val input = workspace.inspect(prepared.inputSource.location).get()
            if (input.location != prepared.inputSource.location || input.evidence != prepared.inputSource.expected)
                fail(FailureCode.CHANGED, "Original private input evidence changed before admission")
        }
        val priorAuthority=store.inputAuthority(prepared.attempt.input.id) ?: fail(FailureCode.IO,"Exact private authority ledger is missing")
        if(priorAuthority.phase!=PrivateInputPhase.PREPARED||priorAuthority.authorization!=prepared.attempt.observedAuthorization)fail(FailureCode.CHANGED,"Private preparation ledger changed")
        val submittingAuthority=priorAuthority.update(PrivateInputPhase.SUBMITTING)
        val submitting = record.copy(save = prepared.attempt.copy(state = SaveState.SUBMITTING))
        withContext(NonCancellable) { retainInputAuthority(submittingAuthority);commit(submitting) }
        try {
            prepared.gatewayEntered.set(true)
            val result = try { prepared.gatewayActive=true;submit(prepared.request) }
                finally { prepared.gatewayActive=false }
            when (result) {
                is Outcome.Success -> {
                    val tracking = submitting.copy(save = submitting.save!!.copy(state=SaveState.TRACKING_JOB,jobId=result.value))
                    withContext(NonCancellable) { retainInputAuthority(submittingAuthority.update(PrivateInputPhase.TRACKING,result.value));commit(tracking) }; snapshot(tracking)
                }
                is Outcome.Failed -> {
                    val attention = submitting.copy(save=submitting.save!!.copy(state=SaveState.NEEDS_ATTENTION,
                        failure=Failure(result.failure.code,"Observed admission refused or unknown; input retained, never automatically resubmitted")))
                    withContext(NonCancellable) { retainInputAuthority(submittingAuthority.update(PrivateInputPhase.UNKNOWN));commit(attention) }; snapshot(attention)
                }
            }
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                try { if(!unusable){retainInputAuthority(submittingAuthority.update(PrivateInputPhase.UNKNOWN));commit(submitting.copy(save=submitting.save!!.copy(state=SaveState.NEEDS_ATTENTION,
                    failure=Failure(FailureCode.AMBIGUOUS_OUTCOME,"Observed admission reply lost; actual input retained"))))} }
                catch (_: Throwable) { /* Last durable SUBMITTING and concrete input survive; primary preserved. */ }
            }
            throw error
        }
    }
    /** An app adapter may supply ONLY an ID proved by its actual invocation witness, never a UI
     * scalar or unique matching request. Reconciliation still checks the exact durable request. */
    suspend fun confirmObservedAdmission(prepared: PreparedObservedSave, actualJob: JobId): Outcome<EditorSnapshot> = operation {
        if (prepared.issuer !== saveIssuer || preparedObserved[prepared.token] !== prepared || !prepared.used.get() || !prepared.gatewayEntered.get())
            fail(FailureCode.CHANGED,"Original attempted preparation is not retained")
        val record=load(prepared.draft);val attempt=record.save ?: fail(FailureCode.CHANGED,"Save attempt missing")
        if (attempt.input != prepared.attempt.input || attempt.observedAuthorization != prepared.attempt.observedAuthorization ||
            (attempt.jobId != null && attempt.jobId != actualJob)) fail(FailureCode.CHANGED,"Actual admission does not match retained attempt")
        val job=workspace.jobs().get().singleOrNull{it.id==actualJob&&it.request==prepared.request}
            ?: fail(FailureCode.AMBIGUOUS_OUTCOME,"Actual witnessed job has no matching durable queue record")
        val updated=record.copy(save=attempt.copy(state=SaveState.TRACKING_JOB,jobId=job.id,failure=null))
        val authority=store.inputAuthority(attempt.input.id) ?: fail(FailureCode.IO,"Private input authority missing")
        withContext(NonCancellable){retainInputAuthority(authority.update(PrivateInputPhase.TRACKING,job.id,job.state));commit(updated)};snapshot(updated)
    }
    private suspend fun reconcileObservedLocked(record: DraftRecord): EditorSnapshot {
        val attempt=record.save!!;val authorization=attempt.observedAuthorization!!
        suspend fun attention(message:String):EditorSnapshot {
            val updated=record.copy(save=attempt.copy(state=SaveState.NEEDS_ATTENTION,failure=Failure(FailureCode.AMBIGUOUS_OUTCOME,message)))
            withContext(NonCancellable){commit(updated)};return snapshot(updated)
        }
        val id=attempt.jobId ?: return attention("No actual admission ID; request equality cannot prove this invocation, input retained")
        val managed=store.managedInput(attempt.input)
        if(managed!=null){
            // The actual admitted job independently validates/reads this immutable source.
            // Final-byte reconciliation uses its original seal and job receipts, never a
            // new fstat on a producer whose native writer may already be positively closed.
            if(managed.seal.source!=authorization.inputSource||managed.seal.sha256!=attempt.input.digest.hex||
                managed.seal.sizeBytes!=attempt.input.bytes||(attempt.input.managedRef!=null&&attempt.input.managedRef!=managed.seal.ref))
                return attention("Original managed input seal differs; no path adoption")
        }else{
            if(attempt.input.managedRef!=null)return attention("Original managed input issuer is unavailable; recovery facts retained")
            store.validate(attempt.input)
        }
        val request=OperationRequest.ReplaceContent(attempt.source,attempt.input.location,false,authorization.consent)
        val job=workspace.jobs().get().singleOrNull{it.id==id&&it.request==request}
            ?: return attention("Actual job ID/request is absent or changed; input retained")
        if(job.state==JobState.COMPLETED&&(job.items.size!=1||job.items.single().state!=ItemState.COMPLETED))
            return attention("Completed job has incoherent final item receipts; input retained")
        if(job.state!=JobState.COMPLETED){
            val state=if(job.state in setOf(JobState.NEEDS_ATTENTION,JobState.FAILED,JobState.CANCELLED,JobState.PARTIALLY_COMPLETED))SaveState.NEEDS_ATTENTION else SaveState.TRACKING_JOB
            val next=record.copy(save=attempt.copy(state=state,failure=if(state==SaveState.NEEDS_ATTENTION) Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual observed job requires attention; immutable input retained") else null));withContext(NonCancellable){commit(next)};return snapshot(next)
        }
        val item=job.items.single();val checkpoint=item.checkpoint;val verified=checkpoint?.verification;val result=item.observedPathResult;val actual=result?.actual
        if(checkpoint?.phase!=TransferPhase.FINISHED||verified==null||actual==null||result.verification!=verified||
            verified.digest!=attempt.input.digest||verified.readBackBytes!=attempt.input.bytes||verified.destination.location!=attempt.source.location||
            checkpoint.publishedObject!=verified.destination||actual.location!=attempt.source.location||actual.interpretation!=authorization.consent.outputInterpretation||
            !result.checks.containsAll(listOf(ObservedPathCheck.DIRECT_NON_ATOMIC_WRITE,ObservedPathCheck.DESTINATION_SHA256_READ_BACK)))
            return attention("Observed completion lacks exact final byte/check receipts; immutable input retained")
        if(authorization.consent.sources.single().expected.evidence.revisionToken!=null&&actual.expected.evidence.revisionToken==null)
            return attention("Acknowledged write lost the chosen revision observation; no weaker operative baseline adopted")
        observedWriteResultMismatch(DirectoryEntry(actual.location,actual.expected.rawName,actual.expected.metadata,actual.expected.evidence),authorization.consent.sources.single())?.let {
            return attention("Final result does not preserve the chosen original target constraints")
        }
        val origin=record.observedOrigin ?: return attention("Original observed opening authority missing")
        val completed=record.copy(baselineDigest=attempt.input.digest,observedOrigin=origin.copy(operative=actual),
            save=attempt.copy(state=SaveState.COMPLETED,failure=null))
        val priorAuthority=store.inputAuthority(attempt.input.id) ?: return attention("Private input ledger missing; final facts retained in draft")
        val completedAuthority=priorAuthority.update(PrivateInputPhase.COMPLETED,id,job.state,verified,result)
        withContext(NonCancellable){retainInputAuthority(completedAuthority);commit(completed)}
        preparedObserved.entries.removeIf{it.value.draft==record.id&&it.value.attempt.input==attempt.input}
        // NOT_CONFIRMED observed publication never frees the immutable recovery input automatically.
        return snapshot(completed)
    }
    private suspend fun capability(record: DraftRecord, policy: SavePolicy): SaveCapability {
        if (record.observedOrigin != null) return SaveCapability(SaveAvailability.UNAVAILABLE,
            "Observed draft requires a separate explicit per-save target consent and non-atomic save path")
        if (record.source.evidence.objectToken == null || record.source.evidence.revisionToken == null)
            return SaveCapability(SaveAvailability.UNAVAILABLE, "Storage has no strong object/revision evidence")
        val caps = workspace.capabilities(record.source.location).get()
        if (policy == SavePolicy.REQUIRE_ATOMIC) return SaveCapability(
            if (caps[Capability.ATOMIC_REPLACE] is CapabilitySupport.Supported) SaveAvailability.UNAVAILABLE else SaveAvailability.EXPLICIT_WEAKER_CHOICE_REQUIRED,
            "Current ReplaceContent engine does not implement guaranteed atomic save; an explicit weaker choice is required")
        return SaveCapability(SaveAvailability.AVAILABLE_WITH_EXPLICIT_RISK,
            "Non-atomic request still requires the injected job engine's separately explicit policy and backend support; no CHECKED policy is enabled here")
    }
    suspend fun saveCapability(id: DraftId, policy: SavePolicy = SavePolicy.REQUIRE_ATOMIC): Outcome<SaveCapability> = operation { capability(load(id), policy) }
    suspend fun save(id: DraftId, policy: SavePolicy = SavePolicy.REQUIRE_ATOMIC): Outcome<EditorSnapshot> = operation {
        val record = load(id)
        if (record.save != null && record.save.state != SaveState.COMPLETED) fail(FailureCode.AMBIGUOUS_OUTCOME, "A prior save must be reconciled before another submit")
        val cap = capability(record, policy)
        if (cap.availability != SaveAvailability.AVAILABLE_WITH_EXPLICIT_RISK) fail(FailureCode.UNSUPPORTED, cap.reason)
        checkEvidence(workspace.inspect(record.source.location).get().evidence, record.source.evidence)
        if(ownedInputs.size>=64)fail(FailureCode.UNSUPPORTED,"Retained save preparation capacity is full")
        val bytes = encoded(record.text, record.format)
        val expectedDigest=sha(bytes);val expectedBytes=bytes.size.toLong();val token=UUID.randomUUID().toString()
        val context=InputPreparationContext(record,policy,expectedBytes,expectedDigest)
        try{reserveInputContext(token,context)}catch(primary:Throwable){bytes.fill(0);throw primary}
        try{
            val input=try{stageInput(token,context,bytes)}finally{bytes.fill(0)}
            context.stageReturned=true
            if(strongInputs.putIfAbsent(input.id,token)!=null)fail(FailureCode.CHANGED,"Strong-save input identity was already retained")
            val owner=ownedInputs[token]?:fail(FailureCode.IO,"Private stage returned without its original retained owner")
            val actual=owner.snapshot()
            if(actual.phase!=EditorInputPhase.SEALED||actual.input!=input||actual.expectedBytes!=expectedBytes||
                input.bytes!=expectedBytes||input.digest!=expectedDigest||input.location !is Location.Local)
                fail(FailureCode.CHANGED,"Actual retained strong-save input differs from the encoded draft")
            store.validate(input)
            val managed=store.managedInput(input)
            if(input.managedRef!=null&&managed==null)fail(FailureCode.CHANGED,"Original managed input is unavailable; no path fallback")
            val preparedAttempt=SaveAttempt(input,SourceObject(record.source.location,record.source.evidence),record.revision,policy,SaveState.PREPARED)
            val authority=managed?.let{
                if(!store.supportsInputLedger())fail(FailureCode.UNSUPPORTED,"Managed strong save requires its original durable private ledger")
                EditorInputAuthority.preparedStrong(record,preparedAttempt,it.seal).also{candidate->requireManagedSeal(candidate,it)}
            }
            val attempt=preparedAttempt.copy(state=SaveState.SUBMITTING)
            val submitting=record.copy(save=attempt)
            var submittingAuthority:EditorInputAuthority?=null
            withContext(NonCancellable){
                authority?.let{retainInputAuthority(it);submittingAuthority=it.update(PrivateInputPhase.SUBMITTING);retainInputAuthority(submittingAuthority!!)}
                commit(submitting)
                acknowledgeInputContext(token,context)
            }
            // Only the original actual catalog capability can enter the managed path.
            // A canceled/lost reply retains SUBMITTING and never triggers a replay.
            val request=OperationRequest.ReplaceContent(attempt.source,input.location,policy==SavePolicy.REQUIRE_ATOMIC)
            when(val submitted=managed?.let{workspace.submitManagedInput(request,it)}?:workspace.submit(request)){
                is Outcome.Success->{
                    val tracking=submitting.copy(save=attempt.copy(state=SaveState.TRACKING_JOB,jobId=submitted.value))
                    withContext(NonCancellable){submittingAuthority?.let{retainInputAuthority(it.update(PrivateInputPhase.TRACKING,submitted.value))};commit(tracking)}
                    snapshot(tracking)
                }
                is Outcome.Failed->{
                    val uncertain=submitting.copy(save=attempt.copy(state=SaveState.NEEDS_ATTENTION,
                        failure=Failure(submitted.failure.code,"Save submission failed or is uncertain; draft and editor input retained")))
                    withContext(NonCancellable){submittingAuthority?.let{retainInputAuthority(it.update(PrivateInputPhase.UNKNOWN))};commit(uncertain)}
                    snapshot(uncertain)
                }
            }
        }catch(error:Throwable){
            if(inputContexts.containsKey(token))inputFailures[token]=Failure(FailureCode.IO,"Strong-save staging/admission failed; original actual preparation retained")
            throw error
        }
    }
    suspend fun reconcileSave(id: DraftId): Outcome<EditorSnapshot> = operation {
        val record = load(id); val attempt = record.save ?: return@operation snapshot(record)
        if (attempt.state == SaveState.COMPLETED) return@operation snapshot(record)
        if (attempt.observedAuthorization != null) return@operation reconcileObservedLocked(record)
        suspend fun attention(message: String): EditorSnapshot {
            val updated = record.copy(save = attempt.copy(state = SaveState.NEEDS_ATTENTION, failure = Failure(FailureCode.AMBIGUOUS_OUTCOME, message)))
            commit(updated); return snapshot(updated)
        }
        val expected=OperationRequest.ReplaceContent(attempt.source,attempt.input.location,attempt.policy==SavePolicy.REQUIRE_ATOMIC)
        val managed=store.managedInput(attempt.input)
        var actualJob=attempt.jobId
        if(managed!=null) {
            val seal=managed.seal
            if(seal.source.location!=attempt.input.location||seal.sha256!=attempt.input.digest.hex||seal.sizeBytes!=attempt.input.bytes||
                (attempt.input.managedRef!=null&&attempt.input.managedRef!=seal.ref))
                return@operation attention("Original managed input seal differs; no path adoption")
            val claim=when(val inspected=workspace.inspectManagedInputClaim(managed)){
                is Outcome.Failed->return@operation attention("Original managed claim association is unavailable; no equal-request inference")
                is Outcome.Success->inspected.value
            }
            if(claim.seal!==seal||claim.request!=expected||(actualJob!=null&&actualJob!=claim.actualJob))
                return@operation attention("Original managed claim does not match this exact save")
            actualJob=claim.actualJob // Same live private capability + acknowledged catalog claim, never a request/ref search.
        }else {
            if(attempt.input.managedRef!=null)return@operation attention("Original managed input issuer is unavailable; recovered facts retained")
            if(actualJob==null)return@operation attention("No actual save admission ID; a unique equal request cannot identify this invocation")
            if(attempt.input.location !is Location.Local)return@operation attention("Private editor input is not Local; no backend fallback")
            store.validate(attempt.input)
        }
        val job=workspace.jobs().get().singleOrNull{it.id==actualJob&&it.request==expected}
            ?:return@operation attention("Actual acknowledged save job/request is absent or changed; input retained")
        var authority:EditorInputAuthority?=null
        if(managed!=null){
            val original=store.inputAuthority(attempt.input.id)
                ?:return@operation attention("Original strong-save input ledger is unavailable")
            if(!original.isStrong||original.request!=expected||original.input!=attempt.input||original.draft!=record.id||
                original.revision!=attempt.draftRevision||(original.job!=null&&original.job!=job.id))
                return@operation attention("Original strong-save ledger context differs")
            requireManagedSeal(original,managed)
            authority=when(original.phase){
                PrivateInputPhase.SUBMITTING,PrivateInputPhase.UNKNOWN->original.update(PrivateInputPhase.TRACKING,job.id,job.state)
                PrivateInputPhase.TRACKING->original.update(PrivateInputPhase.TRACKING,job.id,job.state)
                else->return@operation attention("Original strong-save ledger phase cannot acknowledge this job")
            }
            withContext(NonCancellable){retainInputAuthority(authority!!)}
        }
        if (job.state == JobState.COMPLETED && job.items.size == 1 && job.items.single().state == ItemState.COMPLETED) {
            val checkpoint = job.items.single().checkpoint
            val verified = checkpoint?.verification
            if (checkpoint?.phase != TransferPhase.FINISHED || verified == null || verified.destination.location != record.source.location ||
                verified.digest != attempt.input.digest || verified.readBackBytes != attempt.input.bytes || checkpoint.publishedObject?.evidence != verified.destination.evidence)
                return@operation attention("Save completion lacks matching final-byte verification; retain draft/input")
            val current = workspace.inspect(record.source.location).get()
            try { checkEvidence(current.evidence, verified.destination.evidence) } catch (e: EditorFailure) { return@operation attention("Saved source changed again; retain draft/input for reconciliation") }
            val completed = record.copy(source = verified.destination, baselineDigest = attempt.input.digest,
                save = attempt.copy(state = SaveState.COMPLETED, jobId = job.id, failure = null))
            withContext(NonCancellable){
                authority?.let{retainInputAuthority(it.update(PrivateInputPhase.COMPLETED,job.id,job.state,verified))}
                commit(completed) // durable completion BEFORE a separate reviewed disposition.
            }
            if(managed==null)try {
                store.release(attempt.input)
                strongInputs.remove(attempt.input.id)?.let{token->ownedInputs.remove(token);inputFailures.remove(token)}
            }catch(e:java.io.IOException){ /* Original owner and durable facts remain held. */ }
            // Genuine managed recovery bytes require their separate original reviewed
            // native/durable disposition; a completed save is not an unlink receipt.
            snapshot(completed)
        } else {
            val state = if (job.state in setOf(JobState.NEEDS_ATTENTION, JobState.FAILED, JobState.CANCELLED, JobState.PARTIALLY_COMPLETED)) SaveState.NEEDS_ATTENTION else SaveState.TRACKING_JOB
            val updated = record.copy(save = attempt.copy(state = state, jobId = job.id,
                failure = if (state == SaveState.NEEDS_ATTENTION) Failure(FailureCode.AMBIGUOUS_OUTCOME, "Save job requires attention; draft and input retained") else null))
            commit(updated); snapshot(updated)
        }
    }
    suspend fun close() {
        beginRetirement().get() // Direct callers also refuse before disabling this service.
        val caller = currentCoroutineContext()[Job]
        withContext(NonCancellable + Dispatchers.IO) {
            val active = synchronized(readLifecycleLock) {
                unusable = true // prevent queued/just-starting acquisitions before shutdown snapshot
                ownedReads.values.toList()
            }
            val viewerClosure=viewerCustody.closeAndJoin() // cancel/join before editor mutex / UI ACK wait
            for (slot in active) try { slot.reader?.abort() } catch (_: Throwable) { /* join/closure still required */ }
            for (job in active.mapNotNull { it.operation }.distinct()) {
                if (job === caller) fail(FailureCode.IO, "Cannot join the calling owned-read operation; close from its external owner")
                job.cancelAndJoin()
            }
            mutex.withLock {
                for (slot in ownedReads.values) {
                    val outcome = settleObservedRead(slot, signalAbort = true)
                    if (outcome is Outcome.Success) ownedReads.remove(slot.handle, slot)
                    else slot.failure = Failure(FailureCode.IO, "Owned reader remains unsettled; editor store ownership retained")
                }
                if (ownedReads.isNotEmpty()||viewerClosure is Outcome.Failed) fail(FailureCode.IO, "Editor close requires actual reader attention; owner retained")
                if (!closed.get()) {
                    for(review in inputReviews.values.toList())review.actualReview?.let{workspace.closeManagedInputDiscardReview(it).get()}
                    inputReviews.clear() // Reference metadata only; used native dispositions retain their own actual task/input.
                    store.close(); closed.set(true)
                }
            }
        }
    }
}
