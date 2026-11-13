package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.file.*
import java.time.Instant

class ObservedStreamJobsTest {
    @Test fun davParentRiskNeverErasesChangedIdentityOrLostCreationFact() = runBlocking {
        for (changeIdentity in listOf(false, true)) fixture { f ->
            f.remote.reportedDirectoryCreated = Instant.EPOCH
            f.remote.directoryObjectToken = "original-parent"
            val input = Files.writeString(f.input.resolve("file"), "retain input")
            val base = f.request(f.source(input))
            val choice = base.observedPath!!.copy(limits = base.observedPath!!.limits.copy(maxFiles = 1),
                parentPolicy = ObservedParentPolicy.DAV_SINGLE_CHILD_CREATION_TIME_RISK)
            f.remote.beforeCapture = {
                if (changeIdentity) f.remote.directoryObjectToken = "replacement-parent" else f.remote.reportedDirectoryCreated = null
            }
            val id = f.engine.submit(base.copy(observedPath = choice)).ok()
            val result = f.done(id)
            assertEquals(JobState.NEEDS_ATTENTION, result.state)
            assertEquals(choice, result.request.observedPathConsent())
            val after = result.items.single().observedPathResult!!.parentAfter!!
            if (changeIdentity) assertEquals("replacement-parent", after.expected.evidence.objectToken)
            else assertTrue(after.expected.metadata.created is Metadata.Unknown)
            assertEquals("retain input", Files.readString(input))
            assertEquals(1, f.remote.creates)
        }
    }
    @Test fun davParentCreationTimeChangeRequiresSeparatePersistedSingleOperationChoice() = runBlocking {
        for (accepted in listOf(false, true)) fixture { f ->
            val old = Instant.parse("2026-01-01T00:00:00Z"); val changed = old.plusSeconds(1)
            f.remote.reportedDirectoryCreated = old
            val input = Files.writeString(f.input.resolve("file"), "original source retained")
            val base = f.request(f.source(input))
            val consent = base.observedPath!!.copy(limits = base.observedPath!!.limits.copy(maxFiles = 1),
                parentPolicy = if (accepted) ObservedParentPolicy.DAV_SINGLE_CHILD_CREATION_TIME_RISK else ObservedParentPolicy.ORIGINAL_FACTS)
            val request = base.copy(observedPath = consent)
            f.remote.beforeCapture = { f.remote.reportedDirectoryCreated = changed }
            val id = f.engine.submit(request).ok(); val final = f.done(id)
            assertEquals(if (accepted) JobState.COMPLETED else JobState.NEEDS_ATTENTION, final.state)
            assertEquals("original source retained", Files.readString(input))
            assertEquals(consent, final.request.observedPathConsent())
            if (accepted) {
                val result = final.items.single().observedPathResult!!
                assertEquals(Metadata.Reported(old), consent.parent!!.expected.metadata.created)
                assertEquals(Metadata.Reported(changed), result.parentAfter!!.expected.metadata.created)
                assertTrue(ObservedPathCheck.DAV_PARENT_CREATION_TIME_CHANGED_AFTER_ACK in result.checks)
                assertNotNull(result.verification)
                f.reopen(); assertEquals(final, f.done(id))
            }
        }
    }
    private fun <T> Outcome<T>.ok(): T = (this as Outcome.Success).value
    private inner class Fixture(protocol: RemoteProtocol = RemoteProtocol.HTTPS_WEBDAV) {
        val root = Files.createTempDirectory("observed-stream-")
        val user = Files.createDirectory(root.resolve("user")); val input = Files.createDirectory(user.resolve("input")); val output = Files.createDirectory(user.resolve("output"))
        val local = ObservedDiskBackend(user); val remote = InterpretedDiskBackend(user, protocol)
        val ownedRemote = if (protocol == RemoteProtocol.SMB3) OwnedInterpretedDiskBackend(remote) else null
        val registry = BackendRegistry(listOf(local, ownedRemote ?: remote)); val journalPath = root.resolve("journal")
        var disk = FileJobJournal(journalPath); var failSave = false; var closed = 0; var queued: ByteArray? = null
        val journal = object : JobJournal {
            override fun load() = disk.load()
            override fun save(bytes: ByteArray) { if (failSave) throw IOException("Injected actual private journal failure"); disk.save(bytes)
                if (JournalCodec.decode(bytes).any { it.state == JobState.QUEUED }) queued = bytes.copyOf()
            }
            override fun close() { closed++; disk.close() }
        }
        lateinit var engine: DurableJobEngine
        suspend fun open() { engine = DurableJobEngine.open(registry, journal) }
        fun source(path: Path, interpreted: Boolean = false): ObservedPathSource {
            val row = if (interpreted) remote.entry(remote.location(path)) else local.entry(local.location(path))
            return ObservedPathSource(row.location, PathObservation.from(row), if (interpreted) remote.kind else ObservedPathInterpretation.REPORTED_REGULAR_FILE)
        }
        fun parent() = remote.entry(remote.location(output)).let { ObservedPathDirectory(it.location, PathObservation.from(it)) }
        fun request(source: ObservedPathSource, maxBytes: Long = 1000): OperationRequest.Copy = OperationRequest.Copy(listOf(SourceObject(source.location, source.expected.evidence)), remote.location(output),
            TransferOptions(CopyVerification.SHA256_READ_BACK, false, false), observedPath = ObservedPathConsent(listOf(source), parent(), Instant.EPOCH, ObservedPathLimits(maxBytes = maxBytes), remote.kind))
        suspend fun done(id: JobId) = withTimeout(5000) {
            while (true) { val job = engine.jobs().ok().single { it.id == id }; if (job.state !in setOf(JobState.QUEUED, JobState.RUNNING, JobState.CANCELLING)) return@withTimeout job; delay(2) }
            error("unreachable")
        }
        fun saved(id: JobId) = JournalCodec.decode(Files.readAllBytes(journalPath.resolve("jobs.bin"))).single { it.id == id }
        suspend fun reopen() { engine.shutdown(); failSave = false; disk = FileJobJournal(journalPath); open() }
        suspend fun cleanup() {
            remote.failJoin = false
            remote.live.toList().forEach { it.testCleanupOnly() }
            try { engine.shutdown() } catch (_: Exception) { disk.close() } // explicit test-only disposal; no false engine closure
            Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
    private suspend fun fixture(protocol: RemoteProtocol = RemoteProtocol.HTTPS_WEBDAV, block: suspend (Fixture) -> Unit) {
        val f = Fixture(protocol); try { f.open(); withTimeout(20_000) { block(f) } } finally { f.cleanup() }
    }
    @Test fun actualStreamedCopyPreservesDifferentInputOutputKindsBytesAndReopenedCompletion() = runBlocking { fixture { f ->
        val path = Files.write(f.input.resolve("raw β"), byteArrayOf(0, 1, -1, 13, 10, 42))
        val source = f.source(path); val request = f.request(source)
        f.remote.beforeWrite = {
            val record = JournalCodec.decode(Files.readAllBytes(f.journalPath.resolve("jobs.bin"))).single()
            assertEquals("OBS_STREAM_CREATE_IF_ABSENT", record.items.single().intent)
            assertEquals(1000L, record.items.single().observedCreation!!.maxPayloadBytes)
            assertEquals(request, record.request)
        }
        val id = f.engine.submit(request).ok(); val job = f.done(id)
        assertEquals(JobState.COMPLETED, job.state); val result = job.items.single().observedPathResult!!
        assertEquals(6L, result.streamedBodyBytesWritten); assertEquals(12L, result.observedReadBytes)
        assertEquals(f.remote.kind, result.actual!!.interpretation); assertTrue(result.actual!!.expected.metadata.type is Metadata.Synthetic)
        assertNull(result.actual!!.expected.evidence.objectToken); assertEquals(ObservedPathDurability.NOT_CONFIRMED, result.durability)
        assertTrue(ObservedPathCheck.DESTINATION_SHA256_READ_BACK in result.checks); assertFalse(job.items.single().checkpoint!!.sourceDeletionConfirmed)
        assertArrayEquals(Files.readAllBytes(path), Files.readAllBytes(f.output.resolve(path.fileName)))
        assertTrue(f.remote.live.isEmpty()); assertEquals(1, f.remote.creates)
        f.reopen(); assertEquals(JobState.COMPLETED, f.done(id).state); assertEquals(request, f.done(id).request); assertEquals(1, f.remote.creates)
    } }
    @Test fun explicitSmbOwnedCreateUsesJoinedPortAndSyntheticInspectionWithoutAndroidOrHttpCounter() = runBlocking { fixture(RemoteProtocol.SMB3) { f ->
        val path = Files.writeString(f.input.resolve("source"), "actual non-directory bytes")
        val source = f.source(path, true); val id = f.engine.submit(f.request(source)).ok()
        val job = f.done(id); assertEquals(JobState.COMPLETED, job.state)
        assertTrue(f.remote.eligibleInspections > 0); assertEquals(0, f.remote.streamOpens)
        assertEquals(ObservedCreationPlan(ObservedCreationMethod.OWNED_HANDLE_CREATE_IF_ABSENT, 1000), f.saved(id).items.single().observedCreation)
        assertEquals(1, f.ownedRemote!!.creates); assertNull(job.items.single().observedPathResult!!.streamedBodyBytesWritten)
        assertTrue(job.request.observedPathConsent()!!.sources.single().expected.metadata.type is Metadata.Synthetic)
        assertEquals(f.remote.kind, job.items.single().observedPathResult!!.actual!!.interpretation)
        assertEquals("actual non-directory bytes", Files.readString(f.output.resolve("source")))
        assertEquals("actual non-directory bytes", Files.readString(path))
    } }
    @Test fun strictDefaultOrWrongProtocolCannotLaunderSyntheticSourceOrCreateOutput() = runBlocking { fixture(RemoteProtocol.SMB3) { f ->
        val source = f.source(Files.writeString(f.input.resolve("file"), "bytes"), true)
        val c = f.request(source).observedPath!!
        assertTrue(f.engine.submit(f.request(source).copy(observedPath = c.copy(sources = listOf(source.copy(interpretation = ObservedPathInterpretation.REPORTED_REGULAR_FILE))))) is Outcome.Failed)
        assertEquals(FailureCode.INVALID_INPUT, (f.engine.submit(f.request(source).copy(observedPath = c.copy(outputInterpretation = ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION))) as Outcome.Failed).failure.code)
        assertTrue(f.engine.jobs().ok().isEmpty()); assertEquals(0, f.remote.creates)
    } }
    @Test fun davDeleteRenameAndReplacementRemainRefusedBeforeEffectsAndRenameKindsMustMatch() = runBlocking { fixture { f ->
        val source = f.source(Files.writeString(f.input.resolve("file"), "original"), true)
        val c = ObservedPathConsent(listOf(source), f.remote.entry(f.remote.location(f.input)).let { ObservedPathDirectory(it.location, PathObservation.from(it)) }, Instant.EPOCH, outputInterpretation = f.remote.kind)
        val rename = OperationRequest.Rename(SourceObject(source.location, source.expected.evidence), "new", observedPath = c)
        assertEquals(FailureCode.UNSUPPORTED, (f.engine.submit(rename) as Outcome.Failed).failure.code)
        assertEquals(FailureCode.INVALID_INPUT, (f.engine.submit(rename.copy(observedPath = c.copy(outputInterpretation = ObservedPathInterpretation.REPORTED_REGULAR_FILE))) as Outcome.Failed).failure.code)
        val delete = OperationRequest.Delete(PermanentDeletionConsent(listOf(SourceObject(source.location, source.expected.evidence)), Instant.EPOCH), c.copy(parent = null, outputInterpretation = ObservedPathInterpretation.REPORTED_REGULAR_FILE))
        assertEquals(FailureCode.UNSUPPORTED, (f.engine.submit(delete) as Outcome.Failed).failure.code)
        assertTrue(f.engine.jobs().ok().isEmpty()); assertEquals("original", Files.readString(f.input.resolve("file")))
    } }
    @Test fun cancelledOwnerWaitsForActualDelayedKnownResultAndPoisonedCustodySurvivesClose() = runBlocking { fixture { f ->
        val path = Files.writeString(f.input.resolve("file"), "source retained")
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.remote.beforeCapture = { entered.complete(Unit); release.await(); f.failSave = true }
        val id = f.engine.submit(f.request(f.source(path))).ok(); entered.await()
        val close = async { f.engine.shutdown() }; yield()
        val during = f.engine.inspectOwnerCustody().ok(); assertFalse(during.quiescent); assertFalse(during.journalCloseConfirmed); assertFalse(close.isCompleted)
        release.complete(Unit); close.await()
        val actual = f.engine.inspectOwnerCustody().ok(); assertTrue(actual.quiescent); assertTrue(actual.journalCloseConfirmed)
        val fact = actual.unconfirmed.entries.single(); assertEquals(id, fact.job); assertEquals(f.remote.kind, fact.interpretation)
        assertEquals(f.remote.location(f.output.resolve("file")), fact.location)
        assertNull(f.engine.emergencyObservedCustody().ok().entries.single().observation)
        f.reopen(); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(1, f.remote.creates)
        assertEquals("source retained", Files.readString(path))
    } }
    @Test fun actualJoinFailureIsStickyRetainsResourceAndNeverClosesJournalOrAcknowledgesQuiescence() = runBlocking { fixture { f ->
        val path = Files.writeString(f.input.resolve("file"), "actual bytes")
        f.remote.failJoin = true; f.engine.submit(f.request(f.source(path))).ok()
        withTimeout(5000) { while (f.engine.inspectOwnerCustody().ok().admissionOpen) delay(2) }
        try { f.engine.shutdown(); fail() } catch (_: IOException) { }
        val failed = f.engine.inspectOwnerCustody().ok(); assertFalse(failed.quiescent); assertFalse(failed.journalCloseConfirmed)
        assertEquals(0, f.closed); assertEquals(1, f.remote.live.size)
        val joins = f.remote.joins
        f.remote.failJoin = false
        try { f.engine.shutdown(); fail() } catch (_: IOException) { }
        assertEquals(joins, f.remote.joins); assertEquals(0, f.closed)
        assertEquals(f.remote.location(f.output.resolve("file")), f.engine.emergencyObservedCustody().ok().entries.single().location)
    } }
    @Test fun knownOutOfContextAddressIsCapturedBeforeScopeRefusalWithoutForeignBackendIo() = runBlocking { fixture { f ->
        val path = Files.writeString(f.input.resolve("file"), "bytes")
        val foreign = f.remote.location(f.output.resolve("file")).copy(endpoint = f.remote.endpoint.copy(id = EndpointId("unapproved-other-account")))
        f.remote.reportedAddress = foreign
        val id = f.engine.submit(f.request(f.source(path))).ok(); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        val fact = f.engine.emergencyObservedCustody().ok().entries.single()
        assertEquals(foreign, fact.location); assertEquals(f.remote.id, fact.backendId); assertEquals("${id.value}:${fact.item.value}", fact.operationId)
        assertEquals(0, f.remote.readOpens); assertEquals("bytes", Files.readString(path))
        f.reopen(); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(1, f.remote.creates)
    } }
    @Test fun destinationArrivalDuringOpenNeverClobbersAndDoesNotCreateFakeEmptyReceipt() = runBlocking { fixture { f ->
        val source = f.source(Files.writeString(f.input.resolve("file"), "source bytes"))
        f.remote.beforeOpenStream = { assertEquals(0, f.remote.creates); Files.writeString(f.output.resolve("file"), "arriving external bytes") }
        val id = f.engine.submit(f.request(source)).ok(); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertEquals("arriving external bytes", Files.readString(f.output.resolve("file"))); assertEquals(0, f.remote.creates)
        assertTrue(f.engine.emergencyObservedCustody().ok().entries.isEmpty()); assertNull(f.done(id).items.single().observedPathResult?.streamedBodyBytesWritten)
    } }
    @Test fun falseSourceSizeDoesNotRaiseReadBudgetAndPartialUploadNeverGetsExactCompleteCounter() = runBlocking { for (unknown in listOf(false, true)) fixture { f ->
        val bytes = ByteArray(200) { it.toByte() }; val path = Files.write(f.input.resolve("file"), bytes)
        f.local.reportedSize = 1; f.local.unknownSize = unknown
        val id = f.engine.submit(f.request(f.source(path), maxBytes = 50)).ok()
        val job = f.done(id); assertEquals(JobState.NEEDS_ATTENTION, job.state)
        assertEquals(50L, job.items.single().observedPathResult!!.observedReadBytes)
        assertNull(job.items.single().observedPathResult!!.streamedBodyBytesWritten)
        assertArrayEquals(bytes.copyOf(50), Files.readAllBytes(f.output.resolve("file")))
        assertArrayEquals(bytes, Files.readAllBytes(path)); assertTrue(f.remote.live.isEmpty())
        f.reopen(); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(1, f.remote.creates)
    } }
    @Test fun actualEmptyCreateWaitsForAcknowledgementAndReopenedResultHasExactZeroBodyCount() = runBlocking { fixture { f ->
        val parent = f.parent()
        val request = OperationRequest.Create(parent.location, "empty", CreationKind.EMPTY_FILE,
            observedPath = ObservedPathConsent(emptyList(), parent, Instant.EPOCH, outputInterpretation = f.remote.kind))
        val id = f.engine.submit(request).ok(); val job = f.done(id)
        assertEquals(JobState.COMPLETED, job.state); assertEquals(0L, Files.size(f.output.resolve("empty")))
        assertEquals(0L, job.items.single().observedPathResult!!.streamedBodyBytesWritten)
        assertTrue(ObservedPathCheck.SINGLE_REQUEST_CONDITIONAL_CREATE in job.items.single().observedPathResult!!.checks)
        f.reopen(); assertEquals(JobState.COMPLETED, f.done(id).state); assertEquals(1, f.remote.creates)
    } }
    @Test fun credentialBearingReturnedUriIsNotExposedOrReplacedByFabricatedMetadata() = runBlocking { fixture { f ->
        val path = Files.writeString(f.input.resolve("file"), "original")
        f.remote.reportedAddress = f.remote.location(f.output.resolve("file")).copy(path = AbsolutePath("/output/file?credential=not-a-real-secret"))
        val id = f.engine.submit(f.request(f.source(path))).ok(); val job = f.done(id)
        assertEquals(JobState.NEEDS_ATTENTION, job.state)
        assertTrue(f.engine.emergencyObservedCustody().ok().entries.isEmpty())
        assertNull(job.items.single().destination); assertNull(job.items.single().observedPathResult?.actual)
        assertTrue(job.items.single().failures.none { "credential=" in it.message })
        assertEquals("original", Files.readString(path)); assertEquals(1, f.remote.creates)
    } }
    @Test fun completedAndExplicitlyPausedJobsRetainTheirFrozenPlansAcrossActualReopen() = runBlocking { fixture { f ->
        val a = Files.writeString(f.input.resolve("first"), "first bytes"); val b = Files.writeString(f.input.resolve("second"), "second bytes")
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.remote.beforeCapture = { entered.complete(Unit); release.await() }
        val first = f.engine.submit(f.request(f.source(a))).ok(); entered.await()
        val secondRequest = f.request(f.source(b)); val second = f.engine.submit(secondRequest).ok()
        f.engine.control(second, JobControl.Pause).ok(); release.complete(Unit)
        assertEquals(JobState.COMPLETED, f.done(first).state)
        val plan = f.saved(second).items.single().observedCreation
        f.reopen(); assertEquals(JobState.COMPLETED, f.done(first).state); assertEquals(JobState.PAUSED, f.done(second).state)
        assertEquals(secondRequest, f.done(second).request); assertEquals(plan, f.saved(second).items.single().observedCreation)
        assertFalse(Files.exists(f.output.resolve("second")))
        f.remote.beforeCapture = null; f.engine.control(second, JobControl.Resume).ok()
        assertEquals(JobState.COMPLETED, f.done(second).state); assertEquals("second bytes", Files.readString(f.output.resolve("second")))
        assertEquals(2, f.remote.creates)
    } }

    @Test fun capabilityLossAfterNonmutatingOpenStopsBeforeAnyRequestBodyEffect() = runBlocking { fixture { f ->
        val path = Files.writeString(f.input.resolve("file"), "preserved")
        f.remote.beforeOpenStream = { f.remote.verbs -= ObservedPathVerb.READ }
        val id = f.engine.submit(f.request(f.source(path))).ok()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertEquals(1, f.remote.streamOpens); assertEquals(0, f.remote.creates); assertTrue(f.remote.live.isEmpty())
        assertFalse(Files.exists(f.output.resolve("file"))); assertEquals("preserved", Files.readString(path))
    } }

    @Test fun davRepresentationInputCanCopyToExplicitStrictOutputWithoutInferringOutputPolicy() = runBlocking { fixture { f ->
        val path = Files.writeString(f.input.resolve("source β"), "representation bytes")
        val source = f.source(path, true); val target = f.local.entry(f.local.location(f.output))
        val request = OperationRequest.Copy(listOf(SourceObject(source.location, source.expected.evidence)), target.location,
            TransferOptions(CopyVerification.SHA256_READ_BACK, false, false), observedPath = ObservedPathConsent(listOf(source),
                ObservedPathDirectory(target.location, PathObservation.from(target)), Instant.EPOCH))
        val id = f.engine.submit(request).ok(); val job = f.done(id)
        assertEquals(JobState.COMPLETED, job.state); assertTrue(f.remote.eligibleInspections > 0)
        assertEquals(0, f.remote.streamOpens); assertEquals(1, f.local.createCalls)
        assertEquals(ObservedPathInterpretation.REPORTED_REGULAR_FILE, job.items.single().observedPathResult!!.actual!!.interpretation)
        assertEquals(f.remote.kind, job.request.observedPathConsent()!!.sources.single().interpretation)
        assertNull(job.items.single().observedPathResult!!.streamedBodyBytesWritten)
        assertEquals("representation bytes", Files.readString(f.output.resolve(path.fileName)))
        f.reopen(); assertEquals(JobState.COMPLETED, f.done(id).state); assertEquals(request, f.done(id).request)
    } }
    @Test fun availableOriginalTokensCannotBeLostOrRefreshedByProtocolInterpretation() = runBlocking { fixture(RemoteProtocol.SMB3) { f ->
        f.remote.exposeIdentity = true
        val path = Files.writeString(f.input.resolve("file"), "original")
        val source = f.source(path, true); val request = f.request(source)
        f.remote.exposeIdentity = false
        assertEquals(FailureCode.UNSUPPORTED, (f.engine.submit(request) as Outcome.Failed).failure.code)
        f.remote.exposeIdentity = true; Files.move(path, f.input.resolve("original-held")); Files.writeString(path, "replacement")
        assertEquals(FailureCode.CHANGED, (f.engine.submit(request) as Outcome.Failed).failure.code)
        assertTrue(f.engine.jobs().ok().isEmpty()); assertEquals(0, f.remote.creates)
        assertEquals("original", Files.readString(f.input.resolve("original-held")))
    } }

    @Test fun recoveredStartedStreamWithoutIntentOrReturnedAddressNeverReplaysPut() = runBlocking { fixture { f ->
        val path = Files.writeString(f.input.resolve("file"), "original source")
        val entered = CompletableDeferred<Unit>()
        f.remote.beforeOpenStream = { entered.complete(Unit); awaitCancellation() }
        val id = f.engine.submit(f.request(f.source(path))).ok(); entered.await(); f.engine.shutdown()
        assertEquals(0, f.remote.creates)
        // Actual queued request, with crash just after the persisted RUNNING transition.
        // No side effect ran; recovery must still not infer new request authority from missing intent.
        val records = JournalCodec.decode(f.queued!!); val row = records.single { it.id == id }
        row.state = JobState.RUNNING; row.items.single().snapshot = row.items.single().snapshot.copy(state = ItemState.RUNNING)
        FileJobJournal(f.journalPath).use { it.save(JournalCodec.encode(records)) }
        f.remote.beforeOpenStream = null; f.reopen()
        assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
        assertEquals(0, f.remote.creates); assertFalse(Files.exists(f.output.resolve("file")))
        assertEquals("original source", Files.readString(path))
    } }

    @Test fun cancelSignalsOnlyOwnedStreamAndWaitsForKnownResultWhileUnsafePauseRefuses() = runBlocking { fixture { f ->
        val path = Files.writeString(f.input.resolve("file"), "source preserved")
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val aborted = CompletableDeferred<Unit>()
        f.remote.cancelFinishOnAbort = true
        f.remote.beforeCapture = { entered.complete(Unit); release.await() }; f.remote.onAbort = { aborted.complete(Unit) }
        val id = f.engine.submit(f.request(f.source(path))).ok(); entered.await()
        try {
            assertEquals(FailureCode.UNSUPPORTED, (f.engine.control(id, JobControl.Pause) as Outcome.Failed).failure.code)
            assertEquals(JobState.RUNNING, f.engine.jobs().ok().single().state)
            val cancelling = async { f.engine.control(id, JobControl.Cancel) }
            withTimeout(5000) { aborted.await() }; assertFalse(cancelling.isCompleted)
            release.complete(Unit); cancelling.await().ok()
            assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
            assertTrue(f.remote.live.isEmpty()); assertEquals("source preserved", Files.readString(path))
            assertEquals(1, f.engine.emergencyObservedCustody().ok().entries.size)
            // Requested output cancellation must not kill the serial worker/fake future queue.
            f.remote.beforeCapture = null; f.remote.onAbort = null; f.remote.cancelFinishOnAbort = false
            val next = Files.writeString(f.input.resolve("next"), "next bytes")
            val following = f.engine.submit(f.request(f.source(next))).ok()
            assertEquals(JobState.COMPLETED, f.done(following).state)
        } finally { release.complete(Unit) }
    } }

}
