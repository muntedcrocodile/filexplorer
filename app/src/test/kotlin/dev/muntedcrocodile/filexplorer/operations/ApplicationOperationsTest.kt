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
        val record = f.model.snapshots().single(); assertEquals(AdmissionPhase.UNKNOWN, record.phase)
        assertEquals(original.evidence, (record.request as OperationRequest.Copy).sources.single().expected)
        assertTrue(f.engine.jobs().ok().isEmpty()); assertEquals(0, f.backend.createCalls)
        f.model.shutdown(); assertTrue(f.custody.quiesce(f.lease) is Outcome.Failed)
        assertTrue(f.custody.reserve() is Outcome.Failed)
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

}
