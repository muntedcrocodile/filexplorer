package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.time.Instant

class ObservedPathJobsTest {
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error("Unexpected ${failure.code}: ${failure.message}") }
    private inner class Fixture {
        val root = Files.createTempDirectory("observed-jobs-")
        val user = Files.createDirectory(root.resolve("user")); val sources = Files.createDirectory(user.resolve("input")); val output = Files.createDirectory(user.resolve("output"))
        val privateRoot = Files.createDirectory(root.resolve("private")); val journal = root.resolve("journal")
        var weak = ObservedDiskBackend(user)
        val strong = DiskBackend()
        val privateBackend = object : StorageBackend by strong { override fun accepts(location: Location) = location is Location.Local && Paths.get(location.navigationPath.value).startsWith(privateRoot) }
        var engine: DurableJobEngine? = null
        fun registry() = BackendRegistry(listOf(weak, privateBackend))
        val files get() = BackendFileWorkspace(registry(), engine!!)
        suspend fun open(resetBackend: Boolean = false) { engine?.shutdown(); if (resetBackend) weak = ObservedDiskBackend(user); engine = DurableJobEngine.open(registry(), FileJobJournal(journal)) }
        suspend fun source(path: Path): ObservedPathSource = files.inspect(weak.location(path)).ok().let { ObservedPathSource(it.location, PathObservation.from(it)) }
        suspend fun consent(sources: List<ObservedPathSource>, parent: Boolean = true, limits: ObservedPathLimits = ObservedPathLimits()) =
            ObservedPathConsent(sources, if (parent) source(output).let { ObservedPathDirectory(it.location, it.expected) } else null, Instant.now(), limits)
        suspend fun copy(sources: List<ObservedPathSource>, consent: ObservedPathConsent? = null): Outcome<JobId> = files.submit(OperationRequest.Copy(
            sources.map { SourceObject(it.location, it.expected.evidence) }, weak.location(output), TransferOptions(CopyVerification.SHA256_READ_BACK, false, false), observedPath = consent ?: this.consent(sources)))
        suspend fun done(id: JobId) = withTimeout(10_000) {
            while (true) { val job = files.jobs().ok().single { it.id == id }; if (job.state !in setOf(JobState.QUEUED, JobState.RUNNING, JobState.CANCELLING)) return@withTimeout job; delay(2) }
            error("unreachable")
        }
        fun record(id: JobId) = JournalCodec.decode(Files.readAllBytes(journal.resolve("jobs.bin"))).single { it.id == id }
        fun names() = Files.newDirectoryStream(output).use { it.map { p -> p.fileName.toString() }.toSet() }
    }
    private suspend fun fixture(action: suspend (Fixture) -> Unit) { val f = Fixture(); try { f.open(); withTimeout(25_000) { action(f) } }
        finally { f.engine?.shutdown(); Files.walk(f.root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } } }
    @Test fun actualWeakCopyHasExactBytesNamesChecksUnknownDurabilityAndReopenedCompletion() = runBlocking { fixture { f ->
        val path = Files.write(f.sources.resolve("raw\nβ🙂"), byteArrayOf(0, 1, -1, 10))
        val original = f.source(path); assertNull(original.expected.evidence.objectToken); assertNull(original.expected.evidence.revisionToken)
        val explicit = f.consent(listOf(original)); val id = f.copy(listOf(original), explicit).ok()
        val job = f.done(id); assertEquals(JobState.COMPLETED, job.state); assertEquals(setOf(path.fileName.toString()), f.names())
        assertArrayEquals(Files.readAllBytes(path), Files.readAllBytes(f.output.resolve(path.fileName)))
        val result = job.items.single().observedPathResult!!
        assertEquals(ObservedPathDurability.NOT_CONFIRMED, result.durability); assertEquals(8L, result.observedReadBytes)
        assertTrue(ObservedPathCheck.DESTINATION_SHA256_READ_BACK in result.checks)
        assertEquals(f.weak.location(f.output.resolve(path.fileName)), result.verification!!.destination.location)
        assertNull(result.verification!!.destination.evidence.objectToken)
        assertEquals(explicit, job.request.observedPathConsent()); assertEquals(MutationGuarantee.CONDITIONAL, f.record(id).guarantee)
        assertNull(f.record(id).binding); assertNull(f.record(id).items.single().publicationStage)
        val checkpoint = job.items.single().checkpoint!!
        assertEquals(ObservedObject(original.location, original.expected.evidence), checkpoint.source)
        assertEquals(result.verification, checkpoint.verification); assertEquals(result.verification!!.destination, checkpoint.publishedObject)
        assertFalse(checkpoint.sourceDeletionConfirmed)
        assertTrue(checkpoint.journal.map { it.phase }.containsAll(listOf(TransferPhase.COPYING, TransferPhase.VERIFYING, TransferPhase.FINISHED)))
        f.open(true); assertEquals(JobState.COMPLETED, f.done(id).state); assertEquals(0, f.weak.createCalls); assertEquals(0, f.weak.writerOpens)
    } }
    @Test fun twoFileBatchKeepsOriginalParentFrozenAndPersistsOwnKnownParentProgress() = runBlocking { fixture { f ->
        val a = f.source(Files.writeString(f.sources.resolve("one"), "one")); val b = f.source(Files.writeString(f.sources.resolve("two"), "two"))
        val c = f.consent(listOf(a, b)); val id = f.copy(listOf(a, b), c).ok()
        assertEquals(JobState.COMPLETED, f.done(id).state); assertEquals(setOf("one", "two"), f.names())
        val record = f.record(id); assertEquals(c.parent, record.request.observedPathConsent()!!.parent)
        assertNotNull(record.observedParentProgress); assertEquals(f.weak.location(f.output), record.observedParentProgress!!.location)
        val custody = f.engine!!.emergencyObservedCustody(1).ok(); assertEquals(1, custody.entries.size); assertTrue(custody.truncated)
        assertEquals(2, f.weak.createCalls); assertEquals("one", Files.readString(f.output.resolve("one"))); assertEquals("two", Files.readString(f.output.resolve("two")))
        f.open(true); assertEquals(JobState.COMPLETED, f.done(id).state); assertEquals(c, f.done(id).request.observedPathConsent())
    } }
    @Test fun strongDefaultsAndMissingObservedPortNeverCreateDestinationOrAcquireWeakAuthority() = runBlocking { fixture { f ->
        val source = f.source(Files.writeString(f.sources.resolve("file"), "bytes"))
        val strong = f.files.submit(OperationRequest.Copy(listOf(SourceObject(source.location, source.expected.evidence)), f.weak.location(f.output)))
        assertEquals(FailureCode.UNSUPPORTED, (strong as Outcome.Failed).failure.code)
        f.weak.implemented -= ObservedPathVerb.READ
        val observed = f.copy(listOf(source)); assertEquals(FailureCode.UNSUPPORTED, (observed as Outcome.Failed).failure.code)
        assertTrue(f.files.jobs().ok().isEmpty()); assertTrue(f.names().isEmpty()); assertEquals(0, f.weak.createCalls)
    } }
    @Test fun originalAvailableTokensAreNeitherDroppedNorRefreshedAfterReplacementOrLoss() = runBlocking { fixture { f ->
        f.weak.reportIds = true
        val path = Files.writeString(f.sources.resolve("file"), "original"); val original = f.source(path)
        Files.move(path, f.sources.resolve("original-held")); Files.writeString(path, "new body")
        val changed = f.copy(listOf(original)); assertEquals(FailureCode.CHANGED, (changed as Outcome.Failed).failure.code)
        val current = f.source(path); f.weak.reportIds = false
        val unavailable = f.copy(listOf(current)); assertEquals(FailureCode.UNSUPPORTED, (unavailable as Outcome.Failed).failure.code)
        assertEquals(0, f.weak.createCalls); assertTrue(f.names().isEmpty()); assertEquals("original", Files.readString(f.sources.resolve("original-held")))
    } }
    @Test fun changedSourceOrCapabilitiesAfterCreateRetainsActualOutputAndNeverOpensWriter() = runBlocking { fixture { f ->
        val path = Files.writeString(f.sources.resolve("file"), "before")
        f.weak.afterCreatedAddress = { Files.writeString(path, "changed external source bytes") }
        val id = f.copy(listOf(f.source(path))).ok(); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertEquals(f.weak.location(f.output.resolve("file")), f.done(id).items.single().destination)
        assertEquals(0, f.weak.writerOpens); assertEquals(0L, Files.size(f.output.resolve("file")))
        f.weak.afterCreatedAddress = null; Files.writeString(path, "another source")
        f.weak.afterCreatedAddress = { f.weak.implemented -= ObservedPathVerb.READ }
        val second = f.source(Files.writeString(f.sources.resolve("second"), "second")); val id2 = f.copy(listOf(second)).ok()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id2).state); assertEquals(0, f.weak.writerOpens)
        assertEquals(f.weak.location(f.output.resolve("second")), f.done(id2).items.single().destination)
    } }
    @Test fun interruptedWriteReopensAsAttentionWithoutWriterReplayOrDiscardedPartial() = runBlocking { fixture { f ->
        val input = Files.write(f.sources.resolve("file"), ByteArray(150_000) { (it % 239).toByte() })
        val entered = CompletableDeferred<Unit>()
        f.weak.afterWrite = { entered.complete(Unit); awaitCancellation() }
        val id = f.copy(listOf(f.source(input))).ok(); entered.await()
        val pause = f.files.controlJob(id, JobControl.Pause); assertEquals(FailureCode.UNSUPPORTED, (pause as Outcome.Failed).failure.code)
        assertEquals(JobState.RUNNING, f.files.jobs().ok().single().state)
        f.engine!!.shutdown(); val partial = Files.readAllBytes(f.output.resolve("file")); assertTrue(partial.isNotEmpty())
        f.open(true); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(0, f.weak.writerOpens); assertEquals(0, f.weak.createCalls)
        assertArrayEquals(partial, Files.readAllBytes(f.output.resolve("file"))); assertEquals(150_000L, Files.size(input))
    } }
    @Test fun returnedAddressIsRetainedWhileShutdownWaitsForNoncancellableDelivery() = runBlocking { fixture { f ->
        val source = f.source(Files.writeString(f.sources.resolve("file"), "retain source"))
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.weak.beforeRetain = { entered.complete(Unit); release.await() }
        val id = f.copy(listOf(source)).ok(); entered.await()
        val close = async { f.engine!!.shutdown() }
        // Synchronize on actual admission stop, not scheduling yield: IO dispatch may
        // otherwise let the provider finish the entire job before shutdown begins.
        withTimeout(5000){while(f.engine!!.inspectOwnerCustody().ok().admissionOpen)yield()}
        release.complete(Unit); close.await()
        assertEquals(f.weak.location(f.output.resolve("file")), f.record(id).items.single().observedOutput!!.location)
        f.open(true); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(0, f.weak.writerOpens)
        assertEquals("retain source", Files.readString(f.sources.resolve("file")))
    } }
    @Test fun failedUnknownCreateNeverAdoptsSameNameOccupantOnReopen() = runBlocking { fixture { f ->
        val source = f.source(Files.writeString(f.sources.resolve("file"), "source")); f.weak.failAfterCreate = true
        val id = f.copy(listOf(source)).ok(); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertNull(f.record(id).items.single().observedOutput); assertEquals("OBS_CREATE", f.record(id).items.single().intent)
        Files.writeString(f.output.resolve("file"), "replacement after unknown outcome")
        f.open(true); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(0, f.weak.createCalls)
        assertEquals("replacement after unknown outcome", Files.readString(f.output.resolve("file")))
    } }
    @Test fun adjustedActualOutputIsInspectableButNeverWrittenOrAutomaticallyCleaned() = runBlocking { fixture { f ->
        val source = f.source(Files.writeString(f.sources.resolve("file"), "source")); f.weak.adjustCreatedName = true
        val id = f.copy(listOf(source)).ok(); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertEquals(f.weak.location(f.output.resolve("file-adjusted")), f.done(id).items.single().destination)
        assertEquals(0, f.weak.writerOpens); assertEquals(setOf("file-adjusted"), f.names())
        f.open(true); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(setOf("file-adjusted"), f.names())
    } }
    @Test fun incompleteListingAndOversizedActualBytesNeverBecomeEmptySuccess() = runBlocking { fixture { f ->
        val source = f.source(Files.write(f.sources.resolve("file"), ByteArray(100)))
        f.weak.partialListing = true
        val id = f.copy(listOf(source)).ok(); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(0, f.weak.createCalls)
        f.weak.partialListing = false; f.weak.reportedSize = 0
        val lying = f.source(f.sources.resolve("file")); val c = f.consent(listOf(lying), limits = ObservedPathLimits(maxBytes = 32))
        val id2 = f.copy(listOf(lying), c).ok(); assertEquals(JobState.NEEDS_ATTENTION, f.done(id2).state)
        assertTrue(f.done(id2).items.single().observedPathResult!!.observedReadBytes <= 32)
        assertEquals(100L, Files.size(f.sources.resolve("file"))); assertEquals(32L, Files.size(f.output.resolve("file")))
    } }
    @Test fun directoriesLinksRecursiveConsentAndAtomicEditorSaveRefuseBeforeEffects() = runBlocking { fixture { f ->
        val directory = f.source(Files.createDirectory(f.sources.resolve("tree")))
        assertEquals(FailureCode.UNSUPPORTED, (f.copy(listOf(directory)) as Outcome.Failed).failure.code)
        val target = Files.writeString(f.sources.resolve("target"), "target"); val link = f.source(Files.createSymbolicLink(f.sources.resolve("link"), target))
        assertEquals(FailureCode.UNSUPPORTED, (f.copy(listOf(link)) as Outcome.Failed).failure.code)
        val source = f.source(target); val c = f.consent(listOf(source), parent = false)
        val deletion = f.files.submit(OperationRequest.Delete(PermanentDeletionConsent(listOf(SourceObject(source.location, source.expected.evidence)), Instant.now(), listOf(SourceObject(source.location, source.expected.evidence))), c))
        assertEquals(FailureCode.UNSUPPORTED, (deletion as Outcome.Failed).failure.code)
        val input = Files.writeString(f.privateRoot.resolve("input"), "editor input")
        val parent = f.source(f.sources).let { ObservedPathDirectory(it.location, it.expected) }
        val atomic = f.files.submit(OperationRequest.ReplaceContent(SourceObject(source.location, source.expected.evidence), f.strong.location(input), true,
            ObservedPathConsent(listOf(source), parent, Instant.now())))
        assertEquals(FailureCode.UNSUPPORTED, (atomic as Outcome.Failed).failure.code)
        assertEquals(0, f.weak.createCalls); assertEquals(0, f.weak.writerOpens); assertEquals(0, f.weak.deleteCalls)
        assertEquals("editor input", Files.readString(input)); assertEquals("target", Files.readString(target))
    } }
    @Test fun directRenameUsesRealNoReplacePrimitiveAndPersistsActualAddress() = runBlocking { fixture { f ->
        val path = Files.writeString(f.sources.resolve("source"), "actual rename bytes"); val source = f.source(path)
        val parent = f.source(f.sources).let { ObservedPathDirectory(it.location, it.expected) }
        val c = ObservedPathConsent(listOf(source), parent, Instant.now())
        val id = f.files.submit(OperationRequest.Rename(SourceObject(source.location, source.expected.evidence), "renamed β🙂", observedPath = c)).ok()
        assertEquals(JobState.COMPLETED, f.done(id).state); assertFalse(Files.exists(path))
        assertEquals("actual rename bytes", Files.readString(f.sources.resolve("renamed β🙂")))
        assertTrue(ObservedPathCheck.RENAME_ACKNOWLEDGED in f.done(id).items.single().observedPathResult!!.checks)
        assertEquals(f.weak.location(f.sources.resolve("renamed β🙂")), f.record(id).items.single().observedOutput!!.location)
        f.open(true); assertEquals(JobState.COMPLETED, f.done(id).state); assertEquals(0, f.weak.renameCalls)
    } }
    @Test fun lostRenameAcknowledgementRetainsNewAddressAndNeverReplaysAgainstOldNameReplacement() = runBlocking { fixture { f ->
        val path = Files.writeString(f.sources.resolve("source"), "original"); val source = f.source(path)
        val parent = f.source(f.sources).let { ObservedPathDirectory(it.location, it.expected) }
        val entered = CompletableDeferred<Unit>(); f.weak.afterRename = { entered.complete(Unit); awaitCancellation() }
        val id = f.files.submit(OperationRequest.Rename(SourceObject(source.location, source.expected.evidence), "renamed", observedPath = ObservedPathConsent(listOf(source), parent, Instant.now()))).ok()
        entered.await(); f.engine!!.shutdown(); Files.writeString(path, "new old-name occupant")
        assertEquals(f.weak.location(f.sources.resolve("renamed")), f.record(id).items.single().observedOutput!!.location)
        f.open(true); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(0, f.weak.renameCalls)
        assertEquals("new old-name occupant", Files.readString(path)); assertEquals("original", Files.readString(f.sources.resolve("renamed")))
    } }
    @Test fun confirmedFileDeleteReallyDeletesAndCompletedReceiptSurvivesReconstruction() = runBlocking { fixture { f ->
        val path = Files.writeString(f.sources.resolve("source"), "actual delete"); val source = f.source(path)
        val id = f.files.submit(OperationRequest.Delete(PermanentDeletionConsent(listOf(SourceObject(source.location, source.expected.evidence)), Instant.now()), f.consent(listOf(source), false))).ok()
        assertEquals(JobState.COMPLETED, f.done(id).state); assertFalse(Files.exists(path)); assertEquals(1, f.weak.deleteCalls)
        assertEquals(listOf(ObservedPathCheck.DELETE_ACKNOWLEDGED, ObservedPathCheck.POST_DELETE_ADDRESS_ABSENT), f.done(id).items.single().observedPathResult!!.checks)
        f.open(true); assertEquals(JobState.COMPLETED, f.done(id).state); assertEquals(0, f.weak.deleteCalls)
    } }
    @Test fun crashAfterDeleteNeverReplaysAgainstNewSameNameFile() = runBlocking { fixture { f ->
        val path = Files.writeString(f.sources.resolve("source"), "original"); val source = f.source(path)
        val entered = CompletableDeferred<Unit>(); f.weak.afterDelete = { entered.complete(Unit); awaitCancellation() }
        val id = f.files.submit(OperationRequest.Delete(PermanentDeletionConsent(listOf(SourceObject(source.location, source.expected.evidence)), Instant.now()), f.consent(listOf(source), false))).ok()
        entered.await(); f.engine!!.shutdown(); Files.writeString(path, "new occupant")
        f.open(true); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(0, f.weak.deleteCalls)
        assertEquals("new occupant", Files.readString(path)); assertEquals("OBS_DELETE", f.record(id).items.single().intent)
    } }
    @Test fun observedNonAtomicEditorWritesExactBytesKeepsInputAndOriginalFrozenFacts() = runBlocking { fixture { f ->
        val target = Files.writeString(f.output.resolve("note"), "original target")
        val bytes = byteArrayOf(-1, -2, 65, 0, 13, 0, 10, 0, 66, 0, 10, 0)
        val input = Files.write(f.privateRoot.resolve("immutable-editor-input"), bytes)
        val source = f.source(target); val c = f.consent(listOf(source))
        val id = f.files.submit(OperationRequest.ReplaceContent(SourceObject(source.location, source.expected.evidence), f.strong.location(input), false, c)).ok()
        assertEquals(JobState.COMPLETED, f.done(id).state); assertArrayEquals(bytes, Files.readAllBytes(target)); assertArrayEquals(bytes, Files.readAllBytes(input))
        val result = f.done(id).items.single().observedPathResult!!
        assertEquals(3L * bytes.size, result.observedReadBytes); assertEquals(ObservedPathDurability.NOT_CONFIRMED, result.durability)
        assertEquals(f.weak.location(target), result.verification!!.destination.location)
        assertEquals(c, f.done(id).request.observedPathConsent()); assertNotNull(f.record(id).items.single().editorInput)
        f.open(true); assertEquals(JobState.COMPLETED, f.done(id).state); assertArrayEquals(bytes, Files.readAllBytes(input)); assertEquals(0, f.weak.writerOpens)
    } }
    @Test fun failedEditorFinishRetainsInputAndJournalIntentWithoutBlindRewrite() = runBlocking { fixture { f ->
        val target = Files.writeString(f.output.resolve("note"), "original target"); val input = Files.writeString(f.privateRoot.resolve("immutable"), "new editor bytes")
        val source = f.source(target); f.weak.failFinish = true
        val id = f.files.submit(OperationRequest.ReplaceContent(SourceObject(source.location, source.expected.evidence), f.strong.location(input), false, f.consent(listOf(source)))).ok()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals("OBS_OPEN_TRUNCATE", f.record(id).items.single().intent)
        assertEquals("new editor bytes", Files.readString(input)); f.open(true)
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(0, f.weak.writerOpens); assertEquals("new editor bytes", Files.readString(input))
    } }
    @Test fun copyKeepBothAndExactApprovedReplacementHaveRealBytesAndNoStagingAliases() = runBlocking { fixture { f ->
        f.weak.reportIds = true
        val path = Files.writeString(f.sources.resolve("file"), "new copy bytes"); Files.writeString(f.output.resolve("file"), "old target")
        val id = f.copy(listOf(f.source(path))).ok(); val conflict = f.done(id).conflicts.single()
        assertNotNull(conflict.observedPathDestination)
        f.files.controlJob(id, JobControl.Resolve(conflict.id, ConflictResolution.KeepBoth("other"))).ok()
        assertEquals(JobState.COMPLETED, f.done(id).state); assertEquals("old target", Files.readString(f.output.resolve("file"))); assertEquals("new copy bytes", Files.readString(f.output.resolve("other")))
        val id2 = f.copy(listOf(f.source(path))).ok(); val second = f.done(id2).conflicts.single()
        f.files.controlJob(id2, JobControl.Resolve(second.id, ConflictResolution.Replace)).ok()
        assertEquals(JobState.COMPLETED, f.done(id2).state); assertEquals(setOf("file", "other"), f.names()); assertEquals("new copy bytes", Files.readString(f.output.resolve("file")))
        assertEquals("new copy bytes", Files.readString(path)); assertNull(f.record(id2).items.single().stage)
    } }
    @Test fun staleReplacementConsentNeverRefreshesToNewTargetOccupant() = runBlocking { fixture { f ->
        f.weak.reportIds = true
        val path = Files.writeString(f.sources.resolve("file"), "new source"); val target = Files.writeString(f.output.resolve("file"), "old target")
        val id = f.copy(listOf(f.source(path))).ok(); val conflict = f.done(id).conflicts.single()
        Files.move(target, f.output.resolve("original-held")); Files.writeString(target, "new occupant")
        f.files.controlJob(id, JobControl.Resolve(conflict.id, ConflictResolution.Replace)).ok()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(0, f.weak.writerOpens)
        assertEquals("new occupant", Files.readString(target)); assertEquals("old target", Files.readString(f.output.resolve("original-held")))
    } }
    @Test fun knownParentReplacementBetweenTwoFilesDoesNotAdvanceWorkingObservation() = runBlocking { fixture { f ->
        f.weak.reportIds = true
        val a = f.source(Files.writeString(f.sources.resolve("one"), "one")); val b = f.source(Files.writeString(f.sources.resolve("two"), "two"))
        val c = f.consent(listOf(a, b)); val retained = f.user.resolve("retained-output")
        f.weak.beforeCreate = { if (f.weak.createCalls == 1) { Files.move(f.output, retained); Files.createDirectory(f.output); Files.writeString(f.output.resolve("foreign"), "outside new occupant") } }
        val id = f.copy(listOf(a, b), c).ok(); val snapshot = f.done(id)
        assertEquals(JobState.NEEDS_ATTENTION, snapshot.state); assertEquals(ItemState.COMPLETED, snapshot.items.first().state)
        assertEquals(1, f.weak.createCalls); assertEquals("one", Files.readString(retained.resolve("one"))); assertEquals(setOf("foreign"), f.names())
        assertEquals(c.parent, f.record(id).request.observedPathConsent()!!.parent)
        assertEquals(snapshot.items.first().observedPathResult!!.parentAfter, f.record(id).observedParentProgress)
    } }
    @Test fun unknownSecondCreateKeepsCompletedFirstItemAndDoesNotRefreshParentOrReplay() = runBlocking { fixture { f ->
        val a = f.source(Files.writeString(f.sources.resolve("one"), "one")); val b = f.source(Files.writeString(f.sources.resolve("two"), "two"))
        f.weak.beforeCreate = { if (f.weak.createCalls == 1) f.weak.failAfterCreate = true }
        val id = f.copy(listOf(a, b)).ok(); val snapshot = f.done(id)
        assertEquals(JobState.NEEDS_ATTENTION, snapshot.state); assertEquals(ItemState.COMPLETED, snapshot.items.first().state)
        assertEquals(snapshot.items.first().observedPathResult!!.parentAfter, f.record(id).observedParentProgress)
        assertNull(f.record(id).items.last().observedOutput); assertEquals(2, f.weak.createCalls)
        f.open(true); assertEquals(ItemState.COMPLETED, f.done(id).items.first().state); assertEquals(0, f.weak.createCalls)
        assertEquals(setOf("one", "two"), f.names()); assertEquals("one", Files.readString(f.output.resolve("one")))
    } }
    @Test fun cancelAfterPartialWriteIsAttentionWithDiscoverableBytesAndNoReplay() = runBlocking { fixture { f ->
        val path = Files.write(f.sources.resolve("file"), ByteArray(150_000) { 17 }); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.weak.afterWrite = { entered.complete(Unit); release.await() }
        val id = f.copy(listOf(f.source(path))).ok(); entered.await()
        val cancel = async { f.files.controlJob(id, JobControl.Cancel).ok() }
        withTimeout(5000) { while (f.files.jobs().ok().single().state != JobState.CANCELLING) delay(2) }
        release.complete(Unit); cancel.await(); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertEquals(f.weak.location(f.output.resolve("file")), f.done(id).items.single().destination)
        val bytes = Files.readAllBytes(f.output.resolve("file")); assertTrue(bytes.isNotEmpty()); f.open(true)
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertArrayEquals(bytes, Files.readAllBytes(f.output.resolve("file"))); assertEquals(0, f.weak.writerOpens)
    } }
    @Test fun listsAreFrozenBeforeFacadeDispatcherDeliveryAndSurviveReopenedJournal() = runBlocking { fixture { f ->
        val source = f.source(Files.writeString(f.sources.resolve("file"), "frozen source"))
        val selected = mutableListOf(source); val sourceObjects = mutableListOf(SourceObject(source.location, source.expected.evidence))
        val c = f.consent(selected); val request = OperationRequest.Copy(sourceObjects, f.weak.location(f.output), TransferOptions(CopyVerification.SHA256_READ_BACK, false, false), observedPath = c)
        val io = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val entered = CompletableDeferred<Unit>(); val release = java.util.concurrent.CountDownLatch(1)
        try {
            val blocked = launch(io) { entered.complete(Unit); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
            entered.await(); val facade = BackendFileWorkspace(f.registry(), f.engine!!, io)
            val submitted = async(start = CoroutineStart.UNDISPATCHED) { facade.submit(request).ok() }
            selected.clear(); sourceObjects.clear(); release.countDown(); blocked.join()
            val id = submitted.await(); assertEquals(JobState.COMPLETED, f.done(id).state); f.open(true)
            assertEquals(listOf(source), f.done(id).request.observedPathConsent()!!.sources); assertEquals("frozen source", Files.readString(f.output.resolve("file")))
        } finally { release.countDown(); io.close() }
    } }
    @Test fun v4StrongHistoryDoesNotAcquireObservedConsentAndV5CannotBeDownEncoded() = runBlocking { fixture { f ->
        val path = Files.writeString(f.sources.resolve("file"), "observed"); val id = f.copy(listOf(f.source(path))).ok()
        assertEquals(JobState.COMPLETED, f.done(id).state)
        try { JournalCodec.encode(listOf(f.record(id)), 4); fail("Must not silently drop explicit mode") } catch (_: IllegalArgumentException) { }
        f.engine!!.shutdown()
        val prior = javaClass.getResourceAsStream("/jobs-schema-v1-completed-create.bin")!!.use { it.readBytes() }
        val records = JournalCodec.decode(prior); Files.write(f.journal.resolve("jobs.bin"), JournalCodec.encode(records, 4))
        f.open(true); val old = f.files.jobs().ok().single()
        assertEquals(JobState.COMPLETED, old.state); assertNull(old.request.observedPathConsent()); assertNull(old.items.single().observedPathResult)
        assertEquals(0, f.weak.createCalls); assertEquals(0, f.weak.writerOpens)
    } }

    @Test fun publicEmergencyCustodySurvivesCaptureCommitFailureAndShutdownWithoutUnpoisoningPorts() = runBlocking {
        for (afterActualSave in listOf(false, true)) fixture { f ->
            val source = f.source(Files.writeString(f.sources.resolve("file"), "retain source")); val c = f.consent(listOf(source))
            f.engine!!.shutdown(); val delegate = FileJobJournal(f.journal)
            val journal = object : JobJournal {
                override fun load() = delegate.load()
                override fun save(bytes: ByteArray) {
                    if (JournalCodec.decode(bytes).any { job -> job.items.any { it.observedOutput != null } }) {
                        if (afterActualSave) delegate.save(bytes)
                        throw java.io.IOException("injected actual-address capture persistence failure")
                    }
                    delegate.save(bytes)
                }
                override fun close() = delegate.close()
            }
            val engine = DurableJobEngine.open(f.registry(), journal); f.engine = engine
            val id = f.copy(listOf(source), c).ok()
            withTimeout(5000) { while (f.files.jobs() !is Outcome.Failed) delay(2) }
            val facts = engine.emergencyObservedCustody(1).ok()
            assertFalse(facts.truncated); val captured = facts.entries.single()
            assertEquals(id, captured.job); assertEquals(ObservedPathCustodyOperation.COPY, captured.operation)
            assertEquals(f.weak.location(f.output.resolve("file")), captured.location)
            assertEquals(f.weak.id, captured.backendId); assertEquals("${id.value}:${captured.item.value}", captured.operationId)
            assertEquals(ObservedPathCustodyPersistence.PERSISTENCE_UNCONFIRMED, captured.persistence); assertNull(captured.observation)
            assertEquals(0L, Files.size(f.output.resolve("file"))); assertEquals(1, f.weak.createCalls); assertEquals(0, f.weak.writerOpens)
            assertTrue(f.files.controlJob(id, JobControl.Resume) is Outcome.Failed)
            assertTrue(f.copy(listOf(source), c) is Outcome.Failed)
            assertTrue(engine.emergencyObservedCustody(0) is Outcome.Failed)
            assertEquals(1, f.weak.createCalls); assertEquals(0, f.weak.writerOpens)
            engine.shutdown(); assertEquals(facts, engine.emergencyObservedCustody(1).ok())
            assertEquals("retain source", Files.readString(f.sources.resolve("file")))
        }
    }

    @Test fun externalModeChangeDuringWriteIsNotAdoptedAsOwnContentEffect() = runBlocking { fixture { f ->
        f.weak.reportMode = true
        val path = Files.writeString(f.sources.resolve("file"), "original source bytes")
        f.weak.afterWrite = { Files.setAttribute(f.output.resolve("file"), "unix:mode", 256) }
        val id = f.copy(listOf(f.source(path))).ok()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertEquals("original source bytes", Files.readString(path))
        assertEquals("OBS_WRITE_NEW", f.record(id).items.single().intent)
        assertEquals(256, (Files.getAttribute(f.output.resolve("file"), "unix:mode") as Int) and 0xFFF)
    } }

    @Test fun boundedNameScanAndMissingObservedParentRefuseBeforeOutputCreation() = runBlocking { fixture { f ->
        val source = f.source(Files.writeString(f.sources.resolve("file"), "source"))
        val missing = f.copy(listOf(source), f.consent(listOf(source), false))
        assertEquals(FailureCode.INVALID_INPUT, (missing as Outcome.Failed).failure.code)
        Files.writeString(f.output.resolve("unrelated-one"), "one"); Files.writeString(f.output.resolve("unrelated-two"), "two")
        val id = f.copy(listOf(source), f.consent(listOf(source), limits = ObservedPathLimits(maxDirectoryEntries = 1))).ok()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(0, f.weak.createCalls)
        assertEquals(setOf("unrelated-one", "unrelated-two"), f.names())
    } }

    @Test fun directDefaultChecksChangedDirectoryAtimeAndOnlyOwnReadFlagPermitsLabeledExclusion() = runBlocking { fixture { f ->
        f.weak.reportAccessTime = true
        Files.setAttribute(f.output, "basic:lastAccessTime", java.nio.file.attribute.FileTime.fromMillis(0))
        val original = f.source(f.output).let { ObservedPathDirectory(it.location, it.expected) }
        f.weak.list(original.location) { }.ok() // actual own directory read, not a fabricated observation
        val afterRead = f.source(f.output)
        assertNotEquals(original.expected.metadata.accessed, afterRead.expected.metadata.accessed)
        var retained: ObservedPathOutput? = null
        val refused = f.weak.createFileObserved(original, "direct", "explicit-operation", 100) { retained = it }
        assertEquals(FailureCode.CHANGED, (refused as Outcome.Failed).failure.code); assertNull(retained); assertEquals(0, f.weak.createCalls)
        val allowed = f.weak.createFileObserved(original, "direct", "explicit-operation", 100, afterOwnDirectoryRead = true) { retained = it }.ok()
        assertTrue(ObservedPathCheck.READ_ACCESS_TIME_MAY_CHANGE in allowed.result.checks)
        assertNotNull(retained); assertEquals(0L, Files.size(f.output.resolve("direct")))
        assertEquals(Metadata.Reported(Instant.EPOCH), original.expected.metadata.accessed)
    } }

    @Test fun explicitObservedEmptyFileCreateReallyCreatesAndVerifiesWithoutInventedSource() = runBlocking { fixture { f ->
        val c = f.consent(emptyList())
        val id = f.files.submit(OperationRequest.Create(f.weak.location(f.output), "empty", CreationKind.EMPTY_FILE, observedPath = c)).ok()
        val job = f.done(id); assertEquals(JobState.COMPLETED, job.state)
        assertEquals(setOf("empty"), f.names()); assertEquals(0L, Files.size(f.output.resolve("empty")))
        assertNull(job.items.single().source); assertNull(job.items.single().checkpoint)
        assertEquals(0L, job.items.single().observedPathResult!!.verification!!.readBackBytes)
        assertFalse(ObservedPathCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_READ in job.items.single().observedPathResult!!.checks)
        f.open(true); assertEquals(JobState.COMPLETED, f.done(id).state); assertEquals(0, f.weak.createCalls)
    } }
    @Test fun sameBackendReplacementWithoutDistinctOriginalIdsRefusesBeforeTruncate() = runBlocking { fixture { f ->
        val path = Files.writeString(f.sources.resolve("file"), "new bytes"); val target = Files.writeString(f.output.resolve("file"), "existing bytes")
        val id = f.copy(listOf(f.source(path))).ok(); val conflict = f.done(id).conflicts.single()
        f.files.controlJob(id, JobControl.Resolve(conflict.id, ConflictResolution.Replace)).ok()
        val job = f.done(id); assertEquals(JobState.NEEDS_ATTENTION, job.state)
        assertEquals(FailureCode.UNSUPPORTED, job.items.single().failures.last().code)
        assertEquals(0, f.weak.writerOpens); assertEquals("existing bytes", Files.readString(target)); assertEquals("new bytes", Files.readString(path))
    } }

}
