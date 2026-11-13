package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.security.MessageDigest

/** Source-owner worker/input-close prerequisite is external and NOT modeled as a
 * caller boolean here. These tests exercise actual private byte/disposal behavior. */
class PrivateCleanupSealTest {
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error(failure.message) }
    private suspend fun fixture(action: suspend (PrivateContentProducer, PrivateIoGate) -> Unit) {
        val root = Files.createTempDirectory("private-cleanup-seal-")
        val gate = PrivateIoGate.open {}; val member = gate.enrollRoot(root) {}
        val lock = member.claimFile("owner.lock", PrivateIoFilePurpose.OWNER_LOCK) {}
        val actual = Any(); val context = gate.initializeEvidence {}
        val ns = PrivateContentNamespace.openArchive(member, member.bindStore(lock, actual), actual, context) {}
        val p = ns.createArchiveOutput("output", 100000, 100000) {}
        try { action(p, gate) } finally {
            // Exact fixture cleanup, never an upgrade of logical UNKNOWN custody.
            for (r in listOf(p.resource, lock.resource, member.resource)) {
                val error = NativePrivateIo.closeSlot0(r.token); assertTrue(error == 0 || error == 9)
            }
            val error = NativePrivateIo.closeGate0(gate.nativeId); assertTrue(error == 0 || error == 9)
            Files.deleteIfExists(root.resolve("output")); Files.deleteIfExists(root.resolve("owner.lock")); Files.delete(root)
        }
    }
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    @Test fun acknowledgedPartialHasCleanupOnlyReceiptNoBorrowAndActualDisposition() = runBlocking { fixture { p, gate ->
        val bytes = ByteArray(70000) { it.toByte() }
        for (offset in bytes.indices step 32768) p.write(bytes, offset, minOf(32768, bytes.size - offset))
        var reserved = 0L; val requests = ArrayList<Int>()
        val receipt = p.sealForDisposal { requested ->
            assertEquals(PrivateContentProducerState.SEALING, p.state())
            requests += requested; reserved = Math.addExact(reserved, requested.toLong())
        }.ok()
        assertEquals(70000L, receipt.sizeBytes); assertEquals(hash(bytes), receipt.sha256)
        assertEquals(70001L, reserved); assertEquals(listOf(32768, 32768, 4464, 1), requests.filter { it > 0 })
        assertEquals(PrivateContentProducerState.CLEANUP_SEALED, p.state())
        try { p.borrowReadAdmission(1); fail() } catch (_: IllegalStateException) {}
        try { p.openBorrowedSeekable(PrivateSeekBounds(1, 1, 0, System.nanoTime() + 1000000000)) {}; fail() } catch (_: IllegalStateException) {}
        try { p.seal(); fail() } catch (_: IllegalStateException) {}
        val rejected = PrivateIoResource(gate); gate.reserve(rejected)
        assertEquals(13, NativePrivateIo.contentBorrow0(rejected.token, p.resource.token)); rejected.closeNow().ok()
        p.dispose {}.ok(); assertEquals(PrivateContentProducerState.DISPOSED, p.state())
        gate.closeAndJoin().ok()
    } }
    @Test fun regularSealUsesSameReadbackAccountingHookWithoutChangingSourceEvidence() = runBlocking { fixture { p, gate ->
        p.write(byteArrayOf(1, 2, 3)); val charges = ArrayList<Int>()
        val sealed = p.seal { charges += it }
        assertEquals(listOf(3, 1), charges.filter { it > 0 }); assertEquals(3L, sealed.sizeBytes)
        assertEquals(hash(byteArrayOf(1, 2, 3)), sealed.sha256)
        assertNotNull(sealed.source.expected.objectToken); assertNotNull(sealed.source.expected.revisionToken)
        p.dispose {}.ok(); gate.closeAndJoin().ok()
    } }
    @Test fun eofProbeReservationFailureKeepsPartialUnknownAndCannotResetOrDispose() = runBlocking { fixture { p, _ ->
        p.write(byteArrayOf(1, 2, 3)); var reserved = 0
        assertTrue(p.sealForDisposal { request ->
            if (request > 3 - reserved) throw java.io.IOException("Original ledger exhausted before EOF probe")
            reserved += request
        } is Outcome.Failed)
        assertEquals(3, reserved); assertEquals(PrivateContentProducerState.UNKNOWN, p.state())
        assertTrue(p.sealForDisposal { fail("Unknown cleanup retried byte work") } is Outcome.Failed)
        assertTrue(p.dispose { fail("Unknown cleanup created disposer") } is Outcome.Failed)
    } }
    @Test fun cancelledOriginalLedgerCheckpointPreservesPrimaryAndEmptyPartialStillNeedsActualProbe() = runBlocking {
        fixture { p, _ ->
            p.write(byteArrayOf(1)); val cancel = java.util.concurrent.CancellationException("Original deadline/caller checkpoint")
            try { p.sealForDisposal { throw cancel }; fail() } catch (actual: java.util.concurrent.CancellationException) { assertSame(cancel, actual) }
            assertEquals(PrivateContentProducerState.UNKNOWN, p.state())
            assertTrue(p.dispose {} is Outcome.Failed)
        }
        fixture { p, gate ->
            val requests = ArrayList<Int>(); val receipt = p.sealForDisposal { requests += it }.ok()
            assertEquals(0L, receipt.sizeBytes); assertEquals(hash(byteArrayOf()), receipt.sha256)
            assertEquals(listOf(1), requests.filter { it > 0 })
            p.dispose {}.ok(); gate.closeAndJoin().ok()
        }
    }
}
