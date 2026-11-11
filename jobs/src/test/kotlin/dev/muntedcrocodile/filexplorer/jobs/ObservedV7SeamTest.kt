package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.time.Instant

class ObservedV7SeamTest {
    private val kind = ObservedPathInterpretation.SFTP_PATH_RESOLUTION
    private val endpoint = RemoteEndpoint(EndpointId("account"), RemoteProtocol.SFTP, "example.invalid", 22)
    private val location = Location.Remote(endpoint, AbsolutePath("/chosen"))
    private val parent = ObservedPathDirectory(location, PathObservation("chosen", ObjectEvidence(null, "original"), EntryMetadata(type = Metadata.Reported(EntryType.DIRECTORY))))
    private fun record(): WorkJob {
        val request = OperationRequest.Create(location, "new", CreationKind.EMPTY_FILE, observedPath = ObservedPathConsent(emptyList(), parent, Instant.EPOCH, ObservedPathLimits(maxBytes = 100), kind))
        return WorkJob(JobId("job"), request, MutationGuarantee.CONDITIONAL, JobState.QUEUED, mutableListOf(
            WorkItem(ItemSnapshot(ItemId("item"), null, null, ItemState.PENDING, 0, null, null, emptyList(), emptyList()), observedCreation = ObservedCreationPlan(ObservedCreationMethod.OWNED_HANDLE_CREATE_IF_ABSENT, 100))))
    }
    private fun erase(p: Path) { Files.walk(p).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    @Test fun exactOwnedPlansAndOriginalCapsSurviveRealJournalReopenAndOlderWritersRefuse() {
        val root = Files.createTempDirectory("v7-seam-")
        try {
            val job = record()
            FileJobJournal(root.resolve("journal")).use { it.save(JournalCodec.encode(listOf(job))) }
            val reopened = FileJobJournal(root.resolve("journal")).use { JournalCodec.decode(it.load()!!).single() }
            assertEquals(job.request, reopened.request); assertEquals(job.items.single().observedCreation, reopened.items.single().observedCreation)
            for (version in 3..6) try { JournalCodec.encode(listOf(job), version); fail("New authority cannot become old") } catch (_: IllegalArgumentException) { }
            val source = ObservedPathSource(location.copy(path = AbsolutePath("/chosen/old")), PathObservation("old", ObjectEvidence(null, null), EntryMetadata(type = Metadata.Reported(EntryType.REGULAR_FILE))), kind)
            val replace = OperationRequest.ReplaceContent(SourceObject(source.location, source.expected.evidence), Location.Local(AbsolutePath("/immutable")), false,
                observedPath = ObservedPathConsent(listOf(source), parent, Instant.EPOCH, ObservedPathLimits(maxBytes = 100), kind))
            val item = WorkItem(job.items.single().snapshot.copy(source = source.location), observedReplacementPlan = ObservedReplacementPlan(ObservedReplacementMethod.OWNED_HANDLE, 77))
            val replacementJob = job.copy(request = replace, items = mutableListOf(item))
            FileJobJournal(root.resolve("journal")).use { it.save(JournalCodec.encode(listOf(replacementJob))) }
            val replacement = FileJobJournal(root.resolve("journal")).use { JournalCodec.decode(it.load()!!).single() }
            assertEquals(item.observedReplacementPlan, replacement.items.single().observedReplacementPlan)
            try { JournalCodec.encode(listOf(replacementJob), 6); fail() } catch (_: IllegalArgumentException) { }
        } finally { erase(root) }
    }
    @Test fun v6CopyMigrationNeverInfersOwnedReplacementAndCompletedRemainsCompleted() {
        val source = ObservedPathSource(location.copy(path = AbsolutePath("/chosen/source")), PathObservation("source", ObjectEvidence(null, null), EntryMetadata(type = Metadata.Reported(EntryType.REGULAR_FILE))))
        val request = OperationRequest.Copy(listOf(SourceObject(source.location, source.expected.evidence)), location,
            observedPath = ObservedPathConsent(listOf(source), parent, Instant.EPOCH))
        val job = record().copy(request = request, state = JobState.COMPLETED, items = mutableListOf(WorkItem(record().items.single().snapshot.copy(source = source.location, state = ItemState.COMPLETED), observedCreation = ObservedCreationPlan(ObservedCreationMethod.SPLIT_FRESH))))
        val old = JournalCodec.decode(JournalCodec.encode(listOf(job), 6)).single()
        assertEquals(JobState.COMPLETED, old.state)
        assertEquals(ObservedReplacementPlan(ObservedReplacementMethod.LEGACY_DIRECT), old.items.single().observedReplacementPlan)
    }
    @Test fun interimSubmitAndReopenedOwnedPlanRefuseBeforeIOAndLeaveActualNamespaceUntouched() = runBlocking {
        val root = Files.createTempDirectory("v7-refuse-")
        val backend = object : StorageBackend by LocalStorageBackend() {
            override val id = "guard"
            override fun accepts(location: Location) = true
            override suspend fun inspect(location: Location): Outcome<DirectoryEntry> = error("Must refuse before IO")
        }
        var engine: DurableJobEngine? = null
        try {
            engine = DurableJobEngine.open(BackendRegistry(listOf(backend)), FileJobJournal(root.resolve("journal")))
            assertEquals(FailureCode.UNSUPPORTED, (engine.submit(record().request) as Outcome.Failed).failure.code)
            assertTrue((engine.jobs() as Outcome.Success).value.isEmpty()); engine.shutdown()
            FileJobJournal(root.resolve("journal")).use { it.save(JournalCodec.encode(listOf(record()))) }
            engine = DurableJobEngine.open(BackendRegistry(listOf(backend)), FileJobJournal(root.resolve("journal")))
            withTimeout(5000) { while ((engine.jobs() as Outcome.Success).value.single().state in setOf(JobState.QUEUED, JobState.RUNNING)) delay(2) }
            assertEquals(JobState.NEEDS_ATTENTION, (engine.jobs() as Outcome.Success).value.single().state)
            assertFalse(Files.exists(root.resolve("new")))
        } finally { engine?.shutdown(); erase(root) }
    }
}
