package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

class ManagedInputJournalTest {
    private val input = SourceObject(Location.Local(AbsolutePath("/private/frozen-input")),
        ObjectEvidence("actual-object", "actual-revision", Metadata.Reported(3L), Metadata.Reported(Instant.EPOCH)))
    private fun image(state: JobState = JobState.QUEUED): JobJournalImage {
        val target = SourceObject(Location.Local(AbsolutePath("/user/target")), ObjectEvidence("target", "revision"))
        val request = OperationRequest.ReplaceContent(target, input.location, false)
        val job = WorkJob(JobId("actual-job"), request, MutationGuarantee.CONDITIONAL, state,
            mutableListOf(WorkItem(ItemSnapshot(ItemId("actual-item"), target.location, null,
                if (state == JobState.COMPLETED) ItemState.COMPLETED else ItemState.PENDING,
                0, 3, null, emptyList(), emptyList()), editorInput = ObservedObject(input.location, input.expected))),
            binding = DirectoryBinding(DirectoryIdentity(Location.Local(AbsolutePath("/user")), "directory")))
        val row = ManagedInputRecord(ManagedInputRef("input-1"), "frozen-input", 64, ManagedInputPhase.CLAIMED,
            input, "a".repeat(64), 3, job.id, listOf(ManagedReadRecord("scope-1", ManagedReadPhase.INTENT, 4)))
        return JobJournalImage(listOf(job), listOf(row))
    }
    private fun erase(root: java.nio.file.Path) { Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    @Test fun exactCatalogAndFullClaimedJobReopenFromOneActualJournalImage() {
        val root = Files.createTempDirectory("managed-image-")
        try {
            val original = image()
            FileJobJournal(root.resolve("journal")).use { it.save(JournalCodec.encodeImage(original)) }
            val reopened = FileJobJournal(root.resolve("journal")).use { JournalCodec.decodeImage(it.load()!!) }
            assertEquals(original.managedInputs, reopened.managedInputs)
            assertEquals(original.jobs.single().request, reopened.jobs.single().request)
            assertEquals(original.jobs.single().id, reopened.managedInputs.single().jobId)
            try { JournalCodec.decode(JournalCodec.encodeImage(original)); fail("No catalog-dropping legacy projection") } catch (_: IllegalArgumentException) { }
            for (version in 3..8) try { JournalCodec.encodeImage(original, version); fail("No downgrade") } catch (_: IllegalArgumentException) { }
        } finally { erase(root) }
    }
    @Test fun danglingMismatchedDuplicateAndUnsettledClaimsCannotCommit() {
        val original = image(); val row = original.managedInputs.single()
        val other = input.copy(location = Location.Local(AbsolutePath("/copied")))
        val bad = listOf(original.copy(jobs = emptyList()),
            original.copy(managedInputs = listOf(row, row)),
            original.copy(managedInputs = listOf(row.copy(source = other))),
            original.copy(managedInputs = listOf(row.copy(phase = ManagedInputPhase.SETTLED, futureReadsFrozen = true, jobScopeJoined = true))))
        for (value in bad) try { JournalCodec.encodeImage(value); fail("Invalid atomic image") } catch (_: IllegalArgumentException) { } catch (_: NoSuchElementException) { }
    }
    @Test fun restartRetainsOriginalFactsAndRefusesUnfinishedConsumerWithoutAnyBackendCall() = runBlocking {
        val root = Files.createTempDirectory("managed-reopen-")
        val original = image(); var calls = 0
        val backend = object : StorageBackend by LocalStorageBackend() {
            override val id = "must-not-acquire"
            override fun accepts(location: Location) = true
            override suspend fun inspect(location: Location): Outcome<DirectoryEntry> { calls++; error("No live managed issuer") }
            override suspend fun openRead(location: Location, expected: ObjectEvidence?, offset: Long): Outcome<ContentReader> { calls++; error("No legacy fallback") }
        }
        var engine: DurableJobEngine? = null
        try {
            FileJobJournal(root.resolve("journal")).use { it.save(JournalCodec.encodeImage(original)) }
            engine = DurableJobEngine.open(BackendRegistry(listOf(backend)), FileJobJournal(root.resolve("journal")))
            assertEquals(JobState.NEEDS_ATTENTION, (engine.jobs() as Outcome.Success).value.single().state)
            engine.shutdown(); engine = null
            val reopened = FileJobJournal(root.resolve("journal")).use { JournalCodec.decodeImage(it.load()!!) }
            assertEquals(ManagedInputPhase.UNKNOWN, reopened.managedInputs.single().phase)
            assertEquals(original.managedInputs.single().source, reopened.managedInputs.single().source)
            assertEquals(original.managedInputs.single().sha256, reopened.managedInputs.single().sha256)
            assertEquals(ManagedReadPhase.UNKNOWN, reopened.managedInputs.single().reads.single().phase)
            assertEquals(0, calls)
        } finally { engine?.shutdown(); erase(root) }
    }
    @Test fun completedLegacyV8DoesNotAcquireAnyManagedAuthority() {
        val old = image(JobState.COMPLETED).jobs
        val reopened = JournalCodec.decodeImage(JournalCodec.encode(old, 8))
        assertTrue(reopened.managedInputs.isEmpty())
        assertEquals(JobState.COMPLETED, reopened.jobs.single().state)
        assertEquals(old.single().request, reopened.jobs.single().request)
    }
    @Test fun checksumValidNoncanonicalNewBooleanAndTrailingDataRefuse() {
        val bytes = JournalCodec.encodeImage(image(),9)
        // In retained schema9, last byte is the new jobScopeJoined flag; canonical 0/1 is mandatory.
        val malformed = bytes.copyOf().also { it[it.lastIndex] = 2 }
        MessageDigest.getInstance("SHA-256").digest(malformed.copyOfRange(32, malformed.size)).copyInto(malformed)
        try { JournalCodec.decodeImage(malformed); fail("Noncanonical flag") } catch (_: IllegalStateException) { }
        val trailing = bytes + byteArrayOf(0)
        MessageDigest.getInstance("SHA-256").digest(trailing.copyOfRange(32, trailing.size)).copyInto(trailing)
        try { JournalCodec.decodeImage(trailing); fail("Trailing data") } catch (_: IllegalArgumentException) { }
    }
    @Test fun actualReadIdAndScopeCannotBecomeClosedByCountsAlone() {
        val original = image(JobState.COMPLETED); val row = original.managedInputs.single()
        val id = StrictReadId(UUID.randomUUID().toString())
        val closed = ManagedReadRecord("scope-1", ManagedReadPhase.CLOSE_CONFIRMED, 4, id, 3, 2, true)
        val settled = row.copy(phase = ManagedInputPhase.SETTLED, reads = listOf(closed), futureReadsFrozen = true, jobScopeJoined = true)
        val image = original.copy(managedInputs = listOf(settled))
        assertEquals(settled, JournalCodec.decodeImage(JournalCodec.encodeImage(image)).managedInputs.single())
        try { closed.copy(readId = null).validate(); fail("No read issuer correlation") } catch (_: IllegalArgumentException) { }
        try { image.copy(managedInputs = listOf(settled.copy(futureReadsFrozen = false))).validate(); fail("No future-consumer barrier") } catch (_: IllegalArgumentException) { }
    }
}
