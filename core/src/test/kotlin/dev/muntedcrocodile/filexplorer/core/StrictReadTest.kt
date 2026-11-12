package dev.muntedcrocodile.filexplorer.core

import java.time.Instant
import kotlin.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class StrictReadTest {
    private val id = StrictReadId("00000000-0000-0000-0000-000000000001")
    private val other = StrictReadId("00000000-0000-0000-0000-000000000002")
    private val location = Location.Remote(RemoteEndpoint(EndpointId("account:revision"), RemoteProtocol.SMB3,
        "approved", 24445, "exact-share"), AbsolutePath("/raw %2F/雪"))
    private val evidence = ObjectEvidence("actual-object", "actual-revision", Metadata.Reported(4), Metadata.Reported(Instant.EPOCH))
    private fun request(cap: Long = 4) = StrictReadRequest(SourceObject(location, evidence), cap)
    private fun entry(e: ObjectEvidence = evidence) = DirectoryEntry(location, "雪", EntryMetadata(type = Metadata.Reported(EntryType.REGULAR_FILE)), e)
    private fun rejects(action: () -> Unit) { try { action(); fail("Invalid strict facts accepted") } catch (_: IllegalArgumentException) {} }
    private fun <T> immediate(block: suspend () -> T): T {
        var answer: Result<T>? = null
        block.startCoroutine(object : Continuation<T> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<T>) { answer = result }
        })
        return requireNotNull(answer) { "Default strict port unexpectedly suspended" }.getOrThrow()
    }
    private fun unreachable(): Nothing = error("Legacy/observed/backend IO reached")

    @Test fun defaultFacadeRefusesWithoutIoCallbackOrLegacyObservedConversion() {
        val files = object : FileWorkspace {
            override suspend fun inspect(location: Location): Outcome<DirectoryEntry> = unreachable()
            override suspend fun capabilities(location: Location): Outcome<LocationCapabilities> = unreachable()
            override suspend fun parent(location: Location): Outcome<ParentNavigation> = unreachable()
            override suspend fun list(location: Location, emit: suspend (ListingEvent) -> Unit): Outcome<Unit> = unreachable()
            override suspend fun openRead(location: Location, expected: ObjectEvidence?, offsetBytes: Long): Outcome<ContentReader> = unreachable()
            override suspend fun openReadObserved(request: ObservedReadRequest, retain: (OwnedObservedRead) -> Unit): Outcome<Unit> = unreachable()
            override suspend fun submit(request: OperationRequest): Outcome<JobId> = unreachable()
            override suspend fun observeJob(id: JobId, emit: suspend (JobSnapshot) -> Unit): Outcome<Unit> = unreachable()
            override suspend fun jobs(): Outcome<List<JobSnapshot>> = unreachable()
            override suspend fun controlJob(id: JobId, control: JobControl): Outcome<Unit> = unreachable()
        }
        for (chosen in listOf(request(0), request(4), request(4).copy(offsetBytes = 1))) {
            var captured = false
            val result = immediate { files.openReadStrict(chosen) { captured = true } }
            assertEquals(FailureCode.UNSUPPORTED, (result as Outcome.Failed).failure.code); assertFalse(captured)
        }
    }
    @Test fun requestOwnsFullOriginalContextAndRequiresBothBoundedTokens() {
        val chosen = request().copy(source = SourceObject(location, evidence.copy(sizeBytes = Metadata.Synthetic(4, "reported estimate"))))
        val frozen = chosen.owned()
        assertEquals(chosen, frozen); assertNotSame(chosen.source, frozen.source)
        assertEquals(evidence.objectToken, frozen.source.expected.objectToken)
        assertEquals(evidence.revisionToken, frozen.source.expected.revisionToken)
        assertEquals(chosen.source.expected.sizeBytes, frozen.source.expected.sizeBytes)
        assertEquals(evidence.modified, frozen.source.expected.modified)
        assertEquals("/raw %2F/雪", (frozen.source.location as Location.Remote).path.value)
        assertFalse(frozen.toString().contains("approved")); assertFalse(frozen.toString().contains("actual-object"))
        for (bad in listOf(evidence.copy(objectToken = null), evidence.copy(revisionToken = null), evidence.copy(objectToken = " "), evidence.copy(revisionToken = "x".repeat(16385))))
            rejects { StrictReadRequest(SourceObject(location, bad), 4) }
        rejects { request(-1) }; rejects { request().copy(offsetBytes = -1) }
        rejects { request().copy(source = SourceObject(location, evidence.copy(sizeBytes = Metadata.Synthetic(4, "x".repeat(16385))))) }
    }
    @Test fun structuralLocationBoundsApplyBeforeAnyDispatch() {
        val oversized = Location.Local(AbsolutePath("/" + "x".repeat(16384)))
        rejects { request().copy(source = SourceObject(oversized, evidence)) }
        var deep: Location = location
        repeat(16) { deep = Location.Archive(deep, "member") }
        rejects { StrictReadRequest(SourceObject(deep, evidence), 4) }
    }
    @Test fun emptyEofRequiresActualCallWithinPositiveCapAndExactCapCanRemainPartial() {
        rejects { StrictReadReceipt(id, request(1), null, null, 0, 0, true, emptyList()) }
        rejects { StrictReadReceipt(id, request(0), null, null, 0, 1, true, emptyList()) }
        val eof = StrictReadReceipt(id, request(1), entry(), entry(), 0, 1, true, emptyList())
        assertTrue(eof.eofObserved); assertEquals(1L, eof.readCalls)
        val partial = StrictReadReceipt(id, request(), entry(), entry(), 4, 1, false, emptyList())
        assertFalse(partial.eofObserved)
        rejects { StrictReadReceipt(id, request(), null, null, 5, 1, false, emptyList()) }
        rejects { StrictReadReceipt(id, request(), null, null, 1, 0, false, emptyList()) }
        rejects { StrictReadReceipt(id, request(), null, null, 0, -1, false, emptyList()) }
    }
    @Test fun claimedChecksRequireOriginalEvidenceWithoutRefreshingDroppedOrChangedFacts() {
        val checks = listOf(StrictReadCheck.ORIGINAL_EVIDENCE_BEFORE_READ, StrictReadCheck.ORIGINAL_EVIDENCE_AFTER_READ)
        for (changed in listOf(evidence.copy(objectToken = "other"), evidence.copy(revisionToken = null),
            evidence.copy(revisionToken = "later"), evidence.copy(sizeBytes = Metadata.Unknown(UnknownReason.UNSUPPORTED)),
            evidence.copy(modified = Metadata.Reported(Instant.ofEpochSecond(1)))))
            rejects { StrictReadReceipt(id, request(), entry(), entry(changed), 4, 2, true, checks) }
        rejects { StrictReadReceipt(id, request(), null, entry(), 4, 2, true, checks) }
        val original = request(); val receipt = StrictReadReceipt(id, original, entry(), entry(), 4, 2, true, checks)
        assertEquals(original, receipt.request)
        // An actual changed observation can be retained diagnostically without claiming a check.
        val diagnostic = StrictReadReceipt(id, original, entry(), entry(evidence.copy(revisionToken = null)), 4, 1, false, emptyList())
        assertNull(diagnostic.after!!.evidence.revisionToken); assertTrue(diagnostic.checks.isEmpty())
    }
    @Test fun receiptOwnsHostileCheckListWithoutTrustingSizeOrIndexing() {
        val checks = mutableListOf(StrictReadCheck.ORIGINAL_EVIDENCE_BEFORE_READ)
        val receipt = StrictReadReceipt(id, request(), entry(), null, 0, 0, false, checks)
        checks.clear(); assertEquals(listOf(StrictReadCheck.ORIGINAL_EVIDENCE_BEFORE_READ), receipt.checks)
        try { (receipt.checks as MutableList).clear(); fail("Receipt checks mutable") } catch (_: UnsupportedOperationException) {}
        var consumed = 0
        val hostile = object : AbstractList<StrictReadCheck>() {
            override val size: Int get() = error("Untrusted size")
            override fun get(index: Int): StrictReadCheck = error("Untrusted indexing")
            override fun iterator() = object : Iterator<StrictReadCheck> {
                override fun hasNext() = true
                override fun next() = StrictReadCheck.entries[consumed++ % StrictReadCheck.entries.size]
            }
        }
        rejects { StrictReadReceipt(id, request(), null, null, 0, 0, false, hostile) }
        assertEquals(StrictReadCheck.entries.size, consumed)
        rejects { StrictReadReceipt(id, request(), null, null, 0, 0, false, listOf(StrictReadCheck.ACTUAL_FILE_ON_OWNED_READER, StrictReadCheck.ACTUAL_FILE_ON_OWNED_READER)) }
    }
    @Test fun snapshotsCorrelateSameIdRequestCountersAndEofAndRequireCloseFailureFacts() {
        val r = StrictReadReceipt(id, request(), entry(), entry(), 4, 2, true, emptyList())
        rejects { StrictReadSnapshot(other, request(), StrictReadState.FINISHED, 4, 2, true, r) }
        rejects { StrictReadSnapshot(id, request(8), StrictReadState.FINISHED, 4, 2, true, r) }
        rejects { StrictReadSnapshot(id, request(), StrictReadState.FINISHED, 4, 3, true, r) }
        rejects { StrictReadSnapshot(id, request(), StrictReadState.FINISHED, 4, 2, false, r) }
        rejects { StrictReadSnapshot(id, request(), StrictReadState.OPENING, 1, 1) }
        rejects { StrictReadSnapshot(id, request(), StrictReadState.FINISHED) }
        rejects { StrictReadSnapshot(id, request(), StrictReadState.CLOSE_FAILED) }
        val s = StrictReadSnapshot(id, request(), StrictReadState.CLOSE_FAILED, 4, 2, true, r, Failure(FailureCode.IO, "Actual close unconfirmed"))
        assertEquals(r, s.receipt); assertEquals(FailureCode.IO, s.failure!!.code)
        val closed = StrictReadSnapshot(id, request(), StrictReadState.CLOSED, 4, 2, true, r)
        assertEquals(r, closed.receipt) // Structural consistency is NOT a genuine issuer closure/settlement proof.
    }
    @Test fun actualObservationAndFailureFieldsAreBoundedWithoutDroppingDiagnosticFacts() {
        val tooLarge = entry().copy(metadata = EntryMetadata(type = Metadata.Synthetic(EntryType.REGULAR_FILE, "x".repeat(16385))))
        rejects { StrictReadReceipt(id, request(), tooLarge, null, 0, 0, false, emptyList()) }
        rejects { StrictReadSnapshot(id, request(), StrictReadState.CLOSE_FAILED, failure = Failure(FailureCode.IO, "x".repeat(16385))) }
        val wrongPlace = entry().copy(location = Location.Local(AbsolutePath("/different")))
        rejects { StrictReadReceipt(id, request(), wrongPlace, null, 0, 0, false, emptyList()) }
        val diagnostic = entry(evidence.copy(revisionToken = "changed"))
        val receipt = StrictReadReceipt(id, request(), entry(), diagnostic, 4, 1, false, emptyList())
        assertEquals(diagnostic, receipt.after)
        assertEquals("actual-revision", receipt.request.source.expected.revisionToken)
        assertFalse(receipt.toString().contains("actual-revision"))
    }
}
