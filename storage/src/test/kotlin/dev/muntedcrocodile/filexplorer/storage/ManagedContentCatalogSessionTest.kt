package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

/** Actual native bytes/role/session/reader proof. Opaque fixture objects model PRIVATE
 * postcommit callers; this is NOT evidence of production v9 commit ordering or graph. */
class ManagedContentCatalogSessionTest {
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error(failure.message) }
    private suspend fun fixture(action: suspend (ManagedContentCatalogSession, Any, PrivateIoMember, PrivateIoGate) -> Unit) {
        val root = Files.createTempDirectory("managed-native-"); var opening: PrivateIoGateOpening? = null
        try {
            val gate = PrivateIoGate.open { opening = it }; val member = gate.enrollRoot(root) {}
            val owner = member.claimFile("owner.lock", PrivateIoFilePurpose.OWNER_LOCK) {}
            val actualJournal = Any(); val actualCatalog = Any(); val context = gate.initializeEvidence {}
            val session = ManagedContentCatalogSession.open(member, member.bindStore(owner, actualJournal), actualJournal, actualCatalog, context) {}
            action(session, actualCatalog, member, gate)
            gate.closeAndJoin().ok()
        } finally { opening?.closeAndJoin(); Files.deleteIfExists(root.resolve("input")); Files.deleteIfExists(root.resolve("owner.lock")); Files.delete(root) }
    }
    @Test fun originalJobMayPrehashThenCopyUsingDistinctDurableIntentPermits() = runBlocking { fixture { session, catalog, member, _ ->
        val productionTicket = Any()
        val producer = session.beginProducing(catalog, productionTicket, "input", 100) {}
        val content = "actual-managed-界".toByteArray(); assertEquals(content.size, producer.write(content))
        val sealed = producer.seal()
        val entry = producer.inspectSealedEntry().ok()
        assertEquals(sealed.source.location, entry.location); assertEquals("input", entry.rawName)
        assertEquals(sealed.source.expected, entry.evidence); assertEquals(EntryType.REGULAR_FILE, entry.metadata.type.valueOrNull())
        assertSame(sealed, producer.inspectSealed().ok())
        val claim = Any(); val cap = sealed.sizeBytes + 1
        val consumer = session.claimSingleConsumer(catalog, claim, producer, cap * 2) {}
        val registry = OwnedIoRegistry("android-local-v1")
        for (phase in listOf("prehash", "copy")) {
            val permit = consumer.readIntent(catalog, claim, Any(), cap)
            var reader: OwnedStrictRead? = null
            session.openRead(StrictReadRequest(sealed.source, cap), permit, registry, registry.reserve(OwnedIoOperation.READ).ok()) { reader = it }.ok()
            val buffer = ByteArray(100); val n = reader!!.read(buffer)
            assertArrayEquals(phase, content, buffer.copyOf(n)); assertEquals(-1, reader!!.read(buffer))
            assertTrue(reader!!.finish().ok().eofObserved); consumer.settleRead(reader!!).ok()
            assertTrue(session.openRead(StrictReadRequest(sealed.source, cap), permit, registry, registry.reserve(OwnedIoOperation.READ).ok()) {} is Outcome.Failed)
        }
        try { consumer.readIntent(catalog, claim, Any(), 1); fail() } catch (_: StorageFailure) {}
        try { session.claimSingleConsumer(catalog, Any(), producer, cap) {}; fail() } catch (_: IllegalArgumentException) {}
        var failed: PrivateIoFileOpening? = null
        try { member.claimFile("input", PrivateIoFilePurpose.SNAPSHOT_READ) { failed = it }; fail() }
        catch (denied: StorageFailure) { assertEquals(FailureCode.DENIED, denied.failure.code) }
        failed!!.close().ok()
        consumer.freezeAndJoin().ok(); producer.freezeAndJoin().ok()
    } }
    @Test fun archiveAndFakeInterfaceCannotConsumeManagedAndFreezeJoinsActualReaders() = runBlocking { fixture { session, catalog, _, gate ->
        val producer = session.beginProducing(catalog, Any(), "input", 100) {}
        producer.write(byteArrayOf(1, 2, 3)); val sealed = producer.seal()
        val registry = OwnedIoRegistry("android-local-v1")
        val rejected = PrivateIoResource(gate); gate.reserve(rejected)
        assertEquals(13, NativePrivateIo.contentBorrow0(rejected.token, producer.resource.token)); rejected.closeNow().ok()
        val request = StrictReadRequest(sealed.source, 4)
        assertTrue(session.openRead(request, object : PrivateReadAdmission {}, registry, registry.reserve(OwnedIoOperation.READ).ok()) {} is Outcome.Failed)
        val claim = Any(); val consumer = session.claimSingleConsumer(catalog, claim, producer, 20) {}
        try { consumer.readIntent(catalog, Any(), Any(), 4); fail() } catch (_: IllegalArgumentException) {}
        val permit = consumer.readIntent(catalog, claim, Any(), 4)
        var reader: OwnedStrictRead? = null
        session.openRead(request, permit, registry, registry.reserve(OwnedIoOperation.READ).ok()) { reader = it }.ok()
        assertEquals(1, reader!!.read(ByteArray(1)))
        consumer.freezeAndJoin().ok(); assertEquals(StrictReadState.CLOSED, reader!!.snapshot().state)
        try { consumer.readIntent(catalog, claim, Any(), 4); fail() } catch (_: IllegalArgumentException) {}
        producer.freezeAndJoin().ok(); assertTrue(registry.inspectOwnedIo().ok().entries.isEmpty())
    } }
}
