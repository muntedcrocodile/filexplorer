package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.MutationGuarantee
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Instant

class ObservedV8ParentPolicyTest {
    private fun record(policy: ObservedParentPolicy): WorkJob {
        val endpoint = RemoteEndpoint(EndpointId("dav-account"), RemoteProtocol.HTTPS_WEBDAV, "example.invalid", 443)
        val location = Location.Remote(endpoint, AbsolutePath("/chosen"))
        val parent = ObservedPathDirectory(location, PathObservation("chosen", ObjectEvidence(null, null),
            EntryMetadata(type = Metadata.Reported(EntryType.DIRECTORY), created = Metadata.Reported(Instant.EPOCH))))
        val consent = ObservedPathConsent(emptyList(), parent, Instant.EPOCH, ObservedPathLimits(maxFiles = 1),
            ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION, policy)
        val request = OperationRequest.Create(location, "new", CreationKind.EMPTY_FILE, observedPath = consent)
        return WorkJob(JobId("job"), request, MutationGuarantee.CONDITIONAL, JobState.QUEUED, mutableListOf(
            WorkItem(ItemSnapshot(ItemId("item"), null, null, ItemState.PENDING, 0, null, null, emptyList(), emptyList()),
                observedCreation = ObservedCreationPlan(ObservedCreationMethod.STREAMED_CREATE_IF_ABSENT, consent.limits.maxBytes))))
    }
    @Test fun separatelyChosenPolicyAndOriginalFactsSurviveActualFileJournalReopen() {
        val root = Files.createTempDirectory("dav-parent-v8-")
        try {
            val original = record(ObservedParentPolicy.DAV_SINGLE_CHILD_CREATION_TIME_RISK)
            FileJobJournal(root.resolve("journal")).use { it.save(JournalCodec.encode(listOf(original))) }
            val reopened = FileJobJournal(root.resolve("journal")).use { JournalCodec.decode(it.load()!!).single() }
            assertEquals(original.request, reopened.request)
            assertEquals(Metadata.Reported(Instant.EPOCH), reopened.request.observedPathConsent()!!.parent!!.expected.metadata.created)
            for (version in 3..7) {
                try { JournalCodec.encode(listOf(original), version); fail("Cannot erase separate consent") }
                catch (_: IllegalArgumentException) { }
            }
        } finally { Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::delete) } }
    }
    @Test fun priorV7RecordNeverAcquiresParentRiskChoice() {
        val old = record(ObservedParentPolicy.ORIGINAL_FACTS)
        val reopened = JournalCodec.decode(JournalCodec.encode(listOf(old), 7)).single()
        assertEquals(old.request, reopened.request)
        assertEquals(ObservedParentPolicy.ORIGINAL_FACTS, reopened.request.observedPathConsent()!!.parentPolicy)
    }
    @Test fun newChoiceCannotBecomeDirectoryCreateBatchOrAnotherProtocol() {
        val request = record(ObservedParentPolicy.DAV_SINGLE_CHILD_CREATION_TIME_RISK).request as OperationRequest.Create
        val choice = request.observedPath!!
        for (bad in listOf(request.copy(kind = CreationKind.DIRECTORY), request.copy(observedPath = choice.copy(limits = choice.limits.copy(maxFiles = 2))),
            request.copy(observedPath = choice.copy(outputInterpretation = ObservedPathInterpretation.REPORTED_REGULAR_FILE)))) {
            try { bad.freezeObservedPath(); fail("Invalid expansion must refuse") } catch (_: IllegalArgumentException) { }
        }
    }
}
