package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

/** Actual Linux JNI/files. Not Android execution, graph seal or disposal proof. */
class PrivateIoGateTest {
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error(failure.message) }
    @Test fun actualOwnedFilesReopenAndNoDuplicateOwnerAliasDescriptor() = runBlocking {
        val root = Files.createTempDirectory("private-gate-")
        var opening: PrivateIoGateOpening? = null
        try {
            val gate = PrivateIoGate.open { opening = it }
            assertEquals(PrivateIoGatePhase.DENY_ALL, gate.snapshot().phase)
            val member = gate.enrollRoot(root) {}
            val store = member.child("jobs", true) {}
            val owner = store.claimFile("owner.lock", PrivateIoFilePurpose.OWNER_LOCK) {}
            val actualStore = Any()
            val binding = store.bindStore(owner, actualStore)
            gate.validateStoreBinding(binding, actualStore)
            try { gate.validateStoreBinding(binding, Any()); fail() } catch (_: IllegalArgumentException) {}
            val content = "actual-界-file".toByteArray()
            val output = store.claimFile("record", PrivateIoFilePurpose.TEMP_NEW) {}
            assertEquals(content.size, output.write(0, content)); output.force(); output.close()
            val read = store.claimFile("record", PrivateIoFilePurpose.SNAPSHOT_READ) {}
            val buffer = ByteArray(100)
            assertEquals(content.size, read.read(0, buffer)); assertArrayEquals(content, buffer.copyOf(content.size))
            assertEquals(-1, read.read(content.size.toLong(), buffer)); read.close()
            Files.createLink(root.resolve("jobs/alias"), root.resolve("jobs/owner.lock"))
            var rejected: PrivateIoFileOpening? = null
            try {
                store.claimFile("alias", PrivateIoFilePurpose.SNAPSHOT_READ) { rejected = it }
                fail("Active owner inode must refuse before another ordinary descriptor")
            } catch (expected: StorageFailure) { assertEquals(FailureCode.CONFLICT, expected.failure.code) }
            assertNotNull(rejected); rejected!!.closeAndJoin().ok()
            assertEquals(0L, owner.size())
            owner.close()
            try { gate.validateStoreBinding(binding, actualStore); fail() } catch (_: IllegalStateException) {}
            gate.closeAndJoin().ok()
            assertEquals(PrivateIoGatePhase.CLOSED, opening!!.snapshot().phase)
            // New generation only after actual prior native context/resources closed.
            val next = PrivateIoGate.open {}
            next.enrollRoot(root) {}; next.closeAndJoin().ok()
        } finally {
            opening?.closeAndJoin()
            Files.deleteIfExists(root.resolve("jobs/alias")); Files.deleteIfExists(root.resolve("jobs/owner.lock"))
            Files.deleteIfExists(root.resolve("jobs/record")); Files.deleteIfExists(root.resolve("jobs")); Files.delete(root)
        }
    }
    @Test fun ownedSnapshotReplaceAndHeldDirectorySyncUseActualPrivateBytes() = runBlocking {
        val root = Files.createTempDirectory("private-gate-replace-")
        var opening: PrivateIoGateOpening? = null
        try {
            val gate = PrivateIoGate.open { opening = it }; val member = gate.enrollRoot(root) {}
            val owner = member.claimFile("owner.lock", PrivateIoFilePurpose.OWNER_LOCK) {}
            val pending = member.claimFile("pending", PrivateIoFilePurpose.TEMP_NEW) {}
            assertEquals(3, pending.write(0, byteArrayOf(8, 9, 10))); pending.force()
            var target: PrivateIoFileOpening? = null
            try { member.replace(pending, "owner.lock") { target = it }; fail() }
            catch (failure: StorageFailure) { assertEquals(FailureCode.CONFLICT, failure.failure.code) }
            target!!.closeAndJoin().ok(); assertEquals(0L, owner.size())
            member.replace(pending, "snapshot") {}; member.forceDirectory {}
            pending.close(); owner.close()
            val read = member.claimFile("snapshot", PrivateIoFilePurpose.SNAPSHOT_READ) {}
            val bytes = ByteArray(3); assertEquals(3, read.read(0, bytes)); assertArrayEquals(byteArrayOf(8, 9, 10), bytes)
            read.close(); gate.closeAndJoin().ok()
            assertFalse(Files.exists(root.resolve("pending")))
        } finally { opening?.closeAndJoin(); Files.deleteIfExists(root.resolve("snapshot")); Files.deleteIfExists(root.resolve("pending")); Files.deleteIfExists(root.resolve("owner.lock")); Files.delete(root) }
    }
    @Test fun blockedAuxCloseKeepsSnapshotsResponsiveAndFailureRetainsPrimary() = runBlocking {
        val root = Files.createTempDirectory("private-close-order-")
        val data = Files.createTempFile("private-close-aux-", ".bin")
        var opening: PrivateIoGateOpening? = null
        val entered = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        var attempts = 0
        try {
            val gate = PrivateIoGate.open { opening = it }; val member = gate.enrollRoot(root) {}
            val owner = member.claimFile("owner.lock", PrivateIoFilePurpose.OWNER_LOCK) {}
            val aux = PrivateIoResource(gate, closeActual = { token ->
                attempts++; entered.countDown(); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                nativeResult(NativePrivateIo.closeSlot0(token)); 5 // Controlled AFTER raw close fault, no kernel fault claim.
            })
            gate.reserve(aux); nativeResult(NativePrivateIo.open0(aux.token, privatePathBytes(data.toString()), false))
            val closing = async(Dispatchers.IO) { gate.closeAndJoin() }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val snapshot = async(Dispatchers.Default) { gate.snapshot() }
            assertEquals(PrivateIoGatePhase.CLOSING, withTimeout(2000) { snapshot.await() }.phase)
            release.countDown(); assertTrue(closing.await() is Outcome.Failed)
            assertEquals(1, attempts)
            val stat = LongArray(16)
            assertEquals("Original owner descriptor must not have been closed", 0, NativePrivateIo.stat0(owner.resource.token, false, stat))
            assertTrue(gate.closeAndJoin() is Outcome.Failed); assertEquals(1, attempts)
            assertEquals(0, NativePrivateIo.stat0(owner.resource.token, false, stat))
            // Exact fixture teardown only: does NOT upgrade production uncertainty.
            nativeResult(NativePrivateIo.closeSlot0(owner.resource.token))
            nativeResult(NativePrivateIo.closeSlot0(member.resource.token))
            nativeResult(NativePrivateIo.closeGate0(gate.nativeId))
            assertEquals(PrivateIoGatePhase.CLOSE_FAILED, gate.snapshot().phase)
            // Exact fixture native teardown does not upgrade the original logical owner.
        } finally { release.countDown(); Files.deleteIfExists(root.resolve("owner.lock")); Files.delete(root); Files.delete(data) }
    }
    @Test fun repeatedMissingProbeClosesActualSlotAndMetadataStaysExact() = runBlocking {
        val root = Files.createTempDirectory("private-probe-")
        var opening: PrivateIoGateOpening? = null
        try {
            val gate = PrivateIoGate.open { opening = it }; val member = gate.enrollRoot(root) {}
            repeat(200) { index ->
                var captured: PrivateIoProbeOpening? = null
                assertEquals(PrivateIoProbe.Missing, member.probe("absent-$index") { captured = it })
                assertNotNull(captured); captured!!.close().ok()
                assertEquals(1, gate.snapshot().ownedResources)
            }
            val file = member.claimFile("record", PrivateIoFilePurpose.TEMP_NEW) {}
            assertEquals(3, file.write(0, byteArrayOf(1, 2, 3))); file.close()
            val found = member.probe("record") {} as PrivateIoProbe.Present
            assertEquals(PrivateIoNodeType.REGULAR, found.type); assertEquals(3L, found.size)
            member.child("child", true) {}
            assertEquals(PrivateIoNodeType.DIRECTORY, (member.probe("child") {} as PrivateIoProbe.Present).type)
        } finally { opening?.closeAndJoin(); Files.deleteIfExists(root.resolve("record")); Files.deleteIfExists(root.resolve("child")); Files.delete(root) }
    }
    @Test fun throwingConsumerLeavesActualOpeningDiscoverableWithoutFileEffects() = runBlocking {
        val root = Files.createTempDirectory("private-gate-callback-")
        var opening: PrivateIoGateOpening? = null
        try {
            val gate = PrivateIoGate.open { opening = it }; val member = gate.enrollRoot(root) {}
            val original = CancellationException("controlled consumer cancellation")
            var captured: PrivateIoFileOpening? = null
            try {
                member.claimFile("not-created", PrivateIoFilePurpose.TEMP_NEW) { captured = it; throw original }
                fail()
            } catch (actual: CancellationException) { assertSame(original, actual) }
            assertFalse(Files.exists(root.resolve("not-created")))
            captured!!.closeAndJoin().ok(); gate.closeAndJoin().ok()
            assertEquals(PrivateIoGatePhase.CLOSED, opening!!.snapshot().phase)
        } finally { opening?.closeAndJoin(); Files.delete(root) }
    }
    @Test fun callbackMayCloseOwnerBeforeAcquisitionWithoutDeadlockOrEffect() = runBlocking {
        val root = Files.createTempDirectory("private-gate-reentrant-")
        var opening: PrivateIoGateOpening? = null
        try {
            val gate = PrivateIoGate.open { opening = it }; val member = gate.enrollRoot(root) {}
            try {
                member.child("not-created", true) { runBlocking { gate.closeAndJoin().ok() } }
                fail()
            } catch (_: IllegalStateException) {}
            assertFalse(Files.exists(root.resolve("not-created")))
            assertEquals(PrivateIoGatePhase.CLOSED, gate.snapshot().phase)
        } finally { opening?.closeAndJoin(); Files.delete(root) }
    }
    @Test fun rootAndNamesRemainExactAndUntrustedSymlinksNeverFollowed() = runBlocking {
        val root = Files.createTempDirectory("private-gate-names-")
        val outside = Files.createTempDirectory("private-gate-outside-")
        var opening: PrivateIoGateOpening? = null
        try {
            val gate = PrivateIoGate.open { opening = it }; val member = gate.enrollRoot(root) {}
            Files.createSymbolicLink(root.resolve("link"), outside)
            try { member.child("link", false) {}; fail() } catch (_: StorageFailure) {}
            for (name in listOf("../escape", "a/b", ".", "..", "a\u0000b")) {
                try { member.claimFile(name, PrivateIoFilePurpose.TEMP_NEW) {}; fail() } catch (_: IllegalArgumentException) {} catch (_: StorageFailure) {}
            }
            assertFalse(Files.exists(outside.resolve("escape")))
            gate.closeAndJoin().ok()
        } finally { opening?.closeAndJoin(); Files.deleteIfExists(root.resolve("link")); Files.delete(root); Files.delete(outside) }
    }
}
