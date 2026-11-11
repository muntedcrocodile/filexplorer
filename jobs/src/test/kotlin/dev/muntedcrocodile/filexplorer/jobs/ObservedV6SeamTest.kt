package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.time.Instant

class ObservedV6SeamTest {
    private fun <T> Outcome<T>.ok(): T = (this as Outcome.Success).value
    private val endpoint = RemoteEndpoint(EndpointId("dav-account"), RemoteProtocol.HTTPS_WEBDAV, "example.invalid", 443)
    private val parent = Location.Remote(endpoint, AbsolutePath("/root/"))
    private val output = Location.Remote(endpoint, AbsolutePath("/root/new"))
    private val parentObservation = ObservedPathDirectory(parent, PathObservation("root", ObjectEvidence("original-parent", "original-parent-revision"), EntryMetadata(type = Metadata.Reported(EntryType.DIRECTORY))))
    private val actual = ObservedPathSource(output, PathObservation("new", ObjectEvidence(null, "original-etag"),
        EntryMetadata(type = Metadata.Synthetic(EntryType.REGULAR_FILE, "DAV non-collection; POSIX unknown"))), ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION)
    private fun record(state: JobState = JobState.QUEUED): WorkJob {
        val request = OperationRequest.Create(parent, "new", CreationKind.EMPTY_FILE,
            observedPath = ObservedPathConsent(emptyList(), parentObservation, Instant.EPOCH, ObservedPathLimits(maxBytes = 100), actual.interpretation))
        val item = WorkItem(ItemSnapshot(ItemId("item"), null, null, ItemState.PENDING, 0, null, null, emptyList(), emptyList()),
            observedCreation = ObservedCreationPlan(ObservedCreationMethod.STREAMED_CREATE_IF_ABSENT, 100))
        return WorkJob(JobId("job"), request, MutationGuarantee.CONDITIONAL, state, mutableListOf(item))
    }
    private fun erase(root: Path) { Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    @Test fun v6FactsAndStreamLimitsSurviveActualFileJournalReopenWithoutDroppingChoices() {
        val root = Files.createTempDirectory("v6-codec-")
        try {
            val job = record(); val item = job.items.single()
            item.observedOutput = ObservedPathOutput("dav", "job:item", output, actual.expected, actual.interpretation)
            item.snapshot = item.snapshot.copy(observedPathResult = ObservedPathResult(actual, parentObservation,
                listOf(ObservedPathCheck.SINGLE_REQUEST_CONDITIONAL_CREATE), streamedBodyBytesWritten = 0))
            FileJobJournal(root.resolve("journal")).use { it.save(JournalCodec.encode(listOf(job))) }
            val reopened = FileJobJournal(root.resolve("journal")).use { JournalCodec.decode(it.load()!!).single() }
            assertEquals(job.request, reopened.request); assertEquals(item.observedCreation, reopened.items.single().observedCreation)
            assertEquals(actual, reopened.items.single().snapshot.observedPathResult!!.actual)
            assertEquals(0L, reopened.items.single().snapshot.observedPathResult!!.streamedBodyBytesWritten)
            assertEquals(item.observedOutput, reopened.items.single().observedOutput)
            for (version in 3..5) try { JournalCodec.encode(listOf(job), version); fail("Must not discard v6 fields") } catch (_: IllegalArgumentException) { }
        } finally { erase(root) }
    }
    @Test fun v5CompletionKeepsStrictSplitSemantics() {
        val root = Files.createTempDirectory("v5-migration-")
        try {
            val job = record(JobState.COMPLETED); job.items.single().snapshot = job.items.single().snapshot.copy(state = ItemState.COMPLETED)
            val strict = (job.request as OperationRequest.Create).copy(observedPath = job.request.observedPathConsent()!!.copy(outputInterpretation = ObservedPathInterpretation.REPORTED_REGULAR_FILE))
            val legacy = job.copy(request = strict); legacy.items.single().observedCreation = ObservedCreationPlan(ObservedCreationMethod.SPLIT_FRESH)
            FileJobJournal(root.resolve("journal")).use { it.save(JournalCodec.encode(listOf(legacy), 5)) }
            val decoded = FileJobJournal(root.resolve("journal")).use { JournalCodec.decode(it.load()!!).single() }
            assertEquals(JobState.COMPLETED, decoded.state)
            assertEquals(ObservedPathInterpretation.REPORTED_REGULAR_FILE, decoded.request.observedPathConsent()!!.outputInterpretation)
            assertEquals(ObservedCreationPlan(ObservedCreationMethod.SPLIT_FRESH), decoded.items.single().observedCreation)
            assertNull(decoded.items.single().snapshot.observedPathResult?.streamedBodyBytesWritten)
        } finally { erase(root) }
    }
    @Test fun interimSubmitAndRecoveredV6ChoiceRefuseWithRealQueueAndOutputUntouched() = runBlocking {
        val root = Files.createTempDirectory("v6-interim-"); val namespace = Files.createDirectory(root.resolve("output"))
        val backend = object : StorageBackend by LocalStorageBackend() {
            override val id = "must-not-run"
            override fun accepts(location: Location) = true
            override suspend fun inspect(location: Location): Outcome<DirectoryEntry> = error("Interim guard must precede IO")
        }
        var engine: DurableJobEngine? = null
        try {
            val journalPath = root.resolve("journal")
            engine = DurableJobEngine.open(BackendRegistry(listOf(backend)), FileJobJournal(journalPath))
            assertEquals(FailureCode.UNSUPPORTED, (engine.submit(record().request) as Outcome.Failed).failure.code)
            assertTrue(engine.jobs().ok().isEmpty()); engine.shutdown()
            FileJobJournal(journalPath).use { it.save(JournalCodec.encode(listOf(record()))) }
            engine = DurableJobEngine.open(BackendRegistry(listOf(backend)), FileJobJournal(journalPath))
            withTimeout(5000) { while (engine.jobs().ok().single().state in setOf(JobState.QUEUED, JobState.RUNNING)) delay(2) }
            val saved = engine.jobs().ok().single()
            assertEquals(record().request, saved.request); assertEquals(JobState.NEEDS_ATTENTION, saved.state)
            assertTrue(Files.newDirectoryStream(namespace).use { !it.iterator().hasNext() })
        } finally { engine?.shutdown(); erase(root) }
    }
    @Test fun strictNewOverloadActuallyCreatesAndRetainsThroughRealLegacyFixture() = runBlocking {
        val root = Files.createTempDirectory("v6-strict-port-")
        try {
            val backend = ObservedDiskBackend(root); val entry = backend.entry(backend.location(root)); var captured: ObservedPathOutput? = null
            backend.createFileObserved(ObservedPathDirectory(entry.location, PathObservation.from(entry)), "created", "op", 10, false,
                ObservedPathInterpretation.REPORTED_REGULAR_FILE) { captured = it }.ok()
            assertEquals(1, backend.createCalls); assertNotNull(captured); assertTrue(Files.exists(root.resolve("created")))
        } finally { erase(root) }
    }
    @Test fun sourceOutputConflictAndCanonicalAdmissionInterpretationsAreIndependentExactFacts() = runBlocking {
        val root = Files.createTempDirectory("v6-source-facts-")
        val smb = Location.Remote(RemoteEndpoint(EndpointId("smb"), RemoteProtocol.SMB3, "example.invalid", 445, "share"), AbsolutePath("/original"))
        val original = ObservedPathSource(smb, actual.expected.copy(rawName = "original"), ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE)
        val source = SourceObject(original.location, original.expected.evidence)
        val consent = ObservedPathConsent(listOf(original), parentObservation, Instant.EPOCH, outputInterpretation = actual.interpretation)
        val request = OperationRequest.Copy(listOf(source), parent, observedPath = consent)
        val item = WorkItem(ItemSnapshot(ItemId("item"), smb, null, ItemState.COMPLETED, 0, null, null, emptyList(), emptyList()),
            observedReplacement = actual, observedCreation = ObservedCreationPlan(ObservedCreationMethod.STREAMED_CREATE_IF_ABSENT, 100))
        val job = WorkJob(JobId("typed"), request, MutationGuarantee.CONDITIONAL, JobState.COMPLETED, mutableListOf(item),
            mutableListOf(JobConflict(ConflictId("conflict"), source, ObservedObject(output, actual.expected.evidence), actual)))
        var engine: DurableJobEngine? = null
        try {
            // Codec/admission-index fixture only: no claim that a remote mutation ran here.
            FileJobJournal(root.resolve("journal")).use { it.save(JournalCodec.encode(listOf(job))) }
            val decoded = FileJobJournal(root.resolve("journal")).use { JournalCodec.decode(it.load()!!).single() }
            assertEquals(request, decoded.request); assertEquals(actual, decoded.conflicts.single().observedPathDestination)
            assertEquals(actual, decoded.items.single().observedReplacement)
            engine = DurableJobEngine.open(BackendRegistry(emptyList()), FileJobJournal(root.resolve("journal")))
            assertEquals(listOf(job.id), engine.inspectCommittedAdmissions(request).ok().ids)
            val changed = request.copy(observedPath = consent.copy(sources = listOf(original.copy(interpretation = ObservedPathInterpretation.REPORTED_REGULAR_FILE))))
            assertTrue(engine.inspectCommittedAdmissions(changed).ok().ids.isEmpty())
            assertEquals(JobState.COMPLETED, engine.jobs().ok().single().state)
        } finally { engine?.shutdown(); erase(root) }
    }

}
