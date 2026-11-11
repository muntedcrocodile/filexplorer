package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.time.Instant

class ObservedOwnedJobsTest {
    private fun <T> Outcome<T>.ok(): T = (this as Outcome.Success).value
    private class Fixture {
        val root = Files.createTempDirectory("owned-job-"); val user = Files.createDirectory(root.resolve("user"))
        val input = Files.createDirectory(user.resolve("input")); val output = Files.createDirectory(user.resolve("output"))
        val strong = DiskBackend()
        val local = object : StorageBackend by strong {
            override fun observedPathCapabilities() = setOf(ObservedPathVerb.READ)
            override suspend fun openReadObserved(source: ObservedPathSource, offset: Long): Outcome<ContentReader> {
                val row = (strong.inspect(source.location) as Outcome.Success).value
                observedPathMismatch(row, source)?.let { return Outcome.Failed(it) }
                return strong.openRead(source.location, source.expected.evidence, offset)
            }
        }; val protocol = InterpretedDiskBackend(user, RemoteProtocol.SMB3); val remote = OwnedInterpretedDiskBackend(protocol)
        val registry = BackendRegistry(listOf(local, remote)); val journal = root.resolve("journal")
        lateinit var engine: DurableJobEngine
        suspend fun open() { engine = DurableJobEngine.open(registry, FileJobJournal(journal)) }
        suspend fun close() { engine.shutdown(); Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
        fun parent(path: Path = output) = protocol.entry(protocol.location(path)).let { ObservedPathDirectory(it.location, PathObservation.from(it)) }
        fun source(path: Path) = protocol.entry(protocol.location(path)).let { ObservedPathSource(it.location, PathObservation.from(it), protocol.kind) }
        suspend fun done(id: JobId): JobSnapshot = withTimeout(5000) { while (true) {
            val row = (engine.jobs() as Outcome.Success).value.single { it.id == id }
            if (row.state !in setOf(JobState.RUNNING, JobState.QUEUED, JobState.CANCELLING)) return@withTimeout row
            delay(2)
        }; error("unreachable") }
    }
    @Test fun twoActualSourcesUseOwnedCreationAndAttributableParentProgressThenReopenCompleted() = runBlocking {
        val f = Fixture(); f.open()
        try {
            val paths = listOf(Files.writeString(f.input.resolve("first β"), "one"), Files.writeString(f.input.resolve("second"), "two"))
            val rows = paths.map { f.local.inspect(f.strong.location(it)).ok() }
            val sources = rows.map { ObservedPathSource(it.location, PathObservation.from(it)) }
            val request = OperationRequest.Copy(rows.map { SourceObject(it.location, it.evidence) }, f.protocol.location(f.output),
                observedPath = ObservedPathConsent(sources, f.parent(), Instant.EPOCH, outputInterpretation = f.protocol.kind))
            f.remote.beforeEffect = {
                val job = JournalCodec.decode(Files.readAllBytes(f.journal.resolve("jobs.bin"))).single()
                assertEquals(ObservedCreationMethod.OWNED_HANDLE_CREATE_IF_ABSENT, job.items.first().observedCreation!!.method)
                assertEquals(ObservedReplacementMethod.OWNED_HANDLE, job.items.first().observedReplacementPlan!!.method)
                assertFalse(f.engine.inspectOwnerCustody().ok().quiescent)
            }
            val id = f.engine.submit(request).ok(); val row = f.done(id)
            assertEquals(row.failures.toString() + row.items.flatMap { it.failures }, JobState.COMPLETED, row.state)
            assertEquals(2, f.remote.creates); assertEquals(2, f.remote.joins)
            assertEquals("one", Files.readString(f.output.resolve("first β"))); assertEquals("two", Files.readString(f.output.resolve("second")))
            row.items.forEach { assertNull(it.observedPathResult!!.streamedBodyBytesWritten); assertNotNull(it.observedPathResult!!.verification) }
            f.engine.shutdown(); f.open(); assertEquals(JobState.COMPLETED, f.done(id).state); assertEquals(request, f.done(id).request); assertEquals(2, f.remote.creates)
        } finally { f.close() }
    }
    @Test fun immutableEditorInputIsNeverModifiedAndOwnedTargetOnlyTruncatesAfterJournalIntent() = runBlocking {
        val f = Fixture(); f.open()
        try {
            val target = Files.writeString(f.output.resolve("target"), "old external target")
            val input = Files.writeString(f.input.resolve("immutable"), "replacement bytes")
            val source = f.source(target)
            f.remote.beforeEffect = {
                assertEquals("old external target", Files.readString(target))
                val job = JournalCodec.decode(Files.readAllBytes(f.journal.resolve("jobs.bin"))).single()
                assertEquals("OBS_OWNED_REPLACE", job.items.single().intent)
                assertEquals(ObservedReplacementPlan(ObservedReplacementMethod.OWNED_HANDLE, 1000), job.items.single().observedReplacementPlan)
            }
            val request = OperationRequest.ReplaceContent(SourceObject(source.location, source.expected.evidence), f.strong.location(input), false,
                ObservedPathConsent(listOf(source), f.parent(), Instant.EPOCH, ObservedPathLimits(maxBytes = 1000), f.protocol.kind))
            val id = f.engine.submit(request).ok(); val row = f.done(id)
            assertEquals(row.failures.toString() + row.items.flatMap { it.failures }, JobState.COMPLETED, row.state)
            assertEquals(1, f.remote.truncates); assertEquals("replacement bytes", Files.readString(target)); assertEquals("replacement bytes", Files.readString(input))
            assertEquals(source.location, row.items.single().observedPathResult!!.verification!!.destination.location)
            f.engine.shutdown(); f.open(); assertEquals(JobState.COMPLETED, f.done(id).state); assertEquals(1, f.remote.truncates)
        } finally { f.close() }
    }
    @Test fun crashedOwnedEffectIntentAndReturnedAddressAreAttentionNeverReplayed() = runBlocking {
        val f = Fixture(); f.open()
        try {
            val source = Files.writeString(f.input.resolve("source"), "retained source")
            val entry = f.local.inspect(f.strong.location(source)).ok(); val observed = ObservedPathSource(entry.location, PathObservation.from(entry))
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            f.remote.beforeCapture = { entered.complete(Unit); release.await() }
            val request = OperationRequest.Copy(listOf(SourceObject(entry.location, entry.evidence)), f.protocol.location(f.output),
                observedPath = ObservedPathConsent(listOf(observed), f.parent(), Instant.EPOCH, outputInterpretation = f.protocol.kind))
            val id = f.engine.submit(request).ok(); entered.await()
            val closing = async { f.engine.shutdown() }; yield(); assertFalse(closing.isCompleted)
            release.complete(Unit); closing.await()
            f.remote.beforeCapture = null; f.open()
            assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(1, f.remote.creates)
            assertEquals("retained source", Files.readString(source)); assertTrue(Files.exists(f.output.resolve("source")))
        } finally { f.close() }
    }
    @Test fun actualReopenMissingIntentOwnedRunningRefusesAndV6NeverInfersNewOwnedPorts() = runBlocking {
        val f = Fixture(); f.open()
        try {
            val path = Files.writeString(f.input.resolve("source"), "retained")
            val row = f.local.inspect(f.strong.location(path)).ok(); val observed = ObservedPathSource(row.location, PathObservation.from(row))
            val request = OperationRequest.Copy(listOf(SourceObject(row.location, row.evidence)), f.protocol.location(f.output),
                observedPath = ObservedPathConsent(listOf(observed), f.parent(), Instant.EPOCH, outputInterpretation = f.protocol.kind))
            val entered = CompletableDeferred<Unit>()
            f.remote.beforeEffect = { entered.complete(Unit); awaitCancellation() }
            val id = f.engine.submit(request).ok(); entered.await(); f.engine.shutdown()
            val records = FileJobJournal(f.journal).use { JournalCodec.decode(it.load()!!) }
            val job = records.single(); val item = job.items.single()
            job.state = JobState.RUNNING; item.snapshot = item.snapshot.copy(state = ItemState.RUNNING, completedBytes = 0, checkpoint = item.snapshot.checkpoint?.copy(phase = TransferPhase.PREPARING))
            item.intent = null; item.observedOutput = null
            FileJobJournal(f.journal).use { it.save(JournalCodec.encode(records)) }
            f.remote.beforeEffect = null; f.open()
            assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state); assertEquals(0, f.remote.creates)
            f.engine.shutdown()
            job.state = JobState.QUEUED; item.snapshot = item.snapshot.copy(state = ItemState.PENDING)
            item.observedCreation = ObservedCreationPlan(ObservedCreationMethod.SPLIT_FRESH)
            item.observedReplacementPlan = ObservedReplacementPlan(ObservedReplacementMethod.LEGACY_DIRECT)
            FileJobJournal(f.journal).use { it.save(JournalCodec.encode(records, 6)) }
            f.open(); assertEquals(JobState.NEEDS_ATTENTION, f.done(id).state)
            assertEquals(0, f.remote.creates); assertEquals(1, f.remote.opens)
            assertEquals("retained", Files.readString(path)); assertFalse(Files.exists(f.output.resolve("source")))
        } finally { f.close() }
    }

}
