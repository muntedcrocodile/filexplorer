package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

/** Structural registry validation only; scripted facts never certify actual FD closure. */
class StrictOwnedIoRegistryTest {
    private fun <T> Outcome<T>.ok() = (this as Outcome.Success).value
    private val location = Location.Local(AbsolutePath("/controlled"))
    private val strictRequest = StrictReadRequest(SourceObject(location, ObjectEvidence("object", "revision")), 8)
    private val strictId = StrictReadId("00000000-0000-0000-0000-000000000001")
    private fun strict(state: StrictReadState) = StrictReadSnapshot(strictId, strictRequest, state,
        failure = if (state == StrictReadState.CLOSE_FAILED) Failure(FailureCode.IO, "Controlled close failure") else null)
    private val observedRequest = ObservedReadRequest(ObservedPathSource(location, PathObservation("controlled", ObjectEvidence(null, null), EntryMetadata())), Instant.EPOCH, 8)
    private fun observed() = ObservedReadSnapshot(ObservedReadId("00000000-0000-0000-0000-000000000002"), observedRequest, ObservedReadState.OPEN)
    private fun fact(slot: OwnedIoRegistry.Slot, snapshot: StrictReadSnapshot) = OwnedIoCustodyFact(slot.id, "test",
        slot.operation, null, null, null, null, location, snapshot.state.custodyPhase(), snapshot.failure, strictRead = snapshot)
    @Test fun strictAndObservedShareRead32AndTotal64WithoutAnotherAllowance() {
        val registry = OwnedIoRegistry("test")
        repeat(32) { n ->
            val slot = registry.reserve(OwnedIoOperation.READ).ok()
            if (n % 2 == 0) registry.attach(slot) { fact(slot, strict(StrictReadState.OPEN)) }
            else registry.attach(slot) { OwnedIoCustodyFact(slot.id, "test", OwnedIoOperation.READ, null, observed(), observedRequest.source, null,
                location, ObservedReadState.OPEN, null) }
        }
        assertTrue(registry.reserve(OwnedIoOperation.READ) is Outcome.Failed)
        repeat(16) { registry.reserve(OwnedIoOperation.WRITER_PREFLIGHT).ok() }
        repeat(16) { registry.reserve(OwnedIoOperation.OTHER).ok() }
        assertTrue(registry.reserve(OwnedIoOperation.OTHER) is Outcome.Failed)
        val all = registry.inspectOwnedIo(1000).ok(); assertEquals(64, all.entries.size)
        assertEquals(16, all.entries.count { it.strictRead != null }); assertEquals(16, all.entries.count { it.read != null })
        assertTrue(registry.inspectOwnedIo(2).ok().truncated)
    }
    @Test fun exactStrictSnapshotRetainedWithoutInventedObservedSourceOrReceipt() {
        val registry = OwnedIoRegistry("test"); val slot = registry.reserve(OwnedIoOperation.READ).ok()
        val snapshot = strict(StrictReadState.OPEN); registry.attach(slot) { fact(slot, snapshot) }
        val actual = registry.inspectOwnedIo().ok().entries.single()
        assertSame(snapshot, actual.strictRead); assertEquals(strictRequest, actual.strictRead!!.request)
        assertNull(actual.read); assertNull(actual.source); assertNull(actual.parent)
    }
    @Test fun inspectionAndCloseBothRejectMixedSemanticFactsWrongPhaseOrNonReadOperation() {
        for (variant in listOf("mixed", "source", "parent", "phase", "operation")) {
            val registry = OwnedIoRegistry("test")
            val slot = registry.reserve(if (variant == "operation") OwnedIoOperation.OTHER else OwnedIoOperation.READ).ok()
            var value = fact(slot, strict(StrictReadState.CLOSED))
            value = when (variant) {
                "mixed" -> value.copy(read = observed())
                "source" -> value.copy(source = observedRequest.source)
                "parent" -> value.copy(parent = ObservedPathDirectory(location, observedRequest.source.expected))
                "phase" -> value.copy(phase = ObservedReadState.OPEN)
                else -> value
            }
            registry.attach(slot) { value }
            assertEquals(FailureCode.IO, (registry.inspectOwnedIo() as Outcome.Failed).failure.code)
            try { registry.closed(slot); fail("Invalid strict facts released capacity: $variant") } catch (_: IllegalArgumentException) {}
            assertTrue(registry.inspectOwnedIo() is Outcome.Failed) // actual slot remains held
        }
    }
    @Test fun outerClosedCannotOverrideStrictCloseFailedAndValidClosedReleasesOnlyItsSlot() {
        val registry = OwnedIoRegistry("test"); val slot = registry.reserve(OwnedIoOperation.READ).ok()
        var value = fact(slot, strict(StrictReadState.CLOSE_FAILED)).copy(phase = ObservedReadState.CLOSED)
        registry.attach(slot) { value }
        assertTrue(registry.inspectOwnedIo() is Outcome.Failed)
        try { registry.closed(slot); fail("No-op outer CLOSED erased strict failure") } catch (_: IllegalArgumentException) {}
        value = fact(slot, strict(StrictReadState.CLOSE_FAILED))
        assertEquals(StrictReadState.CLOSE_FAILED, registry.inspectOwnedIo().ok().entries.single().strictRead!!.state)
        try { registry.closed(slot); fail("Failed strict holder released") } catch (_: IllegalStateException) {}
        value = fact(slot, strict(StrictReadState.CLOSED)) // scripted validator case, NOT a real failed-close retry acknowledgement
        registry.closed(slot); assertTrue(registry.inspectOwnedIo().ok().entries.isEmpty())
    }
    @Test fun strictOwnerCannotUseWriterOrOtherCapacityInsteadOfReadQuota() {
        for (kind in listOf(OwnedIoOperation.WRITER_PREFLIGHT, OwnedIoOperation.OTHER)) {
            val registry = OwnedIoRegistry("test"); val slot = registry.reserve(kind).ok()
            try {
                object : OwnedStrictReadOwner(strictRequest, "test", registry, slot) {
                    override suspend fun acquireStrict(): DirectoryEntry = error("No acquisition")
                    override suspend fun readStrictActual(buffer: ByteArray, length: Int): Int = error("No read")
                    override suspend fun inspectStrictAfter(): DirectoryEntry = error("No inspect")
                    override fun signalStrictAbort() = error("No actual owner constructed")
                }
                fail("Strict owner borrowed non-read quota")
            } catch (_: IllegalArgumentException) {}
            assertEquals(1, registry.inspectOwnedIo().ok().entries.size) // planned reservation never silently evicted
        }
    }
}
