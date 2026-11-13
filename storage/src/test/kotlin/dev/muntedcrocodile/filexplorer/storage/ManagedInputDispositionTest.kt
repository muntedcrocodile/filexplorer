package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/** Actual native role/member/task/FD/bytes, private opaque fixture caller only.
 * These tests do NOT prove production catalog commit ordering or actual job join. */
class ManagedInputDispositionTest {
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error(failure.message) }
    private inner class Fixture(val root: Path, val gate: PrivateIoGate, val member: PrivateIoMember,
        val lock: PrivateIoFile, val catalog: Any, val session: ManagedContentCatalogSession) {
        val producers = ArrayList<ManagedInputProducer>(); val dispositions = ArrayList<ManagedInputDisposition>()
        fun producer() = session.beginProducing(catalog, Any(), "input", 100) { producers += it }.also { it.write(byteArrayOf(1, 2, 3)); it.seal() }
        suspend fun dispose(producer: ManagedInputProducer) = session.disposeInput(catalog, producer, Any()) { dispositions += it }
        fun externalTeardown() {
            // Exact fixture handles only. This never upgrades logical UNKNOWN ownership.
            for (resource in dispositions.map { it.directory } + producers.map { it.resource } + listOf(lock.resource, member.resource)) {
                val r = NativePrivateIo.closeSlot0(resource.token); assertTrue(r == 0 || r == 9)
            }
            val r = NativePrivateIo.closeGate0(gate.nativeId); assertTrue(r == 0 || r == 9)
            Files.newDirectoryStream(root).use { for (path in it) Files.delete(path) }; Files.delete(root)
        }
    }
    private suspend fun fixture(action: suspend (Fixture) -> Unit) {
        val root = Files.createTempDirectory("managed-dispose-"); val gate = PrivateIoGate.open {}
        val member = gate.enrollRoot(root) {}; val lock = member.claimFile("owner.lock", PrivateIoFilePurpose.OWNER_LOCK) {}
        val journal = Any(); val catalog = Any(); val context = gate.initializeEvidence {}
        val session = ManagedContentCatalogSession.open(member, member.bindStore(lock, journal), journal, catalog, context) {}
        val f = Fixture(root, gate, member, lock, catalog, session)
        try { action(f) } finally { f.externalTeardown() }
    }
    @Test fun exactUnclaimedFrozenProductionDisposesOnlyThroughOriginalCatalogAndNeverReplays() = runBlocking { fixture { f ->
        val p = f.producer()
        assertTrue(f.dispose(p) is Outcome.Failed); assertTrue(f.dispositions.isEmpty())
        assertTrue(f.session.disposeInput(Any(), p, Any()) { fail() } is Outcome.Failed)
        assertArrayEquals(byteArrayOf(1, 2, 3), Files.readAllBytes(f.root.resolve("input")))
        p.freezeAndJoin().ok()
        f.dispose(p).ok(); assertFalse(Files.exists(f.root.resolve("input")))
        assertEquals(PrivateDispositionState.DISPOSED, f.dispositions.single().snapshot().state)
        f.dispositions.single().closeAndJoin().ok()
        assertTrue(f.dispose(p) is Outcome.Failed)
        f.gate.closeAndJoin().ok()
    } }
    @Test fun actualOriginalConsumerTwoReadsMustJoinBeforeManagedUnlinkAndArchivePortRefuses() = runBlocking { fixture { f ->
        val p = f.producer(); val source = p.inspectSealed().ok().source
        val claim = Any(); val consumer = f.session.claimSingleConsumer(f.catalog, claim, p, 8) {}
        val registry = OwnedIoRegistry("android-local-v1")
        for (i in 0..1) {
            val permit = consumer.readIntent(f.catalog, claim, Any(), 4)
            lateinit var reader: OwnedStrictRead
            f.session.openRead(StrictReadRequest(source, 4), permit, registry, registry.reserve(OwnedIoOperation.READ).ok()) { reader = it }.ok()
            val bytes = ByteArray(4); assertEquals(3, reader.read(bytes)); assertEquals(-1, reader.read(bytes))
            assertArrayEquals(byteArrayOf(1, 2, 3), bytes.copyOf(3)); reader.finish().ok()
            consumer.settleRead(reader).ok()
        }
        assertTrue(f.dispose(p) is Outcome.Failed)
        p.freezeAndJoin().ok(); assertTrue(registry.inspectOwnedIo().ok().entries.isEmpty())
        val alien = PrivateIoResource(f.gate); f.gate.reserve(alien)
        assertEquals(13, NativePrivateIo.contentDispose0(p.resource.token, f.member.resource.token, alien.token))
        alien.closeNow().ok()
        f.dispose(p).ok(); assertFalse(Files.exists(f.root.resolve("input")))
        try { consumer.readIntent(f.catalog, claim, Any(), 1); fail() } catch (_: IllegalArgumentException) {}
        f.gate.closeAndJoin().ok()
    } }
    @Test fun healthyManagedDisposalReclaimsCapacityAcrossMoreThan128Productions() = runBlocking { fixture { f ->
        repeat(160) { val p = f.producer(); p.freezeAndJoin().ok(); f.dispose(p).ok() }
        Files.newDirectoryStream(f.root).use { assertEquals(listOf("owner.lock"), it.map { p -> p.fileName.toString() }) }
        f.gate.closeAndJoin().ok()
    } }
    @Test fun aliasesAndMissingNeverDeleteAnotherNameOrUpgradeUnknown() = runBlocking {
        for (alias in listOf(false, true)) fixture { f ->
            val p = f.producer(); p.freezeAndJoin().ok()
            if (alias) Files.createLink(f.root.resolve("alias"), f.root.resolve("input")) else Files.delete(f.root.resolve("input"))
            assertTrue(f.dispose(p) is Outcome.Failed)
            assertEquals(PrivateDispositionState.UNKNOWN, f.dispositions.single().snapshot().state)
            assertTrue(f.dispositions.single().closeAndJoin() is Outcome.Failed)
            assertTrue(f.dispose(p) is Outcome.Failed)
            if (alias) assertArrayEquals(byteArrayOf(1, 2, 3), Files.readAllBytes(f.root.resolve("alias")))
            assertTrue(f.gate.closeAndJoin() is Outcome.Failed)
        }
    }
    @Test fun controlledDirectoryCloseFailuresRetainActualOriginalAttemptAfterRealUnlink() = runBlocking {
        for (after in listOf(false, true)) fixture { f ->
            val p = f.producer(); p.freezeAndJoin().ok(); var attempts = 0
            val owner = ManagedInputDisposition(f.session, p, Any()) { slot ->
                attempts++; if (after) assertEquals(0, NativePrivateIo.closeSlot0(slot)); 5
            }
            p.disposition = owner
            assertTrue(owner.start { f.dispositions += it } is Outcome.Failed)
            assertFalse(Files.exists(f.root.resolve("input")))
            assertEquals(PrivateDispositionState.UNKNOWN, owner.snapshot().state)
            assertTrue(owner.closeAndJoin() is Outcome.Failed); assertEquals(1, attempts)
            assertTrue(f.gate.closeAndJoin() is Outcome.Failed); assertEquals(1, attempts)
        }
    }
    private class Caller : CoroutineDispatcher() {
        private val queue = LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { queue.put(block) }
        fun next() = queue.poll(5, TimeUnit.SECONDS) ?: error("Controlled managed delivery absent")
    }
    @Test fun cancelledDeliveryRetainsActualSuccessfulDispositionAndPreservesCallerCancellation() = runBlocking { fixture { f ->
        val p = f.producer(); p.freezeAndJoin().ok()
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val owner = ManagedInputDisposition(f.session, p, Any()) { slot ->
            entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); NativePrivateIo.closeSlot0(slot)
        }
        p.disposition = owner
        val caller = Caller(); val disposing = async(caller) { owner.start { f.dispositions += it } }
        try {
            caller.next().run(); assertTrue(entered.await(5, TimeUnit.SECONDS))
            release.countDown(); val delivery = caller.next()
            val cancel = CancellationException("Controlled managed return cancellation"); disposing.cancel(cancel); delivery.run()
            while (!disposing.isCompleted) caller.next().run()
            try { disposing.await(); fail() } catch (primary: CancellationException) {
                // Coroutine stacktrace recovery may copy CE while retaining its cause.
                assertTrue(generateSequence<Throwable>(primary) { it.cause }.any { it === cancel })
            }
            owner.closeAndJoin().ok(); assertEquals(PrivateDispositionState.DISPOSED, owner.snapshot().state)
            assertFalse(Files.exists(f.root.resolve("input"))); f.gate.closeAndJoin().ok()
        } finally { release.countDown() }
    } }
}
