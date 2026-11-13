package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class PrivateOnlyLocalBackendTest {
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error(failure.message) }
    @Test fun genuineLocalPrivateFacadeReadsManagedInputWhileGenericIoStaysPureRefusal() = runBlocking {
        val root = Files.createTempDirectory("actual-local-private-"); var opening: PrivateIoGateOpening? = null
        try {
            val gate = PrivateIoGate.open { opening = it }; val member = gate.enrollRoot(root) {}
            val owner = member.claimFile("owner.lock", PrivateIoFilePurpose.OWNER_LOCK) {}
            val journal = Any(); val catalog = Any(); val context = gate.initializeEvidence {}
            val session = ManagedContentCatalogSession.open(member, member.bindStore(owner, journal), journal, catalog, context) {}
            val routes = LocalPrivateReadRouter.create(gate, context); routes.register(session)
            val backend = LocalStorageBackend.configuredPrivateOnly(gate, context, routes)
            assertTrue(backend.supportsPrivateOwnedStrictRead()); assertFalse(backend.supportsOwnedStrictRead()); assertTrue(backend.observedPathCapabilities().isEmpty())
            val files = BackendFileWorkspace(BackendRegistry(listOf(backend)))
            val producer = session.beginProducing(catalog, Any(), "input", 100) {}
            producer.write(byteArrayOf(4, 5, 6)); val sealed = producer.seal()
            assertSame(sealed, producer.inspectSealed().ok())
            val before = gate.snapshot().ownedResources
            assertTrue(files.inspect(sealed.source.location) is Outcome.Failed)
            assertTrue(files.openRead(sealed.source.location, sealed.source.expected) is Outcome.Failed)
            assertTrue(files.capabilities(sealed.source.location) is Outcome.Failed)
            assertTrue(files.parent(sealed.source.location) is Outcome.Failed)
            assertTrue(files.list(sealed.source.location) { fail("No generic listing callback") } is Outcome.Failed)
            assertTrue(backend.delete(sealed.source, MutationGuarantee.CHECKED) is Outcome.Failed)
            assertEquals(before, gate.snapshot().ownedResources)
            val ticket = Any(); val consumer = session.claimSingleConsumer(catalog, ticket, producer, 10) {}
            val permit = consumer.readIntent(catalog, ticket, Any(), 4)
            var reader: OwnedStrictRead? = null
            files.openReadPrivateStrict(StrictReadRequest(sealed.source, 4), permit) { reader = it }.ok()
            val bytes = ByteArray(4); assertEquals(3, reader!!.read(bytes)); assertEquals(-1, reader!!.read(bytes))
            assertArrayEquals(byteArrayOf(4, 5, 6), bytes.copyOf(3)); assertTrue(reader!!.finish().ok().eofObserved)
            consumer.settleRead(reader!!).ok(); consumer.freezeAndJoin().ok(); producer.freezeAndJoin().ok()
            assertTrue(files.openReadPrivateStrict(StrictReadRequest(sealed.source, 4), object : PrivateReadAdmission {}) {} is Outcome.Failed)
            gate.closeAndJoin().ok()
        } finally { opening?.closeAndJoin(); Files.deleteIfExists(root.resolve("input")); Files.deleteIfExists(root.resolve("owner.lock")); Files.delete(root) }
    }
    @Test fun actualBoundedEnumerationPreservesNamesAndOverflowNeverPublishesPartial() = runBlocking {
        val root = Files.createTempDirectory("native-member-list-"); var opening: PrivateIoGateOpening? = null
        try {
            Files.write(root.resolve("draft-A.bin"), byteArrayOf(1)); Files.write(root.resolve(".界"), byteArrayOf(2))
            val gate = PrivateIoGate.open { opening = it }; val member = gate.enrollRoot(root) {}
            var cursor: PrivateIoDirectoryOpening? = null
            assertEquals(setOf("draft-A.bin", ".界"), member.listNames(10) { cursor = it }.toSet())
            assertNotNull(cursor); cursor!!.close().ok(); assertEquals(1, gate.snapshot().ownedResources)
            repeat(100) {
                try { member.listNames(1) {}; fail("Overflow cannot publish a partial list") } catch (_: StorageFailure) {}
                assertEquals(1, gate.snapshot().ownedResources)
            }
            gate.closeAndJoin().ok()
        } finally { opening?.closeAndJoin(); Files.delete(root.resolve("draft-A.bin")); Files.delete(root.resolve(".界")); Files.delete(root) }
    }
}
