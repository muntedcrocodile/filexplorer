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
    val historyLimited: Boolean, val save: SaveAttempt?) {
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
class EditorService(private val workspace: FileWorkspace, private val store: DraftStore,
    private val limits: EditorLimits = EditorLimits()) {
    private val mutex = Mutex()
    private val indexes = mutableMapOf<DraftId, Pair<Long, LineIndex>>()
    @Volatile private var unusable = false
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
    private suspend fun <T> operation(action: suspend () -> T): Outcome<T> = withContext(Dispatchers.IO) { result {
        mutex.withLock { if (unusable) fail(FailureCode.IO, "Editor owner is closed or private commit failed; reopen drafts"); action() }
    } }
    private suspend fun commit(record: DraftRecord, changedOffset: Int? = null) {
        try { store.commit(record) } catch (e: Exception) { unusable = true; throw e }
        indexes[record.id]?.let { (_, index) -> if (changedOffset != null) index.invalidate(changedOffset); indexes[record.id] = record.revision to index }
    }
    private suspend fun load(id: DraftId) = store.load(id)?.also {
        if (TextCodec.encode(it.text, it.format).size > limits.editingBytes) fail(FailureCode.UNSUPPORTED, "Draft exceeds the configured editing limit; retain it and increase the limit explicitly")
    } ?: fail(FailureCode.NOT_FOUND, "Draft not found")
    private fun snapshot(record: DraftRecord) = EditorSnapshot(record.id, record.source, record.text, record.format, record.revision,
        record.contentDigest != record.baselineDigest, record.undo.isNotEmpty(), record.redo.isNotEmpty(), record.historyLimited, record.save)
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
        workspace.openRead(location, observed.evidence, 0).get().use { reader ->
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
    private suspend fun capability(record: DraftRecord, policy: SavePolicy): SaveCapability {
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
        val bytes = encoded(record.text, record.format)
        val input = store.stage(bytes); store.validate(input)
        val attempt = SaveAttempt(input, SourceObject(record.source.location, record.source.evidence), record.revision, policy, SaveState.SUBMITTING)
        val submitting = record.copy(save = attempt); commit(submitting)
        // Cancellation/lost reply leaves SUBMITTING with unique input identity. Never submit twice.
        when (val submitted = workspace.submit(OperationRequest.ReplaceContent(attempt.source, input.location, policy == SavePolicy.REQUIRE_ATOMIC))) {
            is Outcome.Success -> {
                val tracking = submitting.copy(save = attempt.copy(state = SaveState.TRACKING_JOB, jobId = submitted.value)); commit(tracking); snapshot(tracking)
            }
            is Outcome.Failed -> {
                val uncertain = submitting.copy(save = attempt.copy(state = SaveState.NEEDS_ATTENTION,
                    failure = Failure(submitted.failure.code, "Save submission failed or is uncertain; draft and editor input retained")))
                commit(uncertain); snapshot(uncertain)
            }
        }
    }
    suspend fun reconcileSave(id: DraftId): Outcome<EditorSnapshot> = operation {
        val record = load(id); val attempt = record.save ?: return@operation snapshot(record)
        if (attempt.state == SaveState.COMPLETED) return@operation snapshot(record)
        store.validate(attempt.input)
        val jobs = workspace.jobs().get()
        val matches = jobs.filter { job ->
            val request = job.request as? OperationRequest.ReplaceContent
            request != null && request.observedPath == null && request.source == attempt.source && request.stagedContent == attempt.input.location &&
                request.requireAtomic == (attempt.policy == SavePolicy.REQUIRE_ATOMIC)
        }
        suspend fun attention(message: String): EditorSnapshot {
            val updated = record.copy(save = attempt.copy(state = SaveState.NEEDS_ATTENTION, failure = Failure(FailureCode.AMBIGUOUS_OUTCOME, message)))
            commit(updated); return snapshot(updated)
        }
        if (matches.size != 1) return@operation attention("Save job is missing or ambiguous; no automatic resubmit")
        val job = matches.single()
        if (attempt.jobId != null && job.id != attempt.jobId) return@operation attention("Save job acknowledgement does not match staged input")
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
            commit(completed) // durable completion BEFORE freeing immutable input; draft/history are retained
            try { store.release(attempt.input) } catch (e: java.io.IOException) { /* Retained orphan is safer than discarding recovery facts. */ }
            snapshot(completed)
        } else {
            val state = if (job.state in setOf(JobState.NEEDS_ATTENTION, JobState.FAILED, JobState.CANCELLED, JobState.PARTIALLY_COMPLETED)) SaveState.NEEDS_ATTENTION else SaveState.TRACKING_JOB
            val updated = record.copy(save = attempt.copy(state = state, jobId = job.id,
                failure = if (state == SaveState.NEEDS_ATTENTION) Failure(FailureCode.AMBIGUOUS_OUTCOME, "Save job requires attention; draft and input retained") else null))
            commit(updated); snapshot(updated)
        }
    }
    suspend fun close() = withContext(NonCancellable + Dispatchers.IO) { mutex.withLock { if (closed.compareAndSet(false, true)) { unusable = true; store.close() } } }
}
