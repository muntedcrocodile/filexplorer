package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

/** Actual native issuer behind a controlled host-only facade route. No App graph seal. */
class PrivateBorrowedReadTest {
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error(failure.message) }
    private suspend fun fixture(action: suspend (PrivateContentProducer, PrivateContentSeal, FileWorkspace, OwnedIoRegistry, PrivateIoGate) -> Unit) {
        val root = Files.createTempDirectory("private-borrow-"); var opening: PrivateIoGateOpening? = null
        try {
            val gate = PrivateIoGate.open { opening = it }; val member = gate.enrollRoot(root) {}
            val owner = member.claimFile("owner.lock", PrivateIoFilePurpose.OWNER_LOCK) {}
            val actual = Any(); val context = gate.initializeEvidence {}
            val namespace = PrivateContentNamespace.openArchive(member, member.bindStore(owner, actual), actual, context) {}
            val producer = namespace.createArchiveOutput("output", 100, 100) {}
            producer.write("real-界-output".toByteArray()); val seal = producer.seal()
            val registry = OwnedIoRegistry("android-local-v1")
            val backend = object : StorageBackend by LocalStorageBackend() {
                override fun supportsPrivateOwnedStrictRead() = true // Controlled fixture route ONLY.
                override suspend fun openReadPrivateOwnedStrict(request: StrictReadRequest, admission: PrivateReadAdmission, retain: (OwnedStrictRead) -> Unit): Outcome<Unit> {
                    val slot = registry.reserve(OwnedIoOperation.READ).ok()
                    return namespace.openBorrowedStrict(request, admission, registry, slot, retain)
                }
            }
            val files = BackendFileWorkspace(BackendRegistry(listOf(backend)))
            action(producer, seal, files, registry, gate)
            producer.freezeAndJoin().ok(); gate.closeAndJoin().ok()
        } finally { opening?.closeAndJoin(); Files.deleteIfExists(root.resolve("output")); Files.deleteIfExists(root.resolve("owner.lock")); Files.delete(root) }
    }
    @Test fun actualFacadePrivateReadFinishesAndCopiedInterfaceCannotGrantAdmission() = runBlocking { fixture { producer, seal, files, registry, gate ->
        val request = StrictReadRequest(seal.source, seal.sizeBytes + 1)
        val permit = producer.borrowReadAdmission(request.maxObservedBytes)
        var reader: OwnedStrictRead? = null
        files.openReadPrivateStrict(request, permit) { reader = it }.ok()
        val bytes = ByteArray(100); val n = reader!!.read(bytes)
        assertEquals("real-界-output", String(bytes, 0, n, Charsets.UTF_8)); assertEquals(-1, reader!!.read(bytes))
        val receipt = reader!!.finish().ok(); assertEquals(request, receipt.request); assertTrue(receipt.eofObserved)
        reader!!.closeAndJoin().ok(); assertTrue(registry.inspectOwnedIo().ok().entries.isEmpty())
        assertTrue(files.openReadPrivateStrict(request, permit) {} is Outcome.Failed) // Same permit cannot replay.
        val before = gate.snapshot().ownedResources
        var rejected: OwnedStrictRead? = null
        assertTrue(files.openReadPrivateStrict(request, object : PrivateReadAdmission {}) { rejected = it } is Outcome.Failed)
        assertNotNull(rejected); assertEquals(StrictReadState.CLOSED, rejected!!.snapshot().state)
        assertEquals(before, gate.snapshot().ownedResources)
        assertTrue(files.openReadStrict(request) {} is Outcome.Failed) // No generic private fallback.
    } }
    @Test fun copiedLocationAndCancelledDeliveryCannotAcquireOrReusePermit() = runBlocking { fixture { producer, seal, files, registry, gate ->
        val request = StrictReadRequest(seal.source, seal.sizeBytes + 1)
        val wrong = request.copy(source = seal.source.copy(location = Location.Local(AbsolutePath("/wrong/copied/private-output"))))
        val before = gate.snapshot().ownedResources
        var holder: OwnedStrictRead? = null
        assertTrue(files.openReadPrivateStrict(wrong, producer.borrowReadAdmission(request.maxObservedBytes)) { holder = it } is Outcome.Failed)
        assertNotNull(holder); assertEquals(0L, holder!!.snapshot().readCalls); assertEquals(before, gate.snapshot().ownedResources)
        val permit = producer.borrowReadAdmission(request.maxObservedBytes)
        val cancel = java.util.concurrent.CancellationException("controlled retain cancellation")
        try { files.openReadPrivateStrict(request, permit) { holder = it; throw cancel }; fail() }
        catch (actual: java.util.concurrent.CancellationException) {
            var cause: Throwable? = actual; var retained = false
            repeat(16) { if (cause === cancel) retained = true; cause = cause?.cause?.takeUnless { it === cause } }
            assertTrue("Coroutine stack recovery must preserve original cancellation cause", retained)
        }
        assertEquals(StrictReadState.CLOSED, holder!!.snapshot().state)
        assertTrue(registry.inspectOwnedIo().ok().entries.isEmpty()); assertEquals(before, gate.snapshot().ownedResources)
        assertTrue(files.openReadPrivateStrict(request, permit) {} is Outcome.Failed)
    } }
    @Test fun freezeJoinsExactActualReaderAndRevokesUnusedPermitWithoutDeletingOutput() = runBlocking { fixture { producer, seal, files, registry, _ ->
        val request = StrictReadRequest(seal.source, seal.sizeBytes + 1)
        val unused = producer.borrowReadAdmission(request.maxObservedBytes)
        val live = producer.borrowReadAdmission(request.maxObservedBytes)
        var reader: OwnedStrictRead? = null
        files.openReadPrivateStrict(request, live) { reader = it }.ok()
        assertEquals(1, reader!!.read(ByteArray(1)))
        producer.freezeAndJoin().ok()
        assertEquals(StrictReadState.CLOSED, reader!!.snapshot().state)
        assertTrue(registry.inspectOwnedIo().ok().entries.isEmpty())
        assertTrue(files.openReadPrivateStrict(request, unused) {} is Outcome.Failed)
        assertTrue(Files.exists(java.nio.file.Path.of((seal.source.location as Location.Local).navigationPath.value)))
        try { producer.borrowReadAdmission(1); fail() } catch (_: IllegalStateException) {}
    } }
    @Test fun closedSnapshotDoesNotPruneButTypedSameIssuerSettlementReclaimsHealthyCapacity() = runBlocking { fixture { producer, seal, files, _, _ ->
        val readers = ArrayList<OwnedStrictRead>()
        repeat(32) {
            var actual: OwnedStrictRead? = null
            files.openReadPrivateStrict(StrictReadRequest(seal.source, 1), producer.borrowReadAdmission(1)) { actual = it }.ok()
            actual!!.closeAndJoin().ok()
            readers += actual!!
        }
        try { producer.borrowReadAdmission(1); fail("CLOSED facts cannot prune actual custody") } catch (_: IllegalArgumentException) { }
        readers.forEach { producer.settleBorrowedRead(it).ok() }
        repeat(32) {
            var actual: OwnedStrictRead? = null
            files.openReadPrivateStrict(StrictReadRequest(seal.source, 1), producer.borrowReadAdmission(1)) { actual = it }.ok()
            producer.settleBorrowedRead(actual!!).ok()
        }
        assertTrue(producer.settleBorrowedRead(readers.first()) is Outcome.Failed)
    } }
    @Test fun revokedUnusedAdmissionsCannotEscapeAndReclaimCapacityWithoutRefund() = runBlocking { fixture { producer, seal, files, _, gate ->
        var escaped: PrivateReadAdmission? = null
        repeat(100) {
            val permit=producer.borrowReadAdmission(1);if(escaped==null)escaped=permit
            producer.settleBorrowedAdmission(permit).ok()
            assertTrue(producer.settleBorrowedAdmission(permit) is Outcome.Failed)
        }
        val before=gate.snapshot().ownedResources
        assertTrue(files.openReadPrivateStrict(StrictReadRequest(seal.source,1),escaped!!){} is Outcome.Failed)
        assertEquals(before,gate.snapshot().ownedResources)
        assertEquals(PrivateContentProducerState.SEALED,producer.state())
        try{producer.borrowReadAdmission(1);fail("Revocation refunded original allowance")}catch(_:IllegalArgumentException){}
    } }
    @Test fun admissionSettlementJoinsSameActualReaderWithoutFreezingOtherGrants() = runBlocking { fixture { producer, seal, files, registry, _ ->
        assertTrue(producer.settleBorrowedAdmission(object:PrivateReadAdmission{}) is Outcome.Failed)
        val permit=producer.borrowReadAdmission(1);lateinit var reader:OwnedStrictRead
        files.openReadPrivateStrict(StrictReadRequest(seal.source,1),permit){reader=it}.ok()
        assertEquals(1,reader.read(ByteArray(1)))
        producer.settleBorrowedAdmission(permit).ok()
        assertEquals(StrictReadState.CLOSED,reader.snapshot().state)
        assertTrue(registry.inspectOwnedIo().ok().entries.isEmpty())
        assertEquals(PrivateContentProducerState.SEALED,producer.state())
        val next=producer.borrowReadAdmission(1)
        files.openReadPrivateStrict(StrictReadRequest(seal.source,1),next){reader=it}.ok()
        assertEquals(1,reader.read(ByteArray(1)));producer.settleBorrowedAdmission(next).ok()
    } }
}
