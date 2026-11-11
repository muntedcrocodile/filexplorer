package dev.muntedcrocodile.filexplorer.core

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class ObservedPathModelTest {
    private val location = Location.Document("content://example/document/raw%2Fid", "content://example/tree/root")
    private val metadata = EntryMetadata(type = Metadata.Reported(EntryType.REGULAR_FILE), sizeBytes = Metadata.Reported(3), modified = Metadata.Reported(Instant.EPOCH))
    private val entry = DirectoryEntry(location, "raw\nname", metadata, ObjectEvidence(null, null, metadata.sizeBytes, metadata.modified))
    private fun source(value: DirectoryEntry = entry) = ObservedPathSource(value.location, PathObservation.from(value))
    @Test fun boundedFreezeDoesNotTrustCallerCollectionSize() {
        fun <T> misleading(values: List<T>) = object : List<T> by values {
            override val size: Int get() = throw AssertionError("Do not allocate from caller-reported size")
        }
        val request = OperationRequest.Copy(misleading(listOf(SourceObject(location, entry.evidence))), location,
            observedPath = ObservedPathConsent(misleading(listOf(source())), null, Instant.EPOCH, ObservedPathLimits(maxFiles = 1)))
        val owned = request.freezeObservedPath() as OperationRequest.Copy
        assertEquals(listOf(SourceObject(location, entry.evidence)), owned.sources)
        assertEquals(listOf(source()), owned.observedPath!!.sources)
    }
    @Test fun excessiveObservedSourcesRefuseBeforeReadingBeyondTheChosenLimit() {
        var reads = 0
        val supplied = object : List<ObservedPathSource> by listOf(source(), source()) {
            override fun iterator(): Iterator<ObservedPathSource> = object : Iterator<ObservedPathSource> {
                private var at = 0
                override fun hasNext() = at < 2
                override fun next(): ObservedPathSource { at++; reads++; return source() }
            }
        }
        val request = OperationRequest.Copy(listOf(SourceObject(location, entry.evidence)), location,
            observedPath = ObservedPathConsent(supplied, null, Instant.EPOCH, ObservedPathLimits(maxFiles = 1)))
        try { request.freezeObservedPath(); fail("Excessive observed consent must be refused") }
        catch (_: IllegalArgumentException) { }
        assertEquals(1, reads)
    }
    @Test fun availableOriginalTokensCannotBeDroppedRefreshedOrConfusedWithFacts() {
        val expected = source(entry.copy(evidence = entry.evidence.copy(objectToken = "original", revisionToken = "version")))
        assertEquals(FailureCode.UNSUPPORTED, observedPathMismatch(entry, expected)!!.code)
        assertEquals(FailureCode.CHANGED, observedPathMismatch(entry.copy(evidence = entry.evidence.copy(objectToken = "replacement", revisionToken = "version")), expected)!!.code)
        assertEquals(FailureCode.CHANGED, observedPathMismatch(entry.copy(evidence = expected.expected.evidence.copy(revisionToken = "changed-version")), expected)!!.code)
        assertEquals(FailureCode.UNSUPPORTED, observedPathMismatch(entry.copy(evidence = expected.expected.evidence.copy(revisionToken = null)), expected)!!.code)
        assertNull(observedPathMismatch(entry.copy(evidence = entry.evidence.copy(objectToken = "available-now", revisionToken = "current")), source()))
        assertNull(source().expected.evidence.objectToken) // comparison did NOT mint an original ID.
    }
    @Test fun originalKnownFactsAndProvenanceRemainChecksEvenWithoutAnyIdentity() {
        assertEquals(FailureCode.CHANGED, observedPathMismatch(entry.copy(metadata = metadata.copy(sizeBytes = Metadata.Reported(4))), source())!!.code)
        assertEquals(FailureCode.UNSUPPORTED, observedPathMismatch(entry.copy(metadata = metadata.copy(sizeBytes = unknown())), source())!!.code)
        val synthetic = source(entry.copy(metadata = metadata.copy(mode = Metadata.Synthetic(PosixMode(420), "provider presentation"))))
        assertEquals(FailureCode.CHANGED, observedPathMismatch(entry.copy(metadata = metadata.copy(mode = Metadata.Reported(PosixMode(420)))), synthetic)!!.code)
    }
    @Test fun onlyPostReadAccessTimeIsExcludedAndOriginalObservationStaysExact() {
        val before = source(entry.copy(metadata = metadata.copy(accessed = Metadata.Reported(Instant.EPOCH))))
        val after = entry.copy(metadata = before.expected.metadata.copy(accessed = Metadata.Reported(Instant.EPOCH.plusSeconds(1))))
        assertEquals(FailureCode.CHANGED, observedPathMismatch(after, before)!!.code)
        assertNull(observedPathMismatch(after, before, afterRead = true))
        assertEquals(Metadata.Reported(Instant.EPOCH), before.expected.metadata.accessed)
        assertEquals(FailureCode.CHANGED, observedPathMismatch(after.copy(metadata = after.metadata.copy(modified = Metadata.Reported(Instant.EPOCH.plusSeconds(2)))), before, true)!!.code)
    }
    @Test fun exactGrantAndRawNameCannotBeNormalizedIntoDifferentIoAuthority() {
        assertEquals(FailureCode.CHANGED, observedPathMismatch(entry.copy(location = Location.Document(location.documentUri, "content://example/tree/other")), source())!!.code)
        assertEquals(FailureCode.CHANGED, observedPathMismatch(entry.copy(rawName = "raw name"), source())!!.code)
    }
    @Test fun observedConsentAndDeletionListsAreCopiedWithoutEnablingMoveOrChangingStrongDefault() {
        val sources = mutableListOf(source()); val selected = mutableListOf(SourceObject(location, entry.evidence)); val scope = mutableListOf(selected.single())
        val original = OperationRequest.Delete(PermanentDeletionConsent(selected, Instant.EPOCH, scope), ObservedPathConsent(sources, null, Instant.EPOCH))
        val frozen = original.freezeObservedPath() as OperationRequest.Delete
        sources.clear(); selected.clear(); scope.clear()
        assertEquals(1, frozen.consent.sources.size); assertEquals(1, frozen.consent.recursiveScope!!.size); assertEquals(1, frozen.observedPath!!.sources.size)
        assertNull(OperationRequest.Move(listOf(SourceObject(location, entry.evidence)), location).observedPathConsent())
        assertNull(OperationRequest.Copy(listOf(SourceObject(location, entry.evidence)), location).observedPathConsent())
    }
    @Test fun acknowledgedOwnWriteAllowsContentResultsButNeverReplacesOriginalAdmissionFacts() {
        val before = source(entry.copy(metadata = metadata.copy(mode = Metadata.Reported(PosixMode(416))), evidence = entry.evidence.copy(objectToken = "original", revisionToken = "before")))
        val after = entry.copy(metadata = before.expected.metadata.copy(sizeBytes = Metadata.Reported(40), modified = Metadata.Reported(Instant.EPOCH.plusSeconds(1))),
            evidence = before.expected.evidence.copy(revisionToken = "after", sizeBytes = Metadata.Reported(40), modified = Metadata.Reported(Instant.EPOCH.plusSeconds(1))))
        assertEquals(FailureCode.CHANGED, observedPathMismatch(after, before)!!.code)
        assertNull(observedWriteResultMismatch(after, before))
        assertEquals(FailureCode.AMBIGUOUS_OUTCOME, observedWriteResultMismatch(after.copy(metadata = after.metadata.copy(mode = Metadata.Reported(PosixMode(420)))), before)!!.code)
        assertEquals("before", before.expected.evidence.revisionToken)
    }

}
