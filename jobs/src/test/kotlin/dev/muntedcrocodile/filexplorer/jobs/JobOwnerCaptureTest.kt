package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.file.*
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class JobOwnerCaptureTest {
    private fun <T> Outcome<T>.ok(): T = (this as Outcome.Success).value
    private class Journal(val disk: FileJobJournal) : JobJournal {
        @Volatile var failSave = false
        var afterSave = false
        var failClose = false
        var closes = 0
        var queued: ByteArray? = null
        @Volatile var beforeSave: (() -> Unit)? = null
        override fun load() = disk.load()
        override fun save(bytes: ByteArray) {
            beforeSave?.invoke()
            if (failSave && !afterSave) throw IOException("Injected private commit failure")
            disk.save(bytes)
            if (JournalCodec.decode(bytes).any { it.state == JobState.QUEUED }) queued = bytes.copyOf()
            if (failSave) throw IOException("Injected post-commit uncertainty")
        }
        override fun close() { closes++; if (failClose) throw IOException("Injected private close uncertainty"); disk.close() }
    }
    private inner class Fixture {
        val root = Files.createTempDirectory("owner-capture-")
        val input = Files.createDirectory(root.resolve("input"))
        val output = Files.createDirectory(root.resolve("output"))
        val path = Files.writeString(input.resolve("original"), "actual source bytes")
        val backend = ObservedDiskBackend(root)
        val registry = BackendRegistry(listOf(backend))
        val journalPath = root.resolve("journal")
        var engine: DurableJobEngine? = null
        fun request(): OperationRequest.Copy {
            val source = backend.entry(backend.location(path)).let { ObservedPathSource(it.location, PathObservation.from(it)) }
            val parent = backend.entry(backend.location(output)).let { ObservedPathDirectory(it.location, PathObservation.from(it)) }
            return OperationRequest.Copy(listOf(SourceObject(source.location, source.expected.evidence)), parent.location,
                TransferOptions(CopyVerification.SHA256_READ_BACK, false, false), observedPath = ObservedPathConsent(listOf(source), parent, Instant.EPOCH))
        }
        suspend fun open(journal: Journal = Journal(FileJobJournal(journalPath)), hook: (DurableJobEngine) -> Unit = {}): DurableJobEngine =
            DurableJobEngine.open(registry, journal, onOwnerOpened = { engine = it; hook(it) })
        suspend fun queued(): ByteArray {
            val entered = CompletableDeferred<Unit>()
            backend.beforeCreate = { entered.complete(Unit); awaitCancellation() }
            val journal = Journal(FileJobJournal(journalPath))
            val opened = open(journal); opened.submit(request()).ok(); entered.await(); opened.shutdown()
            backend.beforeCreate = null
            val bytes = journal.queued!!
            FileJobJournal(journalPath).use { it.save(bytes) }
            return bytes
        }
        suspend fun cleanup() { engine?.shutdown(); Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }
    private suspend fun fixture(action: suspend (Fixture) -> Unit) { val f = Fixture(); try { withTimeout(15_000) { action(f) } } finally { f.cleanup() } }
    private suspend fun awaitPoison(engine: DurableJobEngine) = withTimeout(5000) {
        while (engine.inspectOwnerCustody().ok().admissionOpen) delay(2)
    }

    @Test fun recoveredFactoryReturnCancellationRetainsActualOwnerAndPoisonedAddress() = runBlocking { fixture { f ->
        f.queued()
        val journal = Journal(FileJobJournal(f.journalPath))
        val created = CompletableDeferred<Unit>()
        f.backend.beforeRetain = { journal.failSave = true; created.complete(Unit) }
        val hookEntered = CountDownLatch(1); val releaseHook = CountDownLatch(1)
        val callerBlocked = CountDownLatch(1); val releaseCaller = CountDownLatch(1)
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { caller ->
            val opening = async(caller) { f.open(journal) { hookEntered.countDown(); check(releaseHook.await(5, TimeUnit.SECONDS)) } }
            assertTrue(withContext(Dispatchers.IO) { hookEntered.await(5, TimeUnit.SECONDS) })
            val blocker = launch(caller) { callerBlocked.countDown(); check(releaseCaller.await(5, TimeUnit.SECONDS)) }
            assertTrue(withContext(Dispatchers.IO) { callerBlocked.await(5, TimeUnit.SECONDS) })
            releaseHook.countDown()
            created.await(); val actual = f.engine!!; awaitPoison(actual)
            assertTrue(Files.exists(f.output.resolve("original")))
            opening.cancel(); releaseCaller.countDown(); blocker.join()
            try { opening.await(); fail("Cancellation must propagate") } catch (_: CancellationException) { }
            val report = actual.inspectOwnerCustody(1000).ok()
            assertTrue(report.quiescent); assertTrue(report.journalCloseConfirmed)
            assertEquals(f.backend.location(f.output.resolve("original")), report.unconfirmed.entries.single().location)
            assertTrue(actual.jobs() is Outcome.Failed); assertEquals(1, journal.closes)
            assertEquals("actual source bytes", Files.readString(f.path))
            val reopened = f.open(); assertTrue(reopened.inspectOwnerCustody().ok().unconfirmed.entries.isEmpty())
            assertEquals(JobState.NEEDS_ATTENTION, reopened.jobs().ok().single().state)
            assertEquals(1, f.backend.createCalls)
        }
    } }

    @Test fun shutdownWaitsForActualDelayedKnownResultAndConfirmedClose() = runBlocking { fixture { f ->
        val journal = Journal(FileJobJournal(f.journalPath)); val engine = f.open(journal)
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.backend.beforeRetain = { entered.complete(Unit); release.await(); journal.failSave = true }
        engine.submit(f.request()).ok(); entered.await()
        val shutdown = async { engine.shutdown() }; yield()
        val during = engine.inspectOwnerCustody().ok(); assertFalse(during.quiescent); assertFalse(during.journalCloseConfirmed)
        assertFalse(shutdown.isCompleted); release.complete(Unit); shutdown.await()
        val closed = engine.inspectOwnerCustody().ok(); assertTrue(closed.quiescent); assertTrue(closed.journalCloseConfirmed)
        assertEquals(1, closed.unconfirmed.entries.size); assertEquals(closed, engine.inspectOwnerCustody().ok())
        assertEquals(0, f.backend.writerOpens); assertEquals("actual source bytes", Files.readString(f.path))
    } }

    @Test fun onlySuccessfulSaveConfirmsAddressesBeforeAndAfterRenameFailure() = runBlocking {
        for (after in listOf(false, true)) fixture { f ->
            val journal = Journal(FileJobJournal(f.journalPath)); journal.afterSave = after
            val engine = f.open(journal); f.backend.beforeRetain = { journal.failSave = true }
            val id = engine.submit(f.request()).ok(); awaitPoison(engine); engine.shutdown()
            val fact = engine.inspectOwnerCustody().ok().unconfirmed.entries.single()
            assertEquals(id, fact.job); assertEquals(f.backend.location(f.output.resolve("original")), fact.location)
            assertEquals(ObservedPathCustodyPersistence.PERSISTENCE_UNCONFIRMED, fact.persistence)
            assertEquals(fact, engine.emergencyObservedCustody().ok().entries.single())
            // A throw AFTER a real fsync/rename still is not acknowledged in the live index.
            assertEquals(after, JournalCodec.decode(Files.readAllBytes(f.journalPath.resolve("jobs.bin"))).single().items.single().observedOutput != null)
        }
    }

    @Test fun cancelledBeforeWakeStillCapturesOwnerAndClosesJournalOnce() = runBlocking { fixture { f ->
        f.queued(); val journal = Journal(FileJobJournal(f.journalPath))
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val opening = async(Dispatchers.Default) { f.open(journal) { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) } }
        assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
        opening.cancel(); release.countDown()
        try { opening.await(); fail() } catch (_: CancellationException) { }
        assertTrue(f.engine!!.inspectOwnerCustody().ok().journalCloseConfirmed)
        assertEquals(1, journal.closes); assertFalse(Files.exists(f.output.resolve("original")))
    } }

    @Test fun hookFailurePreservesPrimaryAndCloseFailureRetainsEngineWithoutRetry() = runBlocking {
        val f = Fixture(); val journal = Journal(FileJobJournal(f.journalPath)); journal.failClose = true
        val primary = CancellationException("Injected cancellation")
        try {
            try { f.open(journal) { throw primary }; fail() } catch (e: CancellationException) {
                assertTrue(generateSequence<Throwable>(e) { it.cause }.any { value -> value.suppressed.any { it is RetainedJobOwnerFailure && it.ownership === f.engine } })
            }
            assertFalse(f.engine!!.inspectOwnerCustody().ok().journalCloseConfirmed)
            try { f.engine!!.shutdown(); fail() } catch (_: IOException) { }
            assertEquals(1, journal.closes); assertFalse(Files.exists(f.output.resolve("original")))
        } finally { journal.disk.close(); f.engine = null; f.cleanup() }
    }

    @Test fun committedRequestIndexOwnsFactsAndExcludesAllThreePriorExactAdmissions() = runBlocking { fixture { f ->
        val strong = DiskBackend(); val registry = BackendRegistry(listOf(strong))
        val engine = DurableJobEngine.open(registry, FileJobJournal(f.journalPath)); f.engine = engine
        val source = strong.inspect(f.backend.location(f.path)).ok().let { SourceObject(it.location, it.evidence) }
        val caller = mutableListOf(source)
        val request = OperationRequest.Checksum(caller, ChecksumAlgorithm.SHA256)
        val prior = (1..3).map { engine.submit(request).ok() }.toSet()
        val baseline = engine.inspectCommittedAdmissions(request, limit = 1000).ok()
        assertEquals(prior, baseline.ids.toSet()); assertFalse(baseline.truncated)
        assertTrue(engine.inspectCommittedAdmissions(request).ok().truncated)
        val id = engine.submit(request).ok(); caller.clear()
        val exposed = (engine.jobs().ok().first().request as OperationRequest.Checksum).sources
        try { (exposed as MutableList<SourceObject>).clear(); fail("Stored request must be immutable") } catch (_: UnsupportedOperationException) { }
        val ownedQuery = OperationRequest.Checksum(listOf(source), ChecksumAlgorithm.SHA256)
        assertEquals(listOf(id), engine.inspectCommittedAdmissions(ownedQuery, prior).ok().ids)
        engine.shutdown()
        val reopened = DurableJobEngine.open(registry, FileJobJournal(f.journalPath)); f.engine = reopened
        assertEquals(listOf(id), reopened.inspectCommittedAdmissions(ownedQuery, prior).ok().ids)
        assertEquals("actual source bytes", Files.readString(f.path))
    } }
    @Test fun failedAdmissionCommitNeverEntersConfirmedRequestIndex() = runBlocking {
        for (after in listOf(false, true)) fixture { f ->
            val journal = Journal(FileJobJournal(f.journalPath)); val engine = f.open(journal)
            val request = f.request(); journal.afterSave = after; journal.failSave = true
            assertTrue(engine.submit(request) is Outcome.Failed)
            assertTrue(engine.inspectCommittedAdmissions(request, limit = 1000).ok().ids.isEmpty())
            assertTrue(engine.jobs() is Outcome.Failed); assertFalse(Files.exists(f.output.resolve("original")))
            engine.shutdown()
            assertEquals(if (after) 1 else 0, JournalCodec.decode(Files.readAllBytes(f.journalPath.resolve("jobs.bin"))).size)
        }
    }

    @Test fun admissionQueryFreezesCallerFactsAndExclusionsBeforeMutexSuspension() = runBlocking { fixture { f ->
        val strong = DiskBackend(); val registry = BackendRegistry(listOf(strong)); val journal = Journal(FileJobJournal(f.journalPath))
        val engine = DurableJobEngine.open(registry, journal); f.engine = engine
        val source = strong.inspect(f.backend.location(f.path)).ok().let { SourceObject(it.location, it.evidence) }
        val request = OperationRequest.Checksum(listOf(source), ChecksumAlgorithm.SHA256)
        val old = (1..3).map { engine.submit(request).ok() }.toMutableSet()
        withTimeout(5000) { while (engine.jobs().ok().any { it.state != JobState.COMPLETED }) delay(2) }
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        journal.beforeSave = { journal.beforeSave = null; entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        val submitting = async(Dispatchers.IO) { engine.submit(request).ok() }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            val querySources = mutableListOf(source)
            val query = async(start = CoroutineStart.UNDISPATCHED) { engine.inspectCommittedAdmissions(OperationRequest.Checksum(querySources, ChecksumAlgorithm.SHA256), old, 1000).ok() }
            old.clear(); querySources.clear(); release.countDown()
            assertEquals(listOf(submitting.await()), query.await().ids)
        } finally { release.countDown() }
    } }
    @Test fun unconfirmedAddressFilteringPrecedesLimitAcrossActualCompletedHistory() = runBlocking { fixture { f ->
        val journal = Journal(FileJobJournal(f.journalPath)); val engine = f.open(journal)
        engine.submit(f.request()).ok()
        withTimeout(5000) { while (engine.jobs().ok().single().state != JobState.COMPLETED) delay(2) }
        val parent = f.backend.entry(f.backend.location(f.output)).let { ObservedPathDirectory(it.location, PathObservation.from(it)) }
        f.backend.beforeRetain = { journal.failSave = true }
        val request = OperationRequest.Create(parent.location, "second", CreationKind.EMPTY_FILE,
            observedPath = ObservedPathConsent(emptyList(), parent, Instant.EPOCH))
        val id = engine.submit(request).ok(); awaitPoison(engine); engine.shutdown()
        val report = engine.inspectOwnerCustody(1).ok()
        assertFalse(report.unconfirmed.truncated); assertEquals(id, report.unconfirmed.entries.single().job)
        assertEquals(f.backend.location(f.output.resolve("second")), report.unconfirmed.entries.single().location)
        assertTrue(engine.emergencyObservedCustody(1).ok().truncated)
        assertEquals("actual source bytes", Files.readString(f.output.resolve("original")))
    } }

}
