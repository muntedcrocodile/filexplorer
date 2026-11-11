package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.file.*
import java.time.Instant

class ApplicationJobCustodyTest {
    private fun <T> Outcome<T>.ok(): T = (this as Outcome.Success).value
    private inner class Fixture {
        val root = Files.createTempDirectory("application-custody-")
        val input = Files.createDirectory(root.resolve("input")); val output = Files.createDirectory(root.resolve("output"))
        val source = Files.writeString(input.resolve("file"), "external actual source")
        val backend = RuntimeObservedDiskBackend(root)
        val custody = ApplicationJobCustody()
        val lease = custody.reserve().ok()
        val disk = FileJobJournal(root.resolve("journal"))
        var failSave = false; var afterSave = false; var failClose = false; var closes = 0
        val journal = object : JobJournal {
            override fun load() = disk.load()
            override fun save(bytes: ByteArray) { if (failSave && !afterSave) throw IOException("Injected private save failure"); disk.save(bytes); if (failSave) throw IOException("Injected post-save failure") }
            override fun close() { closes++; if (failClose) throw IOException("Injected close failure"); disk.close() }
        }
        var engine: DurableJobEngine? = null
        fun request(): OperationRequest.Copy {
            val row = backend.entry(backend.location(source)); val parent = backend.entry(backend.location(output))
            return OperationRequest.Copy(listOf(SourceObject(row.location, row.evidence)), parent.location,
                TransferOptions(CopyVerification.SHA256_READ_BACK, false, false), observedPath = ObservedPathConsent(listOf(ObservedPathSource(row.location, PathObservation.from(row))),
                    ObservedPathDirectory(parent.location, PathObservation.from(parent)), Instant.EPOCH))
        }
        suspend fun open() { engine = DurableJobEngine.open(BackendRegistry(listOf(backend)), journal, onOwnerOpened = { engine = it; custody.capture(lease, it) }); custody.activate(lease) }
        suspend fun poisoned() { withTimeout(5000) { while (engine!!.inspectOwnerCustody().ok().admissionOpen) delay(2) } }
        suspend fun cleanup() { if (failClose) disk.close() else engine?.shutdown(); Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }
    private suspend fun fixture(action: suspend (Fixture) -> Unit) { val f = Fixture(); try { withTimeout(15_000) { action(f) } } finally { f.cleanup() } }

    @Test fun actualPoisonedReturnedAddressInspectableAfterCloseAndExactMetadataAckOnly() = runBlocking {
        for (after in listOf(false, true)) fixture { f ->
            f.afterSave = after; f.open(); f.backend.beforeRetain = { f.failSave = true }
            val id = f.engine!!.submit(f.request()).ok(); f.poisoned()
            assertTrue(f.custody.ready(f.lease) is Outcome.Failed)
            assertTrue(f.custody.acknowledgeFacts(f.custody.inspect(1000).ok(), AddressFactDisposition.ADDRESS_FACTS_ONLY) is Outcome.Failed)
            assertTrue(f.custody.quiesce(f.lease) is Outcome.Failed)
            val known = f.custody.inspect(1000).ok()
            assertTrue(known.owner!!.quiescent); assertTrue(known.owner.journalCloseConfirmed)
            val fact = known.owner.unconfirmed.entries.single(); assertEquals(id, fact.job)
            assertEquals(f.backend.location(f.output.resolve("file")), fact.location)
            assertEquals(ObservedPathCustodyPersistence.PERSISTENCE_UNCONFIRMED, fact.persistence)
            assertTrue(f.engine!!.jobs() is Outcome.Failed); assertTrue(f.custody.reserve() is Outcome.Failed)
            assertTrue(ApplicationJobCustody().acknowledgeFacts(known, AddressFactDisposition.ADDRESS_FACTS_ONLY) is Outcome.Failed)
            val receipt = f.custody.acknowledgeFacts(known, AddressFactDisposition.ADDRESS_FACTS_ONLY).ok()
            assertEquals(listOf(fact), receipt.addresses); assertTrue(receipt.explicitAddressAcknowledgement)
            assertEquals(ApplicationCustodyPhase.EMPTY, f.custody.inspect().ok().phase)
            assertEquals(receipt, f.custody.inspect().ok().lastDisposition)
            assertTrue(f.custody.acknowledgeFacts(known, AddressFactDisposition.ADDRESS_FACTS_ONLY) is Outcome.Failed)
            f.custody.reserve().ok(); assertTrue(f.custody.acknowledgeFacts(known, AddressFactDisposition.ADDRESS_FACTS_ONLY) is Outcome.Failed)
            assertEquals(0, f.backend.writerOpens); assertEquals("external actual source", Files.readString(f.source))
        }
    }
    @Test fun delayedActualProviderResultMustSettleBeforeAddressAcknowledgement() = runBlocking { fixture { f ->
        f.open(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.backend.beforeRetain = { entered.complete(Unit); release.await(); f.failSave = true }
        f.engine!!.submit(f.request()).ok(); entered.await()
        val close = async { f.custody.quiesce(f.lease) }; yield()
        val early = f.custody.inspect(1000).ok(); assertFalse(early.owner!!.quiescent)
        assertTrue(f.custody.acknowledgeFacts(early, AddressFactDisposition.ADDRESS_FACTS_ONLY) is Outcome.Failed)
        release.complete(Unit); assertTrue(close.await() is Outcome.Failed)
        val actual = f.custody.inspect(1000).ok(); assertEquals(1, actual.owner!!.unconfirmed.entries.size)
        assertTrue(f.custody.acknowledgeFacts(early, AddressFactDisposition.ADDRESS_FACTS_ONLY) is Outcome.Failed)
        f.custody.acknowledgeFacts(actual, AddressFactDisposition.ADDRESS_FACTS_ONLY).ok()
        assertEquals(1, f.backend.createCalls); assertEquals(0L, Files.size(f.output.resolve("file")))
    } }
    @Test fun uncertainJournalCloseCannotBeAcknowledgedOrReplacedOrRetried() = runBlocking { fixture { f ->
        f.open(); f.failClose = true
        assertTrue(f.custody.quiesce(f.lease) is Outcome.Failed)
        val actual = f.custody.inspect(1000).ok(); assertEquals(ApplicationCustodyPhase.CLOSE_FAILED, actual.phase)
        assertFalse(actual.owner!!.journalCloseConfirmed)
        assertTrue(f.custody.acknowledgeFacts(actual, AddressFactDisposition.ADDRESS_FACTS_ONLY) is Outcome.Failed)
        assertTrue(f.custody.quiesce(f.lease) is Outcome.Failed); assertEquals(1, f.closes)
        assertTrue(f.custody.reserve() is Outcome.Failed)
    } }
    @Test fun healthyReopenedOwnersReleaseAndOnlyLastBoundedReceiptRemains() = runBlocking { fixture { f ->
        f.open(); f.engine!!.submit(f.request()).ok()
        withTimeout(5000) { while (f.engine!!.jobs().ok().single().state != JobState.COMPLETED) delay(2) }
        assertTrue(f.engine!!.inspectOwnerCustody().ok().unconfirmed.entries.isEmpty())
        assertEquals(1, f.engine!!.emergencyObservedCustody().ok().entries.size)
        f.custody.quiesce(f.lease).ok()
        var previous = f.custody.inspect().ok().lastDisposition!!.generation
        repeat(5) {
            val lease = f.custody.reserve().ok()
            val engine = DurableJobEngine.open(BackendRegistry(listOf(f.backend)), FileJobJournal(f.root.resolve("journal")), onOwnerOpened = { f.custody.capture(lease, it) })
            f.engine = engine; f.custody.activate(lease)
            assertEquals(JobState.COMPLETED, engine.jobs().ok().single().state)
            f.custody.quiesce(lease).ok(); val report = f.custody.inspect().ok()
            assertEquals(ApplicationCustodyPhase.EMPTY, report.phase); assertNotEquals(previous, report.lastDisposition!!.generation)
            assertTrue(report.lastDisposition.addresses.isEmpty()); previous = report.lastDisposition.generation
        }
        assertEquals(1, f.backend.createCalls)
    } }
    @Test fun actualCanonicalAdmissionsReconcileWithoutReplayAndUnknownNeverEvicts() = runBlocking { fixture { f ->
        val strong = DiskBackend(); val source = strong.inspect(f.backend.location(f.source)).ok().let { SourceObject(it.location, it.evidence) }
        val request = OperationRequest.Checksum(listOf(source), ChecksumAlgorithm.SHA256)
        val engine = DurableJobEngine.open(BackendRegistry(listOf(strong)), f.journal, onOwnerOpened = { f.custody.capture(f.lease, it) }); f.engine = engine; f.custody.activate(f.lease)
        val prior = (1..3).map { engine.submit(request).ok() }.toSet()
        val baseline = f.custody.matches(f.lease, request, emptySet(), 1000).ok()
        assertEquals(prior, baseline.ids.toSet()); assertFalse(baseline.truncated)
        var resolved: JobId? = null
        f.custody.hold(f.lease, "one", request, prior) { resolved = it }.ok()
        val actual = engine.submit(request).ok(); assertEquals(actual, f.custody.reconcile(f.lease, "one").ok()); assertEquals(actual, resolved)
        val all = f.custody.matches(f.lease, request, emptySet(), 1000).ok().ids.toSet()
        f.custody.hold(f.lease, "unknown", request, all) { fail("Cannot invent admission") }.ok()
        assertTrue(f.custody.reconcile(f.lease, "unknown") is Outcome.Failed)
        assertTrue(f.custody.quiesce(f.lease) is Outcome.Failed)
        val report = f.custody.inspect(1000).ok(); assertEquals(1, report.pendingAdmissions); assertTrue(report.owner!!.journalCloseConfirmed)
        assertTrue(f.custody.acknowledgeFacts(report, AddressFactDisposition.ADDRESS_FACTS_ONLY) is Outcome.Failed)
        assertTrue(f.custody.reserve() is Outcome.Failed)
        assertEquals(4, engine.inspectCommittedAdmissions(request, limit = 1000).ok().ids.size)
    } }
    @Test fun multipleActualMatchingAdmissionsRemainUnknownRatherThanChooseOne() = runBlocking { fixture { f ->
        f.open(); val request = f.request()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        // Hold the first actual create before namespace mutation. Otherwise its own effect
        // can correctly stale the second request before that admission is attempted.
        f.backend.beforeCreate = { entered.complete(Unit); release.await() }
        f.custody.hold(f.lease, "ambiguous", request, emptySet()) { fail("Not a unique admission") }.ok()
        f.engine!!.submit(request).ok(); entered.await(); f.engine!!.submit(request).ok()
        assertTrue(f.custody.reconcile(f.lease, "ambiguous") is Outcome.Failed)
        assertEquals(1, f.custody.inspect().ok().pendingAdmissions)
    } }
}
