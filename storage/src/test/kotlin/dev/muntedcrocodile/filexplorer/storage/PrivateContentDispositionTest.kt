package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

class PrivateContentDispositionTest {
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error(failure.message) }
    private inner class Fixture(val root: Path, val gate: PrivateIoGate, val member: PrivateIoMember,
        val lock: PrivateIoFile, val namespace: PrivateContentNamespace) {
        val producers = ArrayList<PrivateContentProducer>()
        val dispositions = ArrayList<PrivateContentDisposition>()
        val seekers = ArrayList<OwnedPrivateSeekable>()
        fun producer(): PrivateContentProducer = namespace.createArchiveOutput("界 output.zip", 100, 10000) { producers += it }.also {
            it.write(byteArrayOf(1, 2, 3)); val seal = it.seal()
            assertEquals("界 output.zip", (seal.source.location as Location.Local).navigationPath.value.substringAfterLast('/'))
            assertEquals(MessageDigest.getInstance("SHA-256").digest(byteArrayOf(1, 2, 3)).joinToString("") { b -> "%02x".format(b) }, seal.sha256)
        }
        suspend fun dispose(producer: PrivateContentProducer): Outcome<Unit> = producer.dispose { dispositions += it }
        suspend fun seek(producer: PrivateContentProducer): OwnedPrivateSeekable {
            lateinit var owner: OwnedPrivateSeekable
            producer.openBorrowedSeekable(PrivateSeekBounds(100, 100, 100, System.nanoTime() + 10000000000L)) { owner = it; seekers += it }.ok()
            return owner
        }
        fun externalTeardown() {
            // Controlled fixture teardown only. Never upgrades retained logical failure.
            for (resource in seekers.map { it.resource } + dispositions.map { it.directory } + producers.map { it.resource } + listOf(lock.resource, member.resource)) {
                val result = NativePrivateIo.closeSlot0(resource.token); assertTrue(result == 0 || result == 9)
            }
            val result = NativePrivateIo.closeGate0(gate.nativeId); assertTrue(result == 0 || result == 9)
            Files.newDirectoryStream(root).use { stream -> for (path in stream) Files.delete(path) }
            Files.delete(root)
        }
    }
    private suspend fun fixture(action: suspend (Fixture) -> Unit) {
        val root = Files.createTempDirectory("private-dispose-")
        val gate = PrivateIoGate.open {}; val member = gate.enrollRoot(root) {}
        val lock = member.claimFile("owner.lock", PrivateIoFilePurpose.OWNER_LOCK) {}
        val actual = Any(); val context = gate.initializeEvidence {}
        val ns = PrivateContentNamespace.openArchive(member, member.bindStore(lock, actual), actual, context) {}
        val f = Fixture(root, gate, member, lock, ns)
        try { action(f) } finally { f.externalTeardown() }
    }
    @Test fun actualUnlinkSyncAndCloseAllowMoreThanNativeCapacityWithExactBasenameReuse() = runBlocking { fixture { f ->
        repeat(300) {
            val producer = f.producer()
            assertTrue(Files.exists(f.root.resolve("界 output.zip")))
            f.dispose(producer).ok()
            assertEquals(PrivateContentProducerState.DISPOSED, producer.state())
            assertEquals(PrivateDispositionState.DISPOSED, f.dispositions.last().snapshot().state)
            f.dispositions.last().closeAndJoin().ok()
            assertFalse(Files.exists(f.root.resolve("界 output.zip")))
            assertTrue(producer.dispose {} is Outcome.Failed) // No successful no-op replay.
        }
        Files.newDirectoryStream(f.root).use { assertEquals(listOf("owner.lock"), it.map { p -> p.fileName.toString() }) }
        f.gate.closeAndJoin().ok()
    } }
    @Test fun aliasMissingReplacementAndUnexpectedLinkRefuseAndNeverReplay() = runBlocking {
        for (kind in listOf("alias", "missing", "replacement", "link")) fixture { f ->
            val producer = f.producer(); val output = f.root.resolve("界 output.zip")
            when (kind) {
                "alias" -> Files.createLink(f.root.resolve("alias"), output)
                "missing" -> Files.delete(output)
                "replacement" -> { Files.delete(output); Files.write(output, byteArrayOf(9)) }
                "link" -> { Files.delete(output); Files.createSymbolicLink(output, Path.of("owner.lock")) }
            }
            assertTrue(f.dispose(producer) is Outcome.Failed)
            val actual = f.dispositions.single()
            assertEquals(PrivateDispositionState.UNKNOWN, actual.snapshot().state)
            assertTrue(actual.closeAndJoin() is Outcome.Failed)
            assertTrue(producer.dispose {} is Outcome.Failed)
            when (kind) {
                "alias" -> assertArrayEquals(byteArrayOf(1, 2, 3), Files.readAllBytes(f.root.resolve("alias")))
                "replacement" -> assertArrayEquals(byteArrayOf(9), Files.readAllBytes(output))
                "link" -> assertTrue(Files.isSymbolicLink(output))
                else -> assertFalse(Files.exists(output))
            }
            assertTrue(f.gate.closeAndJoin() is Outcome.Failed)
            assertTrue(f.lock.resource.token > 0)
        }
    }
    private class Caller : CoroutineDispatcher() {
        private val queue = LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { queue.put(block) }
        fun next() = queue.poll(5, TimeUnit.SECONDS) ?: error("Controlled disposition delivery absent")
    }
    @Test fun cancelledReturnKeepsActualDispositionAndJoinsReaderBeforeUnlink() = runBlocking { fixture { f ->
        val producer = f.producer(); val owner = f.seek(producer)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val reading = async(Dispatchers.IO) { owner.io { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); owner.checkpoint() } }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val caller = Caller(); val disposing = async(caller) { f.dispose(producer) }
        try {
            caller.next().run() // reader prevents actual disposition from completing here.
            assertTrue(Files.exists(f.root.resolve("界 output.zip")))
            release.countDown(); val delivery = caller.next()
            disposing.cancel(); delivery.run()
            while (!disposing.isCompleted) caller.next().run()
            try { disposing.await(); fail() } catch (_: CancellationException) {}
            // Reader may finish cooperatively before freeze reaches abort. Either
            // outcome must be joined before the actual unlink, never inferred away.
            try { reading.await() } catch (_: CancellationException) {}
            f.dispositions.single().closeAndJoin().ok()
            assertEquals(PrivateDispositionState.DISPOSED, f.dispositions.single().snapshot().state)
            assertEquals(PrivateSeekState.CLOSED, owner.snapshot().state)
            assertFalse(Files.exists(f.root.resolve("界 output.zip")))
            f.gate.closeAndJoin().ok()
        } finally { release.countDown() }
    } }
    @Test fun throwingRetainPreservesPrimaryAndActualUnknownOwnerWithoutAnyDeletion() = runBlocking { fixture { f ->
        val producer = f.producer(); val cancel = CancellationException("Controlled custody callback")
        var retained: PrivateContentDisposition? = null
        try { producer.dispose { retained = it; f.dispositions += it; throw cancel }; fail() }
        catch (primary: CancellationException) { assertSame(cancel, primary) }
        assertEquals(PrivateDispositionState.UNKNOWN, retained!!.snapshot().state)
        assertTrue(retained!!.closeAndJoin() is Outcome.Failed)
        assertTrue(Files.exists(f.root.resolve("界 output.zip")))
        assertTrue(producer.dispose {} is Outcome.Failed)
    } }
    @Test fun actualDirectoryBeforeAndAfterCloseFaultsKeepOriginalUnknownAndNeverRetry() = runBlocking {
        for (after in listOf(false, true)) fixture { f ->
            val producer = f.producer(); var attempts = 0
            val disposition = PrivateContentDisposition(producer, f.namespace) { slot ->
                attempts++
                if (after) assertEquals(0, NativePrivateIo.closeSlot0(slot))
                5 // Controlled bridge-reported failure, NOT an actual kernel close error.
            }
            assertTrue(disposition.start { f.dispositions += it } is Outcome.Failed)
            assertFalse(Files.exists(f.root.resolve("界 output.zip"))) // Actual unlink did occur.
            assertEquals(1, attempts); assertEquals(PrivateDispositionState.UNKNOWN, disposition.snapshot().state)
            assertTrue(disposition.closeAndJoin() is Outcome.Failed); assertEquals(1, attempts)
            assertTrue(f.gate.closeAndJoin() is Outcome.Failed); assertEquals(1, attempts)
        }
    }
    @Test fun unknownCodecBlocksUnlinkAndActualCodecThreadCannotStartDisposition() = runBlocking { fixture { f ->
        val producer = f.producer(); val reader = f.seek(producer)
        reader.io {
            runBlocking { assertTrue(f.dispose(producer) is Outcome.Failed) }
            assertTrue(f.dispositions.isEmpty())
            reader.beginCodecAcquisition() // Opaque constructor failed before returning an object.
        }
        assertTrue(f.dispose(producer) is Outcome.Failed)
        assertTrue(Files.exists(f.root.resolve("界 output.zip")))
        assertEquals(PrivateDispositionState.UNKNOWN, f.dispositions.single().snapshot().state)
        assertEquals(PrivateSeekState.CLOSE_FAILED, reader.snapshot().state)
    } }
    @Test fun rootRetirementDeniesNewFactoriesBeforeJoiningActualCodecWork() = runBlocking { fixture { f ->
        val producer = f.producer(); val reader = f.seek(producer)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val reading = async(Dispatchers.IO) { reader.io { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) } }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val closing = async(Dispatchers.IO) { f.gate.closeAndJoin() }
        try {
            withTimeout(5000) { while (f.gate.snapshot().phase == PrivateIoGatePhase.DENY_ALL) yield() }
            assertFalse(closing.isCompleted)
            try { f.namespace.createArchiveOutput("late", 1) {}; fail() } catch (_: IllegalStateException) {}
            assertFalse(Files.exists(f.root.resolve("late")))
            release.countDown(); try { reading.await() } catch (_: CancellationException) {}
            closing.await().ok()
        } finally { release.countDown() }
    } }
}
