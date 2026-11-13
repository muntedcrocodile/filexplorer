package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.security.MessageDigest

class PrivateContentNamespaceTest {
    @Test fun actualProducerCreatesSealsAndCannotEscapeThroughControlNamesOrAliases() = runBlocking {
        val root = Files.createTempDirectory("private-content-")
        var opening: PrivateIoGateOpening? = null
        try {
            val gate = PrivateIoGate.open { opening = it }
            val member = gate.enrollRoot(root) {}
            val owner = member.claimFile("owner.lock", PrivateIoFilePurpose.OWNER_LOCK) {}
            val actualOwner = Any(); val binding = member.bindStore(owner, actualOwner)
            val context = gate.initializeEvidence {}
            val namespace = PrivateContentNamespace.openArchive(member, binding, actualOwner, context) {}
            var captured: PrivateContentProducer? = null
            val producer = namespace.createArchiveOutput("output", 100) { captured = it }
            assertSame(producer, captured)
            val content = "real-界-archive".toByteArray()
            assertEquals(content.size, producer.write(content))
            val seal = producer.seal()
            assertEquals(PrivateContentProducerState.SEALED, producer.state())
            assertEquals(content.size.toLong(), seal.sizeBytes)
            assertEquals(MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }, seal.sha256)
            assertEquals(root.resolve("output").toString(), (seal.source.location as Location.Local).navigationPath.value)
            assertNotNull(seal.source.expected.objectToken); assertNotNull(seal.source.expected.revisionToken)
            try { producer.write(byteArrayOf(1)); fail() } catch (_: IllegalStateException) {}
            Files.createLink(root.resolve("alias"), root.resolve("output"))
            for (name in listOf("output", "alias")) {
                var failed: PrivateIoFileOpening? = null
                try { member.claimFile(name, PrivateIoFilePurpose.SNAPSHOT_READ) { failed = it }; fail() }
                catch (expected: StorageFailure) { assertEquals(FailureCode.DENIED, expected.failure.code) }
                assertTrue(failed!!.close() is Outcome.Success)
            }
            assertTrue(gate.closeAndJoin() is Outcome.Success)
        } finally {
            opening?.closeAndJoin(); Files.deleteIfExists(root.resolve("alias")); Files.deleteIfExists(root.resolve("output")); Files.deleteIfExists(root.resolve("owner.lock")); Files.delete(root)
        }
    }
    @Test fun cancelledProducerRegistrationPrecedesCreateAndDoesNotAdoptExistingBytes() = runBlocking {
        val root = Files.createTempDirectory("private-content-cancel-")
        var opening: PrivateIoGateOpening? = null
        try {
            val gate = PrivateIoGate.open { opening = it }; val member = gate.enrollRoot(root) {}
            val owner = member.claimFile("owner.lock", PrivateIoFilePurpose.OWNER_LOCK) {}
            val actualOwner = Any(); val context = gate.initializeEvidence {}
            val namespace = PrivateContentNamespace.openArchive(member, member.bindStore(owner, actualOwner), actualOwner, context) {}
            val cancel = java.util.concurrent.CancellationException("controlled producer callback")
            try { namespace.createArchiveOutput("not-created", 10) { throw cancel }; fail() }
            catch (primary: java.util.concurrent.CancellationException) { assertSame(cancel, primary) }
            assertFalse(Files.exists(root.resolve("not-created")))
            Files.write(root.resolve("preexisting"), byteArrayOf(7))
            try { namespace.createArchiveOutput("preexisting", 10) {}; fail() }
            catch (expected: StorageFailure) { assertEquals(FailureCode.CONFLICT, expected.failure.code) }
            assertArrayEquals(byteArrayOf(7), Files.readAllBytes(root.resolve("preexisting")))
            assertTrue(gate.closeAndJoin() is Outcome.Success)
        } finally { opening?.closeAndJoin(); Files.deleteIfExists(root.resolve("owner.lock")); Files.deleteIfExists(root.resolve("preexisting")); Files.delete(root) }
    }
}
