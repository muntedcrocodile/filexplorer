package dev.muntedcrocodile.filexplorer.operations

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.*
import dev.muntedcrocodile.filexplorer.runtime.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.time.Instant

class ApplicationOperationsTest {
    private fun <T> Outcome<T>.ok(): T = (this as Outcome.Success).value
    private fun remote(protocol: RemoteProtocol, path: String) = Location.Remote(
        RemoteEndpoint(EndpointId("review-only-${protocol.name}"), protocol, "review.invalid",
            if (protocol == RemoteProtocol.SFTP) 22 else if (protocol == RemoteProtocol.SMB3) 445 else 443,
            if (protocol == RemoteProtocol.SMB3) "chosen-share" else null), AbsolutePath(path))
    private inner class Fixture {
        val root = Files.createTempDirectory("operation-model-")
        val input = Files.createDirectory(root.resolve("input")); val output = Files.createDirectory(root.resolve("output"))
        val path = Files.writeString(input.resolve("raw β\n"), "real source bytes")
        val backend = RuntimeObservedDiskBackend(root)
        val custody = ApplicationJobCustody(); val lease = custody.reserve().ok()
        lateinit var engine: DurableJobEngine
        lateinit var files: BackendFileWorkspace
        lateinit var model: ApplicationOperations
        val policy = JobPolicy()
        fun row() = backend.entry(backend.location(path))
        fun parent() = backend.entry(backend.location(output))
        fun choice() = OperationAssurance.ObservedPath(Instant.EPOCH, ObservedPathLimits(maxFiles = 2, maxBytes = 1000))
        fun offer() = OperationOffer.Copy(listOf(row()), parent(), options = TransferOptions(CopyVerification.SHA256_READ_BACK, false, false))
        suspend fun open(wrap: (FileWorkspace) -> FileWorkspace = { it }) {
            val registry = BackendRegistry(listOf(backend))
            engine = DurableJobEngine.open(registry, FileJobJournal(root.resolve("journal")), onOwnerOpened = { custody.capture(lease, it) })
            custody.activate(lease); files = BackendFileWorkspace(registry, engine)
            model = ApplicationOperations(custody, lease, wrap(files), policy)
        }
        suspend fun done(id: JobId) = withTimeout(5000) {
            while (true) { val job = engine.jobs().ok().single { it.id == id }; if (job.state !in setOf(JobState.RUNNING, JobState.QUEUED)) return@withTimeout job; delay(2) }
            error("unreachable")
        }
        suspend fun cleanup() { model.shutdown(); engine.shutdown(); Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }
    private suspend fun fixture(wrap: (FileWorkspace) -> FileWorkspace = { it }, action: suspend (Fixture) -> Unit) {
        val f = Fixture(); try { f.open(wrap); withTimeout(15_000) { action(f) } } finally { f.cleanup() }
    }
    @Test fun actualUnsupportedRefusalDoesNotStrandHealthyOwnerAndNextExplicitReviewWorks() = runBlocking { fixture { f ->
        val supported = f.backend.implemented; f.backend.implemented = emptySet()
        val review = f.model.prepare(f.offer(), f.choice()).ok(); assertTrue(f.model.submit(review) is Outcome.Failed)
        val record = f.model.snapshots().single(); assertEquals(AdmissionPhase.REJECTED, record.phase); assertNull(record.actualJob)
        assertEquals(0, f.custody.inspect().ok().pendingAdmissions); assertTrue(f.engine.jobs().ok().isEmpty()); assertEquals(0, f.backend.createCalls)
        f.backend.implemented = supported
        val next = f.model.prepare(f.offer(), f.choice()).ok(); val job = f.model.submit(next).ok(); assertEquals(JobState.COMPLETED, f.done(job).state)
        assertEquals("real source bytes", Files.readString(f.output.resolve("raw β\n")))
        f.model.shutdown(); f.custody.quiesce(f.lease).ok(); assertEquals(ApplicationCustodyPhase.EMPTY, f.custody.inspect().ok().phase)
    } }
    @Test fun callerFailureAndEmptyLookupAloneNeverBecomeActualNoAdmissionProof() = runBlocking { fixture({ delegate ->
        object : FileWorkspace by delegate { override suspend fun submit(request: OperationRequest): Outcome<JobId> = Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Caller-created refusal")) }
    }) { f ->
        val review = f.model.prepare(f.offer(), f.choice()).ok(); assertTrue(f.model.submit(review) is Outcome.Failed)
        assertEquals(AdmissionPhase.UNKNOWN, f.model.snapshots().single().phase); assertEquals(1, f.custody.inspect().ok().pendingAdmissions)
        assertTrue(f.engine.jobs().ok().isEmpty()); f.model.shutdown(); assertTrue(f.custody.quiesce(f.lease) is Outcome.Failed)
    } }
    @Test fun facadeFailureAfterActualAdmissionReconcilesActualJobRatherThanInventingRejection() = runBlocking { fixture({ delegate ->
        object : FileWorkspace by delegate { override suspend fun submit(request: OperationRequest): Outcome<JobId> {
            val admitted = delegate.submit(request); check(admitted is Outcome.Success); return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Lost caller result"))
        } }
    }) { f ->
        val review = f.model.prepare(f.offer(), f.choice()).ok(); val actual = f.model.submit(review).ok()
        assertEquals(AdmissionPhase.ADMITTED, f.model.snapshots().single().phase); assertEquals(actual, f.model.snapshots().single().actualJob)
        assertEquals(JobState.COMPLETED, f.done(actual).state); assertEquals(0, f.custody.inspect().ok().pendingAdmissions)
    } }
    @Test fun cancelledBeforeActualFacadeDispatchCannotAdoptAnotherMatchingActualJob() = runBlocking {
        val f = Fixture()
        val queue = java.util.concurrent.LinkedBlockingQueue<Pair<kotlin.coroutines.CoroutineContext, Runnable>>()
        val first = java.util.concurrent.atomic.AtomicBoolean(true)
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                if (first.compareAndSet(true, false)) queue.put(context to block) else Dispatchers.IO.dispatch(context, block)
            }
        }
        var pending: Pair<kotlin.coroutines.CoroutineContext, Runnable>? = null; var pumped = false
        try {
            f.open { BackendFileWorkspace(BackendRegistry(listOf(f.backend)), f.engine, dispatcher) }
            val review = f.model.prepare(f.offer(), f.choice()).ok()
            val waiting = async { f.model.submit(review) }
            pending = withContext(Dispatchers.IO) { checkNotNull(queue.poll(5, java.util.concurrent.TimeUnit.SECONDS)) }
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            f.backend.beforeCreate = { entered.complete(Unit); release.await() }
            val other = f.engine.submit(review.request).ok(); entered.await()
            val closing = async { f.model.shutdown() }
            withTimeout(5000) { while (pending.first[Job]?.isActive != false) delay(2) }
            pending.second.run(); pumped = true; closing.await()
            try { waiting.await(); fail("Actual admission await must be cancelled") } catch (_: CancellationException) { }
            assertEquals(listOf(other), f.engine.inspectCommittedAdmissions(review.request).ok().ids)
            val actual = f.model.snapshots().single(); assertEquals(AdmissionPhase.UNKNOWN, actual.phase); assertNull(actual.actualJob)
            assertEquals(1, f.custody.inspect().ok().pendingAdmissions); assertFalse(Files.exists(f.output.resolve("raw β\n")))
        } finally { if (!pumped) pending?.second?.run(); f.cleanup() }
    }
    @Test fun defaultStrongRefusesWeakAndExplicitObservedFreezesAllFactsAndSeparatePolicy() = runBlocking { fixture { f ->
        assertTrue(f.model.prepare(f.offer()) is Outcome.Failed)
        f.backend.reportIds = true; f.backend.reportRevisions = true; f.backend.reportMode = true
        val rows = mutableListOf(f.row()); val chosen = f.parent()
        val offer = OperationOffer.Copy(rows, chosen, options = TransferOptions(CopyVerification.SHA256_READ_BACK, false, false))
        val review = f.model.prepare(offer, f.choice()).ok(); val original = rows.single(); rows.clear()
        val consent = review.request.observedPathConsent()!!
        assertEquals(listOf(original), review.originalSources); assertEquals(chosen, review.chosenParent)
        assertEquals(PathObservation.from(original), consent.sources.single().expected)
        assertEquals(PathObservation.from(chosen), consent.parent!!.expected)
        assertEquals(OperationSemantics.OBSERVED_PATH, review.semantics)
        assertEquals(MutationGuarantee.CONDITIONAL, review.newJobPolicy.mutationGuarantee)
        assertTrue(review.disclosures.any { "replacement" in it }); assertTrue(review.disclosures.any { "NOT_CONFIRMED" in it })
        assertFalse(f.model.editorAvailability(EditorSaveGuarantee.REQUIRE_ATOMIC).available)
        assertFalse(f.model.editorAvailability(EditorSaveGuarantee.EXPLICIT_NON_ATOMIC).available)
        f.model.discardReview(review).ok(); assertTrue(f.model.submit(review) is Outcome.Failed)
        assertEquals(0, f.backend.createCalls)
    } }
    @Test fun actualObservedCopyReadbackReturnsActualIdAndNoImplicitCheckedOrSourceDeletion() = runBlocking { fixture { f ->
        val review = f.model.prepare(f.offer(), f.choice()).ok()
        val id = f.model.submit(review).ok(); val job = f.done(id)
        assertEquals(JobState.COMPLETED, job.state)
        val admission = f.model.snapshots().single(); assertEquals(id, admission.actualJob)
        assertEquals(AdmissionPhase.ADMITTED, admission.phase); assertEquals(AdmissionPersistence.PROCESS_MEMORY_ONLY, admission.registration)
        val result = job.items.single().observedPathResult!!
        assertEquals(ObservedPathDurability.NOT_CONFIRMED, result.durability)
        assertTrue(ObservedPathCheck.DESTINATION_SHA256_READ_BACK in result.checks)
        assertFalse(job.items.single().checkpoint!!.sourceDeletionConfirmed)
        assertArrayEquals(Files.readAllBytes(f.path), Files.readAllBytes(f.output.resolve(f.path.fileName)))
        assertTrue(f.model.submit(review) is Outcome.Failed); assertEquals(1, f.backend.createCalls)
        f.model.dismissAdmitted(review.token).ok(); assertTrue(f.model.snapshots().isEmpty())
    } }
    @Test fun cancellingScreenAwaitDoesNotCancelOwnedAdmissionOrLoseActualId() = runBlocking {
        val committed = CompletableDeferred<Unit>(); val delivery = CompletableDeferred<Unit>()
        fixture({ actual -> object : FileWorkspace by actual {
            override suspend fun submit(request: OperationRequest): Outcome<JobId> { val id = actual.submit(request); committed.complete(Unit); delivery.await(); return id }
        } }) { f ->
            val review = f.model.prepare(f.offer(), f.choice()).ok()
            val screen = async { f.model.submit(review) }; committed.await(); screen.cancelAndJoin()
            assertEquals(AdmissionPhase.SUBMITTING, f.model.snapshots().single().phase)
            delivery.complete(Unit)
            withTimeout(5000) { while (f.model.snapshots().single().phase != AdmissionPhase.ADMITTED) delay(2) }
            val id = f.model.snapshots().single().actualJob!!; assertEquals(JobState.COMPLETED, f.done(id).state)
            assertEquals(1, f.engine.inspectCommittedAdmissions(review.request, limit = 1000).ok().ids.size)
        }
    }
    @Test fun ownerShutdownReconcilesLostAdmissionDeliveryAgainstActualSavedRequest() = runBlocking {
        val committed = CompletableDeferred<Unit>()
        fixture({ actual -> object : FileWorkspace by actual {
            override suspend fun submit(request: OperationRequest): Outcome<JobId> { actual.submit(request).ok(); committed.complete(Unit); awaitCancellation() }
        } }) { f ->
            val review = f.model.prepare(f.offer(), f.choice()).ok()
            val screen = async { f.model.submit(review) }; committed.await(); f.model.shutdown()
            try { screen.await(); fail() } catch (_: CancellationException) { }
            val record = f.model.snapshots().single(); assertEquals(AdmissionPhase.ADMITTED, record.phase)
            val actual = f.engine.inspectCommittedAdmissions(review.request).ok().ids.single()
            assertEquals(actual, record.actualJob)
            assertTrue(f.model.prepare(f.offer(), f.choice()) is Outcome.Failed)
            assertTrue(f.model.submit(review) is Outcome.Failed)
            f.custody.quiesce(f.lease).ok(); assertEquals(ApplicationCustodyPhase.EMPTY, f.custody.inspect().ok().phase)
        }
    }
    @Test fun changedAvailableOriginalSourceIsNeverRefreshedToForceObservedSuccess() = runBlocking { fixture { f ->
        f.backend.reportIds = true; val original = f.row()
        val review = f.model.prepare(f.offer(), f.choice()).ok()
        Files.move(f.path, f.input.resolve("retained-original")); Files.writeString(f.path, "new occupant")
        assertTrue(f.model.submit(review) is Outcome.Failed)
        val record = f.model.snapshots().single(); assertEquals(AdmissionPhase.REJECTED, record.phase)
        assertEquals(original.evidence, (record.request as OperationRequest.Copy).sources.single().expected)
        assertTrue(f.engine.jobs().ok().isEmpty()); assertEquals(0, f.backend.createCalls)
        f.model.shutdown(); f.custody.quiesce(f.lease).ok()
        assertEquals(ApplicationCustodyPhase.EMPTY, f.custody.inspect().ok().phase)
        assertEquals("real source bytes", Files.readString(f.input.resolve("retained-original")))
    } }
    @Test fun createRenameDeleteReviewsAreExactAndUnsupportedScopesNeverSubmit() = runBlocking { fixture { f ->
        val create = f.model.prepare(OperationOffer.Create(f.parent(), "chosen", CreationKind.EMPTY_FILE), f.choice()).ok()
        val request = create.request as OperationRequest.Create
        assertEquals(ObservedPathDirectory(f.parent().location, PathObservation.from(f.parent())), request.observedPath!!.parent)
        assertNull(request.expectedParent)
        val rename = f.model.prepare(OperationOffer.Rename(f.row(), f.backend.entry(f.backend.location(f.input)), "new raw β"), f.choice()).ok()
        assertEquals(f.row().evidence, (rename.request as OperationRequest.Rename).source.expected)
        val delete = f.model.prepare(OperationOffer.Delete(listOf(f.row()), Instant.EPOCH), f.choice()).ok().request as OperationRequest.Delete
        assertEquals(listOf(SourceObject(f.row().location, f.row().evidence)), delete.consent.sources); assertNull(delete.consent.recursiveScope)
        assertTrue(f.model.prepare(OperationOffer.Create(f.parent(), "dir", CreationKind.DIRECTORY), f.choice()) is Outcome.Failed)
        assertTrue(f.model.prepare(OperationOffer.Delete(listOf(f.parent()), Instant.EPOCH), f.choice()) is Outcome.Failed)
        assertTrue(f.model.prepare(OperationOffer.Create(f.parent(), "..", CreationKind.EMPTY_FILE), f.choice()) is Outcome.Failed)
        assertTrue(f.engine.jobs().ok().isEmpty()); assertEquals(0, f.backend.createCalls)
    } }
    @Test fun staleOrForeignReviewCannotBindAnotherRuntimeGeneration() = runBlocking { fixture { first -> fixture { second ->
        val review = first.model.prepare(first.offer(), first.choice()).ok()
        assertTrue(second.model.submit(review) is Outcome.Failed)
        first.model.shutdown(); first.custody.quiesce(first.lease).ok()
        assertTrue(first.model.submit(review) is Outcome.Failed)
        assertEquals(0, first.backend.createCalls); assertEquals(0, second.backend.createCalls)
    } } }
    @Test fun reviewTextAndCountBoundsRejectRatherThanTruncateOriginalFacts() = runBlocking { fixture { f ->
        val oversized = f.row().copy(evidence = f.row().evidence.copy(objectToken = "x".repeat(256 * 1024)))
        val offer = OperationOffer.Copy(listOf(oversized), f.parent())
        assertTrue(f.model.prepare(offer, f.choice()) is Outcome.Failed)
        val hostile = object : AbstractList<DirectoryEntry>() {
            override val size: Int get() = error("Do not trust caller size")
            override fun get(index: Int) = f.row()
            override fun iterator(): Iterator<DirectoryEntry> = object : Iterator<DirectoryEntry> {
                var visited = 0
                override fun hasNext() = true
                override fun next(): DirectoryEntry { check(++visited <= 1001); return f.row() }
            }
        }
        assertTrue(f.model.prepare(OperationOffer.Copy(hostile, f.parent()), f.choice()) is Outcome.Failed)
        assertTrue(f.engine.jobs().ok().isEmpty()); assertEquals(0, f.backend.createCalls)
    } }

    @Test fun davParentRiskChoiceIsSeparateFrozenAndDisclosedWithoutBackendAcquisition() = runBlocking { fixture { f ->
        val parent = f.parent().copy(location = remote(RemoteProtocol.HTTPS_WEBDAV, "/chosen"))
        val choice = f.choice().copy(limits = f.choice().limits.copy(maxFiles = 1),
            outputInterpretation = ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION,
            parentPolicy = ObservedParentPolicy.DAV_SINGLE_CHILD_CREATION_TIME_RISK)
        val review = f.model.prepare(OperationOffer.Copy(listOf(f.row()), parent), choice).ok()
        assertEquals(choice.parentPolicy, review.request.observedPathConsent()!!.parentPolicy)
        assertEquals(PathObservation.from(parent), review.request.observedPathConsent()!!.parent!!.expected)
        assertTrue(review.disclosures.any { "parent substitution" in it })
        assertTrue(f.engine.jobs().ok().isEmpty()); assertEquals(0, f.backend.createCalls)
        assertTrue(f.model.prepare(OperationOffer.Copy(listOf(f.row()), parent), choice.copy(limits = choice.limits.copy(maxFiles = 2))) is Outcome.Failed)
    } }

    @Test fun perSourceAndOutputInterpretationsFreezeExactFactsWithoutProtocolAcquisition() = runBlocking { fixture { f ->
        val smb = f.row().copy(location = remote(RemoteProtocol.SMB3, "/raw β\n"),
            metadata = f.row().metadata.copy(type = Metadata.Synthetic(EntryType.REGULAR_FILE, "SMB ordinary disk file; POSIX unknown")))
        val sftp = f.row().copy(location = remote(RemoteProtocol.SFTP, "/chosen"),
            evidence = f.row().evidence.copy(objectToken = "original available object", revisionToken = "original available revision"))
        val destination = f.parent().copy(location = remote(RemoteProtocol.HTTPS_WEBDAV, "/chosen-output"))
        val choices = linkedMapOf(smb.location to ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE,
            sftp.location to ObservedPathInterpretation.SFTP_PATH_RESOLUTION)
        val review = f.model.prepare(OperationOffer.Copy(listOf(smb, sftp), destination,
            options = TransferOptions(CopyVerification.SHA256_READ_BACK, false, false)),
            f.choice().copy(sourceInterpretations = choices, outputInterpretation = ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION)).ok()
        choices.clear()
        val consent = review.request.observedPathConsent()!!
        assertEquals(listOf(ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE, ObservedPathInterpretation.SFTP_PATH_RESOLUTION), consent.sources.map { it.interpretation })
        assertEquals(ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION, consent.outputInterpretation)
        assertEquals(listOf(PathObservation.from(smb), PathObservation.from(sftp)), consent.sources.map { it.expected })
        assertEquals(smb.metadata.type, consent.sources.first().expected.metadata.type)
        assertEquals(sftp.evidence, (review.request as OperationRequest.Copy).sources.last().expected)
        assertTrue(review.disclosures.any { "nonregular" in it && "OPEN" in it })
        assertTrue(f.engine.jobs().ok().isEmpty()); assertEquals(0, f.backend.createCalls)
    } }

    @Test fun protocolChoicesNeverPromoteSyntheticFactsOrPermitDestructiveSftpDavScope() = runBlocking { fixture { f ->
        for ((protocol, kind) in listOf(RemoteProtocol.SFTP to ObservedPathInterpretation.SFTP_PATH_RESOLUTION,
            RemoteProtocol.HTTPS_WEBDAV to ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION)) {
            val row = f.row().copy(location = remote(protocol, "/chosen"))
            val parent = f.parent().copy(location = remote(protocol, "/"))
            val choice = f.choice().copy(sourceInterpretations = mapOf(row.location to kind))
            assertTrue(f.model.prepare(OperationOffer.Delete(listOf(row), Instant.EPOCH), choice) is Outcome.Failed)
            assertTrue(f.model.prepare(OperationOffer.Rename(row, parent, "next"), choice.copy(outputInterpretation = kind)) is Outcome.Failed)
            assertTrue(f.model.prepare(OperationOffer.Create(parent, "fresh", CreationKind.EMPTY_FILE),
                f.choice().copy(outputInterpretation = kind)) is Outcome.Success)
        }
        val synthetic = f.row().copy(metadata = f.row().metadata.copy(type = Metadata.Synthetic(EntryType.REGULAR_FILE, "Caller explanation is not eligibility")))
        assertTrue(f.model.prepare(OperationOffer.Copy(listOf(synthetic), f.parent()), f.choice()) is Outcome.Failed)
        assertTrue(f.model.prepare(f.offer(), f.choice().copy(sourceInterpretations = mapOf(f.row().location to ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE))) is Outcome.Failed)
        assertTrue(f.model.prepare(f.offer(), f.choice().copy(sourceInterpretations = mapOf(remote(RemoteProtocol.SFTP, "/unselected") to ObservedPathInterpretation.SFTP_PATH_RESOLUTION))) is Outcome.Failed)
        assertTrue(f.engine.jobs().ok().isEmpty()); assertEquals(0, f.backend.createCalls)
    } }

    @Test fun interpretationMapIterationIsBoundedBeforeReviewOrAnyQueueEffects() = runBlocking { fixture { f ->
        var visited = 0
        val hostile = object : AbstractMap<Location, ObservedPathInterpretation>() {
            override val entries: Set<Map.Entry<Location, ObservedPathInterpretation>> = object : AbstractSet<Map.Entry<Location, ObservedPathInterpretation>>() {
                override val size: Int get() = error("Caller size is not a bound")
                override fun iterator() = object : Iterator<Map.Entry<Location, ObservedPathInterpretation>> {
                    override fun hasNext() = true
                    override fun next(): Map.Entry<Location, ObservedPathInterpretation> {
                        visited++; return java.util.AbstractMap.SimpleImmutableEntry(remote(RemoteProtocol.SFTP, "/$visited"), ObservedPathInterpretation.SFTP_PATH_RESOLUTION)
                    }
                }
            }
        }
        assertTrue(f.model.prepare(f.offer(), f.choice().copy(sourceInterpretations = hostile)) is Outcome.Failed)
        assertEquals(2, visited); assertTrue(f.model.pendingReviews().isEmpty())
        assertTrue(f.engine.jobs().ok().isEmpty()); assertEquals(0, f.backend.createCalls)
    } }

    @Test fun pendingReviewsRecoverActualOneUseHandlesAndNeverReplayConsumedChoices() = runBlocking { fixture { f ->
        val review = f.model.prepare(f.offer(), f.choice()).ok()
        val retained = f.model.pendingReviews(); assertSame(review, retained.single())
        f.model.discardReview(review).ok(); assertTrue(f.model.pendingReviews().isEmpty())
        assertSame(review, retained.single()); assertTrue(f.model.submit(review) is Outcome.Failed)
        val next = f.model.prepare(f.offer(), f.choice()).ok(); val job = f.model.submit(next).ok()
        assertTrue(f.model.pendingReviews().isEmpty()); assertEquals(JobState.COMPLETED, f.done(job).state)
        assertTrue(f.model.submit(next) is Outcome.Failed); assertEquals(1, f.backend.createCalls)
    } }

}
