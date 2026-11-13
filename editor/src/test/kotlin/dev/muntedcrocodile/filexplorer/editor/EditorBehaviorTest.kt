package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.io.RandomAccessFile

class EditorBehaviorTest {
    private fun <T> value(result: Outcome<T>): T = when (result) { is Outcome.Success -> result.value; is Outcome.Failed -> error(result.failure.message) }
    private inner class Fixture {
        val root = Files.createTempDirectory("filexplorer-editor-")
        val files = Files.createDirectory(root.resolve("files"))
        val drafts = root.resolve("drafts")
        val disk = DiskBackend()
        val registry = BackendRegistry(listOf(disk))
        var engine: DurableJobEngine? = null
        lateinit var workspace: FileWorkspace
        var editor: EditorService? = null
        suspend fun start(policy: MutationGuarantee = MutationGuarantee.CHECKED) {
            engine = DurableJobEngine.open(registry, FileJobJournal(root.resolve("jobs")), JobPolicy(policy))
            workspace = BackendFileWorkspace(registry, engine!!)
            reopen()
        }
        suspend fun reopen(selectedWorkspace: FileWorkspace = workspace, limits: EditorLimits = EditorLimits(), selectedStore: DraftStore? = null) {
            editor?.close(); editor = EditorService(selectedWorkspace, selectedStore ?: FileDraftStore(drafts), limits)
        }
        suspend fun file(bytes: ByteArray, name: String = "raw\nfile") = disk.location(Files.write(files.resolve(name), bytes))
        suspend fun open(location: Location, choice: EncodingChoice = EncodingChoice.AutoUnicode): DraftId = (value(editor!!.open(location, choice)) as OpenedDocument.Editable).id
        suspend fun reconciled(id: DraftId): EditorSnapshot = withTimeout(10_000) {
            var snapshot: EditorSnapshot
            do { delay(5); snapshot = value(editor!!.reconcileSave(id)) } while (snapshot.save?.state !in setOf(SaveState.COMPLETED, SaveState.NEEDS_ATTENTION))
            snapshot
        }
    }
    private suspend fun fixture(block: suspend (Fixture) -> Unit) {
        val f = Fixture()
        try { f.start(); block(f) } finally { f.editor?.close(); f.engine?.shutdown(); f.root.toFile().deleteRecursively() }
    }
    @Test fun untouchedUnicodeBomAndMixedNewlinesRoundTripExactly() = runBlocking { fixture { f ->
        val body = "a\r\nβ\n😀\rlast"
        for (format in listOf(TextFormat("UTF-8", ByteOrderMark.NONE), TextFormat("UTF-8", ByteOrderMark.UTF8),
            TextFormat("UTF-16LE", ByteOrderMark.UTF16_LE), TextFormat("UTF-16BE", ByteOrderMark.UTF16_BE), TextFormat("UTF-16LE", ByteOrderMark.NONE))) {
            val bytes = TextCodec.encode(body, format)
            val location = f.file(bytes)
            val id = f.open(location, if (format.charsetName == "UTF-16LE" && format.bom == ByteOrderMark.NONE) EncodingChoice.Utf16LE else EncodingChoice.AutoUnicode)
            val snapshot = value(f.editor!!.snapshot(id))
            assertEquals(body, snapshot.text); assertEquals(format, snapshot.format); assertFalse(snapshot.dirty)
            assertArrayEquals(bytes, TextCodec.encode(snapshot.text, snapshot.format))
        }
    } }
    @Test fun legacyRequiresExplicitSelectionAndNeverSilentlyEncodesReplacementCharacters() = runBlocking { fixture { f ->
        val bytes = byteArrayOf(0x80.toByte(), 0xE9.toByte(), 13, 10)
        val location = f.file(bytes)
        assertEquals(ReadOnlyReason.INVALID_ENCODING, (value(f.editor!!.open(location)) as OpenedDocument.ReadOnly).reason)
        val id = f.open(location, EncodingChoice.Legacy("windows-1252"))
        assertEquals("€é\r\n", value(f.editor!!.snapshot(id)).text)
        assertArrayEquals(bytes, TextCodec.encode(value(f.editor!!.snapshot(id)).text, value(f.editor!!.snapshot(id)).format))
        assertTrue(f.editor!!.edit(id, TextRange(0, 0), "😀") is Outcome.Failed)
        assertEquals("€é\r\n", value(f.editor!!.snapshot(id)).text)
    } }
    @Test fun malformedUnicodeBinaryAndConflictingBomStayReadOnly() = runBlocking { fixture { f ->
        for (bytes in listOf(byteArrayOf(0xC3.toByte(), 0x28), byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 65),
            byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte(), 0xED.toByte(), 0xA0.toByte(), 0x80.toByte()))) {
            assertEquals(ReadOnlyReason.INVALID_ENCODING, (value(f.editor!!.open(f.file(bytes))) as OpenedDocument.ReadOnly).reason)
        }
        for (bytes in listOf("%PDF-1.4\nASCII container".toByteArray(), byteArrayOf(65, 0, 66), byteArrayOf(65, 1, 66))) {
            assertEquals(ReadOnlyReason.BINARY, (value(f.editor!!.open(f.file(bytes))) as OpenedDocument.ReadOnly).reason)
        }
        val utf16 = f.file(TextCodec.encode("a", TextFormat("UTF-16LE", ByteOrderMark.UTF16_LE)))
        assertTrue(value(f.editor!!.open(utf16, EncodingChoice.Utf8)) is OpenedDocument.ReadOnly)
    } }
    @Test fun editUndoRedoAndExplicitFormatNewlineChangesSurvivePrivateReopen() = runBlocking { fixture { f ->
        val id = f.open(f.file("one\r\ntwo\nthree\rfour".toByteArray()))
        value(f.editor!!.edit(id, TextRange(0, 3), "ONE"))
        assertEquals("ONE\r\ntwo\nthree\rfour", value(f.editor!!.snapshot(id)).text)
        value(f.editor!!.changeNewlines(id, Newline.CRLF)); value(f.editor!!.changeFormat(id, TextFormat("UTF-16BE", ByteOrderMark.UTF16_BE)))
        f.reopen()
        assertEquals(ByteOrderMark.UTF16_BE, value(f.editor!!.snapshot(id)).format.bom)
        value(f.editor!!.undo(id)); assertEquals(ByteOrderMark.NONE, value(f.editor!!.snapshot(id)).format.bom)
        value(f.editor!!.undo(id)); assertEquals("ONE\r\ntwo\nthree\rfour", value(f.editor!!.snapshot(id)).text)
        value(f.editor!!.undo(id)); assertFalse(value(f.editor!!.snapshot(id)).dirty)
        value(f.editor!!.redo(id)); assertEquals("ONE\r\ntwo\nthree\rfour", value(f.editor!!.snapshot(id)).text)
        assertTrue(f.editor!!.edit(id, TextRange(0, 0), "\u0000") is Outcome.Failed)
    } }
    @Test fun utf16SurrogateBoundariesAndByteLimitsAreCheckedBeforeCommit() = runBlocking { fixture { f ->
        val id = f.open(f.file("a😀b".toByteArray()))
        assertTrue(f.editor!!.edit(id, TextRange(2, 3), "x") is Outcome.Failed)
        f.reopen(limits = EditorLimits(8, 512))
        assertTrue(f.editor!!.edit(id, TextRange(0, 0), "extra") is Outcome.Failed)
        assertEquals("a😀b", value(f.editor!!.snapshot(id)).text)
        value(f.editor!!.edit(id, TextRange(0, 1), "A"))
        assertTrue(value(f.editor!!.snapshot(id)).canUndo)
    } }
    @Test fun sparseLineAnchorsInvalidateAfterEditsAndHugeLineSegmentsStayBounded() = runBlocking { fixture { f ->
        val body = (0..800).joinToString("\r\n") { "line$it" }
        val id = f.open(f.file(body.toByteArray()))
        assertEquals(body.indexOf("line512"), value(f.editor!!.goToLine(id, 513)))
        assertEquals(body.indexOf("line256"), value(f.editor!!.goToLine(id, 257)))
        value(f.editor!!.edit(id, TextRange(0, 0), "new\r\n"))
        assertEquals(body.indexOf("line512") + 5, value(f.editor!!.goToLine(id, 514)))
        val huge = f.open(f.file(("x".repeat(200_000) + "\r\nnext").toByteArray()))
        val segment = value(f.editor!!.lineSegment(huge, 1, 100_000, 128))
        assertEquals(128, segment.text.length); assertTrue(segment.continued); assertNull(segment.newline)
        assertEquals("\r\n", value(f.editor!!.lineSegment(huge, 1, 199_999)).newline)
        assertEquals("next", value(f.editor!!.lineSegment(huge, 2)).text)
    } }
    @Test fun literalAndBoundedRegexReplaceAreExplicitCancellableAndUndoable() = runBlocking { fixture { f ->
        val id = f.open(f.file("alpha=1\r\nbeta=22\nalpha=3".toByteArray()))
        val literal = value(f.editor!!.find(id, FindQuery.Literal("alpha")))
        assertEquals(2, literal.ranges.size)
        value(f.editor!!.replaceFound(id, literal, "key"))
        assertEquals("key=1\r\nbeta=22\nkey=3", value(f.editor!!.snapshot(id)).text)
        assertTrue(f.editor!!.replaceFound(id, literal, "stale") is Outcome.Failed)
        value(f.editor!!.undo(id))
        val regex = value(f.editor!!.find(id, FindQuery.BoundedRegex("[a-z]+=[0-9]+", RegexScope.EXPLICIT_FIXED_WINDOWS)))
        assertEquals(3, regex.ranges.size); assertEquals(FindScope.FIXED_WINDOWS, regex.scope); assertFalse(regex.documentExhaustive)
        assertTrue(f.editor!!.replaceFound(id, regex, "$1") is Outcome.Failed)
        value(f.editor!!.replaceWindowMatches(id, regex, "$1"))
        assertEquals("$1\r\n$1\n$1", value(f.editor!!.snapshot(id)).text) // replacement is literal, not a template
        assertTrue(f.editor!!.find(id, FindQuery.BoundedRegex("(a)\\1", RegexScope.EXPLICIT_FIXED_WINDOWS)) is Outcome.Failed)
        assertTrue(f.editor!!.find(id, FindQuery.BoundedRegex("a{1000}", RegexScope.EXPLICIT_FIXED_WINDOWS)) is Outcome.Failed)
        val limited = value(f.editor!!.find(id, FindQuery.Literal("$1"), 1))
        assertFalse(limited.completeForScope); assertTrue(f.editor!!.replaceFound(id, limited, "x") is Outcome.Failed)
    } }
    @Test fun regexHasWindowSemanticsAndNestedRepetitionDoesNotBacktrackExponentially() = runBlocking { fixture { f ->
        val id = f.open(f.file(("a".repeat(200_000) + "!").toByteArray()))
        withTimeout(3000) { assertTrue(value(f.editor!!.find(id, FindQuery.BoundedRegex("(a+)+z", RegexScope.EXPLICIT_FIXED_WINDOWS))).ranges.isEmpty()) }
        val boundary = f.open(f.file(("x".repeat(8191) + "ab").toByteArray()))
        val scoped = value(f.editor!!.find(boundary, FindQuery.BoundedRegex("ab", RegexScope.EXPLICIT_FIXED_WINDOWS)))
        assertTrue(scoped.ranges.isEmpty()); assertFalse(scoped.documentExhaustive); assertEquals(8192, scoped.windowChars)
        val literal = value(f.editor!!.find(boundary, FindQuery.Literal("ab")))
        assertEquals(1, literal.ranges.size); assertTrue(literal.documentExhaustive)
        val unboundedWithinWindows = value(f.editor!!.find(id, FindQuery.BoundedRegex("a+", RegexScope.EXPLICIT_FIXED_WINDOWS)))
        assertTrue(unboundedWithinWindows.ranges.size > 1); assertFalse(unboundedWithinWindows.documentExhaustive)
        assertTrue(unboundedWithinWindows.ranges.all { it.end - it.start <= 8192 })
        assertTrue(f.editor!!.replaceFound(id, unboundedWithinWindows, "x") is Outcome.Failed)
        val multiline = f.open(f.file(("x".repeat(8191) + "ab\nc").toByteArray()))
        val scopedMultiline = value(f.editor!!.find(multiline, FindQuery.BoundedRegex("ab\nc", RegexScope.EXPLICIT_FIXED_WINDOWS)))
        assertTrue(scopedMultiline.ranges.isEmpty()); assertFalse(scopedMultiline.documentExhaustive)
        val child = async { f.editor!!.find(id, FindQuery.Literal("not present")) }; child.cancelAndJoin()
        assertEquals(200_001, value(f.editor!!.snapshot(id)).text.length)
    } }
    @Test fun syntaxCursorCarriesStringAndCommentStateAndRejectsStaleRevisions() = runBlocking { fixture { f ->
        val id = f.open(f.file("key = \"long string\" # comment\ntrue".toByteArray()))
        val revision = value(f.editor!!.snapshot(id)).revision
        var cursor = SyntaxCursor(revision); val kinds = mutableSetOf<SpanKind>()
        do { val chunk = value(f.editor!!.syntax(id, cursor, 8)); kinds += chunk.spans.map { it.kind }; cursor = chunk.next } while (!chunk.complete)
        assertTrue(SpanKind.STRING in kinds); assertTrue(SpanKind.COMMENT in kinds); assertTrue(SpanKind.KEYWORD in kinds)
        value(f.editor!!.edit(id, TextRange(0, 0), "x"))
        assertTrue(f.editor!!.syntax(id, cursor) is Outcome.Failed)
    } }
    @Test fun oversizedUnknownSizeAndOverFourGiBUseReadOnlyBoundedViewer() = runBlocking { fixture { f ->
        val hugePath = f.files.resolve("sparse")
        RandomAccessFile(hugePath.toFile(), "rw").use { it.setLength(4L * 1024 * 1024 * 1024 + 7) }
        val huge = value(f.editor!!.open(f.disk.location(hugePath))) as OpenedDocument.ReadOnly
        assertEquals(ReadOnlyReason.TOO_LARGE, huge.reason)
        var received = 0
        try { huge.viewer.bytes(1024) { assertTrue(it.size <= 1024); received += it.size; if (received >= 4096) throw CancellationException("bounded test stop") }; fail("Must stop") }
        catch (expected: CancellationException) { }
        assertEquals(4096, received)
        val location = f.file("x".repeat(10_000).toByteArray())
        var readBytes = 0
        val unknown = object : FileWorkspace by f.workspace {
            override suspend fun inspect(location: Location): Outcome<DirectoryEntry> = when (val result = f.workspace.inspect(location)) {
                is Outcome.Failed -> result
                is Outcome.Success -> Outcome.Success(result.value.copy(metadata = result.value.metadata.copy(sizeBytes = unknown())))
            }
            override suspend fun openRead(location: Location, expected: ObjectEvidence?, offsetBytes: Long): Outcome<ContentReader> {
                val reader = value(f.workspace.openRead(location, expected, offsetBytes))
                return Outcome.Success(object : ContentReader {
                    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int = reader.read(buffer, offset, length).also { if (it > 0) readBytes += it }
                    override fun close() = reader.close()
                })
            }
        }
        f.reopen(unknown, EditorLimits(1024))
        assertEquals(ReadOnlyReason.TOO_LARGE, (value(f.editor!!.open(location)) as OpenedDocument.ReadOnly).reason)
        assertEquals(1025, readBytes)
    } }
    @Test fun viewerDecodesSplitUtf16AndEnormousLinesWithoutNormalizingOrBufferingThem() = runBlocking { fixture { f ->
        val body = "α".repeat(50_000) + "\r\nβ\rγ\n😀"
        val bytes = TextCodec.encode(body, TextFormat("UTF-16LE", ByteOrderMark.UTF16_LE))
        val location = f.file(bytes)
        f.reopen(limits = EditorLimits(64))
        val viewer = (value(f.editor!!.open(location)) as OpenedDocument.ReadOnly).viewer
        val reconstructed = StringBuilder(); var max = 0
        value(viewer.text { chunk -> max = maxOf(max, chunk.text.length); reconstructed.append(chunk.text) })
        assertEquals(body, reconstructed.toString()); assertTrue(max <= 4096)
        val raw = java.io.ByteArrayOutputStream(); value(viewer.bytes(7) { raw.write(it) }); assertArrayEquals(bytes, raw.toByteArray())
    } }
    @Test fun defaultSaveRequiresExplicitWeakerChoiceAndDoesNotStageOrSubmit() = runBlocking { fixture { f ->
        val location = f.file("original".toByteArray()); val id = f.open(location)
        value(f.editor!!.edit(id, TextRange(0, 8), "edited"))
        assertEquals(SaveAvailability.EXPLICIT_WEAKER_CHOICE_REQUIRED, value(f.editor!!.saveCapability(id)).availability)
        assertTrue(f.editor!!.save(id) is Outcome.Failed); assertTrue(value(f.workspace.jobs()).isEmpty())
        Files.newDirectoryStream(f.drafts, "input-*").use { assertFalse(it.iterator().hasNext()) }
        assertEquals("original", Files.readString(f.disk.path(location)))
    } }
    @Test fun utf16MixedNewlineSaveIsByteExactAndRetainsDraftAfterReconstruction() = runBlocking { fixture { f ->
        val format = TextFormat("UTF-16LE", ByteOrderMark.UTF16_LE)
        val location = f.file(TextCodec.encode("a\r\nβ\nlast\r", format)); val id = f.open(location)
        value(f.editor!!.edit(id, TextRange(0, 1), "A"))
        val submitted = value(f.editor!!.save(id, SavePolicy.EXPLICIT_NON_ATOMIC_RISK))
        val input = submitted.save!!.input
        val completed = f.reconciled(id)
        assertEquals(SaveState.COMPLETED, completed.save!!.state); assertFalse(completed.dirty)
        assertArrayEquals(TextCodec.encode("A\r\nβ\nlast\r", format), Files.readAllBytes(f.disk.path(location)))
        assertFalse(Files.exists(f.disk.path(input.location)))
        f.reopen()
        assertEquals("A\r\nβ\nlast\r", value(f.editor!!.snapshot(id)).text)
        assertEquals(SaveState.COMPLETED, value(f.editor!!.snapshot(id)).save!!.state)
    } }
    @Test fun changedExternalSourceFailsPreflightWithoutDiscardingDraft() = runBlocking { fixture { f ->
        val location = f.file("original".toByteArray()); val id = f.open(location)
        value(f.editor!!.edit(id, TextRange(0, 8), "draft edit"))
        val replacement = Files.writeString(f.files.resolve("replacement"), "external")
        Files.move(replacement, f.disk.path(location), StandardCopyOption.REPLACE_EXISTING)
        assertEquals(FailureCode.CHANGED, (f.editor!!.save(id, SavePolicy.EXPLICIT_NON_ATOMIC_RISK) as Outcome.Failed).failure.code)
        f.reopen()
        assertEquals("draft edit", value(f.editor!!.snapshot(id)).text); assertEquals("external", Files.readString(f.disk.path(location)))
        assertTrue(value(f.workspace.jobs()).isEmpty())
    } }
    @Test fun lostSubmitAcknowledgementCannotBeReconstructedFromUniqueEqualReopenedJobAndNeverResubmits() = runBlocking { fixture { f ->
        val location = f.file("original".toByteArray()); val id = f.open(location)
        value(f.editor!!.edit(id, TextRange(0, 8), "edited"))
        var submits = 0
        val lost = object : FileWorkspace by f.workspace {
            override suspend fun submit(request: OperationRequest): Outcome<JobId> { submits++; value(f.workspace.submit(request)); throw CancellationException("Injected lost acknowledgement") }
        }
        f.reopen(lost)
        try { f.editor!!.save(id, SavePolicy.EXPLICIT_NON_ATOMIC_RISK); fail("Reply must be lost") } catch (expected: CancellationException) { }
        assertEquals(SaveState.SUBMITTING, value(f.editor!!.snapshot(id)).save!!.state)
        withTimeout(10_000) {
            while (value(f.workspace.jobs()).single().state !in setOf(JobState.COMPLETED, JobState.NEEDS_ATTENTION)) delay(5)
        }
        f.editor!!.close(); f.engine!!.shutdown()
        f.engine = DurableJobEngine.open(f.registry, FileJobJournal(f.root.resolve("jobs")))
        f.workspace = BackendFileWorkspace(f.registry, f.engine!!)
        f.reopen()
        val retained=f.reconciled(id)
        assertEquals(SaveState.NEEDS_ATTENTION,retained.save!!.state)
        assertNull(retained.save.jobId)
        assertTrue(Files.exists(f.disk.path(retained.save!!.input.location)))
        assertEquals(1, submits); assertEquals(1, value(f.workspace.jobs()).size)
        assertEquals("edited", Files.readString(f.disk.path(location)))
    } }
    @Test fun strongSaveNeverReconcilesAQueueFactWithDifferentObservedPathConsent() = runBlocking { fixture { f ->
        val location = f.file("original".toByteArray()); val id = f.open(location)
        val chosen = value(f.disk.inspect(location))
        val parent = value(f.disk.inspect(f.disk.location(f.files)))
        value(f.editor!!.edit(id, TextRange(0, 8), "edited"))
        val submitted = value(f.editor!!.save(id, SavePolicy.EXPLICIT_NON_ATOMIC_RISK))
        withTimeout(10_000) { while (value(f.workspace.jobs()).single().state != JobState.COMPLETED) delay(2) }
        val consent = ObservedPathConsent(listOf(ObservedPathSource(location, PathObservation.from(chosen))),
            ObservedPathDirectory(parent.location, PathObservation.from(parent)), java.time.Instant.now())
        // Keep the actual completed disk job/receipt, but present a different request contract.
        // Identical input/source facts do not grant the editor this weaker choice.
        val differentContract = object : FileWorkspace by f.workspace {
            override suspend fun jobs(): Outcome<List<JobSnapshot>> = Outcome.Success(value(f.workspace.jobs()).map { job ->
                job.copy(request = (job.request as OperationRequest.ReplaceContent).copy(observedPath = consent))
            })
        }
        f.reopen(differentContract)
        val actual = value(f.editor!!.reconcileSave(id))
        assertEquals(SaveState.NEEDS_ATTENTION, actual.save!!.state)
        assertTrue(Files.exists(f.disk.path(submitted.save!!.input.location)))
        assertEquals("edited", Files.readString(f.disk.path(location)))
        assertEquals(1, value(f.workspace.jobs()).size)
    } }
    @Test fun uncertainRejectedSubmitRetainsImmutableInputAndDraftWithoutBlindRetry() = runBlocking { fixture { f ->
        val location = f.file("original".toByteArray()); val id = f.open(location)
        value(f.editor!!.edit(id, TextRange(0, 8), "draft"))
        var submits = 0
        val failed = object : FileWorkspace by f.workspace {
            override suspend fun submit(request: OperationRequest): Outcome<JobId> { submits++; return Outcome.Failed(Failure(FailureCode.IO, "Injected failure")) }
        }
        f.reopen(failed)
        val pending = value(f.editor!!.save(id, SavePolicy.EXPLICIT_NON_ATOMIC_RISK)); val input = pending.save!!.input
        assertEquals(SaveState.NEEDS_ATTENTION, pending.save.state)
        assertTrue(Files.exists(f.disk.path(input.location)))
        assertEquals(0, (Files.getAttribute(f.disk.path(input.location), "unix:mode") as Int) and 0x92) // immutable permissions, no write bits
        f.reopen()
        assertEquals(SaveState.NEEDS_ATTENTION, value(f.editor!!.reconcileSave(id)).save!!.state)
        assertTrue(f.editor!!.save(id, SavePolicy.EXPLICIT_NON_ATOMIC_RISK) is Outcome.Failed)
        assertEquals(1, submits); assertEquals("original", Files.readString(f.disk.path(location)))
        assertEquals("draft", value(f.editor!!.snapshot(id)).text); assertTrue(Files.exists(f.disk.path(input.location)))
    } }
    @Test fun explicitWeakerEditorRequestNeverEnablesCheckedPolicyInTheJobEngine() = runBlocking { fixture { f ->
        f.editor!!.close(); f.engine!!.shutdown(); f.editor = null
        f.start(MutationGuarantee.CONDITIONAL)
        val location = f.file("original".toByteArray()); val id = f.open(location)
        value(f.editor!!.edit(id, TextRange(0, 8), "draft"))
        val submitted = value(f.editor!!.save(id, SavePolicy.EXPLICIT_NON_ATOMIC_RISK))
        assertEquals(SaveState.NEEDS_ATTENTION, f.reconciled(id).save!!.state)
        assertEquals("original", Files.readString(f.disk.path(location)))
        assertTrue(Files.exists(f.disk.path(submitted.save!!.input.location)))
    } }
    @Test fun editsDuringInFlightSaveSurviveReopenAndRemainDirtyAfterOlderJobCompletes() = runBlocking { fixture { f ->
        val location = f.file("original".toByteArray()); val id = f.open(location)
        value(f.editor!!.edit(id, TextRange(0, 8), "save this"))
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.disk.beforeRead = { read, _ -> if (read is Location.Local && Paths.get(read.navigationPath.value).parent == f.drafts) { entered.complete(Unit); release.await() } }
        val pending = value(f.editor!!.save(id, SavePolicy.EXPLICIT_NON_ATOMIC_RISK))
        withTimeout(10_000) { entered.await() }
        assertTrue(Files.exists(f.disk.path(pending.save!!.input.location)))
        value(f.editor!!.edit(id, TextRange(0, 9), "later edit"))
        f.reopen(); release.complete(Unit)
        val completed = f.reconciled(id)
        assertEquals(SaveState.COMPLETED, completed.save!!.state); assertEquals("later edit", completed.text); assertTrue(completed.dirty)
        assertEquals("save this", Files.readString(f.disk.path(location)))
    } }
    @Test fun privateDraftCommitFailureDisablesOwnerAndLastDurableDraftReopens() = runBlocking { fixture { f ->
        val location = f.file("original".toByteArray()); val id = f.open(location)
        f.editor!!.close(); f.editor = null
        val diskStore = FileDraftStore(f.drafts)
        val failing = object : DraftStore by diskStore { override suspend fun commit(record: DraftRecord) { throw java.io.IOException("Injected private commit failure") } }
        f.reopen(selectedStore = failing)
        assertTrue(f.editor!!.edit(id, TextRange(0, 8), "lost") is Outcome.Failed)
        assertTrue(f.editor!!.edit(id, TextRange(0, 8), "must not continue") is Outcome.Failed)
        f.reopen()
        assertEquals("original", value(f.editor!!.snapshot(id)).text); assertEquals("original", Files.readString(f.disk.path(location)))
    } }
    @Test fun weakEvidenceStaysReadOnlyAndExpectedTokensAreNeverOmittedForRemoteReads() = runBlocking { fixture { f ->
        val location = f.file("text".toByteArray())
        f.disk.weakEvidence = true
        var seen: ObjectEvidence? = null
        val strict = object : FileWorkspace by f.workspace {
            override suspend fun openRead(location: Location, expected: ObjectEvidence?, offsetBytes: Long): Outcome<ContentReader> {
                seen = expected
                return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Fixture refuses weak evidence"))
            }
        }
        f.reopen(strict)
        val opened = value(f.editor!!.open(location)) as OpenedDocument.ReadOnly
        assertEquals(ReadOnlyReason.WEAK_EVIDENCE, opened.reason)
        assertTrue(value(f.editor!!.drafts()).isEmpty())
        assertTrue(opened.viewer.bytes { fail("No forced unversioned read") } is Outcome.Failed)
        assertNotNull(seen); assertNull(seen!!.objectToken)
    } }
    @Test fun boundedUndoHistoryReportsEvictionInsteadOfPretendingUnlimitedUndo() = runBlocking { fixture { f ->
        f.reopen(limits = EditorLimits(1024, 0))
        val id = f.open(f.file("original".toByteArray()))
        val edited = value(f.editor!!.edit(id, TextRange(0, 8), "changed"))
        assertTrue(edited.historyLimited); assertFalse(edited.canUndo); assertTrue(f.editor!!.undo(id) is Outcome.Failed)
    } }
    @Test fun exactOpaqueAddressAndEvidenceProvenanceSurviveReopenedDraft() = runBlocking { fixture { f ->
        val local = f.file("opaque text\r\n".toByteArray())
        val document = Location.Document("content://fixture/tree/root%3Araw/document/id%2F%25?flag=a%2fb", "content://fixture/tree/root%3Araw")
        val actual = value(f.workspace.inspect(local))
        val evidence = actual.evidence.copy(sizeBytes = Metadata.Synthetic(13L, "fixture reported access view"))
        val mapped = object : FileWorkspace by f.workspace {
            override suspend fun inspect(location: Location): Outcome<DirectoryEntry> = if (location == document) Outcome.Success(actual.copy(location = document, evidence = evidence)) else f.workspace.inspect(location)
            override suspend fun openRead(location: Location, expected: ObjectEvidence?, offsetBytes: Long): Outcome<ContentReader> {
                assertEquals(document, location); assertEquals(evidence, expected)
                return f.workspace.openRead(local, expected, offsetBytes)
            }
        }
        f.reopen(mapped)
        val id = f.open(document)
        f.reopen(mapped)
        val source = value(f.editor!!.snapshot(id)).source
        assertEquals(document, source.location); assertEquals(evidence, source.evidence)
        assertTrue(source.evidence.sizeBytes is Metadata.Synthetic)
    } }
    @Test fun ambiguousDuplicateActualJobsRetainDraftAndInputWithoutChoosingOrResubmitting() = runBlocking { fixture { f ->
        val location = f.file("original".toByteArray()); val id = f.open(location)
        value(f.editor!!.edit(id, TextRange(0, 8), "draft"))
        f.disk.beforeRead = { read, _ -> if (read is Location.Local && Paths.get(read.navigationPath.value).parent == f.drafts) awaitCancellation() }
        val duplicated = object : FileWorkspace by f.workspace {
            override suspend fun submit(request: OperationRequest): Outcome<JobId> {
                value(f.workspace.submit(request)); value(f.workspace.submit(request))
                throw CancellationException("Injected external duplicate and lost receipt")
            }
        }
        f.reopen(duplicated)
        try { f.editor!!.save(id, SavePolicy.EXPLICIT_NON_ATOMIC_RISK); fail("Lost receipt") } catch (expected: CancellationException) { }
        f.reopen()
        val ambiguous = value(f.editor!!.reconcileSave(id))
        assertEquals(SaveState.NEEDS_ATTENTION, ambiguous.save!!.state)
        assertTrue(Files.exists(f.disk.path(ambiguous.save.input.location)))
        assertTrue(f.editor!!.save(id, SavePolicy.EXPLICIT_NON_ATOMIC_RISK) is Outcome.Failed)
        assertEquals(2, value(f.workspace.jobs()).size); assertEquals("draft", ambiguous.text)
    } }
    @Test fun corruptPrivateDraftNeverBecomesEmptyTextOrSuccessfulRecovery() = runBlocking { fixture { f ->
        val id = f.open(f.file("retain this".toByteArray()))
        f.editor!!.close()
        Files.write(f.drafts.resolve("draft-${id.value}.bin"), ByteArray(80))
        f.reopen()
        assertTrue(f.editor!!.snapshot(id) is Outcome.Failed)
        assertEquals(listOf(id), value(f.editor!!.drafts()))
    } }
    @Test fun activeBoundedRegexCancellationLeavesNoBackgroundSearchOrChangedDraft() = runBlocking { fixture { f ->
        val body = "a".repeat(2_000_000)
        val id = f.open(f.file(body.toByteArray()))
        val work = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            FindEngine.find(body, 0, FindQuery.BoundedRegex("(a+)+z", RegexScope.EXPLICIT_FIXED_WINDOWS), 16)
        }
        withTimeout(2000) { work.cancelAndJoin() }
        assertTrue(work.isCancelled); assertEquals(body.length, value(f.editor!!.snapshot(id)).text.length)
        assertFalse(value(f.editor!!.snapshot(id)).dirty)
    } }
    @Test fun externalEditAfterDurableSaveBeforeEditorAckRetainsDraftAndInputForAttention() = runBlocking { fixture { f ->
        val location = f.file("original".toByteArray()); val id = f.open(location)
        value(f.editor!!.edit(id, TextRange(0, 8), "edited"))
        val submitted = value(f.editor!!.save(id, SavePolicy.EXPLICIT_NON_ATOMIC_RISK))
        withTimeout(10_000) { while (value(f.workspace.jobs()).single().state !in setOf(JobState.COMPLETED, JobState.NEEDS_ATTENTION)) delay(5) }
        Files.writeString(f.disk.path(location), "later external content")
        f.reopen()
        val attention = value(f.editor!!.reconcileSave(id))
        assertEquals(SaveState.NEEDS_ATTENTION, attention.save!!.state)
        assertEquals("edited", attention.text); assertTrue(attention.dirty)
        assertTrue(Files.exists(f.disk.path(submitted.save!!.input.location)))
        assertEquals("later external content", Files.readString(f.disk.path(location)))
    } }
    @Test fun falselySmallMetadataCannotBypassEncodedSourceByteBudget() = runBlocking { fixture { f ->
        val bytes = TextCodec.encode("x".repeat(80), TextFormat("UTF-16LE", ByteOrderMark.UTF16_LE))
        val location = f.file(bytes)
        var streamed = 0
        val falseSize = object : FileWorkspace by f.workspace {
            override suspend fun inspect(location: Location): Outcome<DirectoryEntry> {
                val entry = value(f.workspace.inspect(location))
                return Outcome.Success(entry.copy(metadata = entry.metadata.copy(sizeBytes = Metadata.Reported(1L))))
            }
            override suspend fun openRead(location: Location, expected: ObjectEvidence?, offsetBytes: Long): Outcome<ContentReader> {
                val reader = value(f.workspace.openRead(location, expected, offsetBytes))
                return Outcome.Success(object : ContentReader {
                    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int = reader.read(buffer, offset, length).also { if (it > 0) streamed += it }
                    override fun close() = reader.close()
                })
            }
        }
        f.reopen(falseSize, EditorLimits(editingBytes = 100)) // 80 visible characters fit, 162 encoded source bytes do not
        assertEquals(ReadOnlyReason.TOO_LARGE, (value(f.editor!!.open(location)) as OpenedDocument.ReadOnly).reason)
        assertEquals(101, streamed); assertTrue(value(f.editor!!.drafts()).isEmpty())
    } }
}
