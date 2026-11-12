package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/** Real controlled FileChannel bytes/tasks. Path-derived test evidence is NOT held-FSTAT,
 * production identity/ancestry, Android/kernel close or managed-consumer settlement proof. */
class OwnedStrictReadOwnerTest {
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error("Fixture ${failure.code}: ${failure.message}") }
    private fun entry(path: Path): DirectoryEntry {
        val a = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        val size = Metadata.Reported(a.size()); val modified = Metadata.Reported(a.lastModifiedTime().toInstant())
        return DirectoryEntry(Location.Local(AbsolutePath(path.toString())), path.fileName.toString(),
            EntryMetadata(type = Metadata.Reported(EntryType.REGULAR_FILE)),
            ObjectEvidence("controlled:${a.fileKey()}", "${a.lastModifiedTime()}:${a.size()}", size, modified))
    }
    private inner class Reader(val path: Path, val registry: OwnedIoRegistry, cap: Long = 100000) : OwnedStrictReadOwner(
        StrictReadRequest(entry(path).let { SourceObject(it.location, it.evidence) }, cap), "strict-test", registry, registry.reserve(OwnedIoOperation.READ).ok()) {
        val channels = mutableListOf<FileChannel>(); val attempts = mutableMapOf<Int, Int>()
        var auxiliary = false; var failResource = 0; var afterCloseFault = false; var joinFault = false
        var openGate: (suspend () -> Unit)? = null; var readGate: (suspend () -> Unit)? = null
        var afterRead: (suspend () -> Unit)? = null; var onAcquire: (suspend () -> Unit)? = null
        var overrideCount: Int? = null; var actualReads = 0; var largest = 0; var joins = 0
        var opaqueFailure: Throwable? = null; var hiddenChannel: FileChannel? = null; var swallowOpaqueFailure = false
        private suspend fun channel(): FileChannel {
            val n = channels.size + 1
            return ownResource({ FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS) }) { actual ->
                attempts[n] = (attempts[n] ?: 0) + 1
                if (failResource == n && !afterCloseFault) throw java.io.IOException("Controlled fault BEFORE raw close")
                actual.close()
                if (failResource == n && afterCloseFault) throw java.io.IOException("Controlled fault AFTER raw close")
            }.also { channels += it }
        }
        override suspend fun acquireStrict(): DirectoryEntry {
            channel()
            opaqueFailure?.let { primary ->
                try {
                    ownResource<FileChannel>({
                        hiddenChannel = FileChannel.open(path, StandardOpenOption.READ)
                        throw primary // Models an opaque allocating factory that never delivers its actual result.
                    }) { it.close() }
                } catch (failure: Throwable) { if (!swallowOpaqueFailure) throw failure }
            }
            if (auxiliary) channel(); openGate?.invoke(); onAcquire?.invoke(); return entry(path)
        }
        override suspend fun readStrictActual(buffer: ByteArray, length: Int): Int {
            actualReads++; largest = maxOf(largest, length); readGate?.invoke()
            val n = overrideCount ?: channels.first().read(ByteBuffer.wrap(buffer, 0, length))
            afterRead?.invoke(); return n
        }
        override suspend fun inspectStrictAfter() = entry(path)
        override fun signalStrictAbort() {}
        override suspend fun joinAdditionalStrictWork() { joins++; if (joinFault) throw java.io.IOException("Controlled join unconfirmed") }
        fun externalTestCleanup() { channels.forEach { it.close() } } // Not a lifecycle acknowledgement.
    }
    private suspend fun fixture(bytes: ByteArray, action: suspend (Path) -> Unit) {
        val file = Files.createTempFile("strict-lifecycle-", ".bin"); Files.write(file, bytes)
        try { withTimeout(10000) { action(file) } } finally { Files.delete(file) }
    }
    @Test fun opaqueAllocatingFailureCannotAcknowledgeClosedFromAnEmptyResourceRecord() = runBlocking { fixture(byteArrayOf(1)) { path ->
        for (primary in listOf(java.io.IOException("Opaque allocation failed"), CancellationException("Opaque allocation cancelled"))) {
            val registry = OwnedIoRegistry("strict-test"); val r = Reader(path, registry); r.opaqueFailure = primary
            try {
                try {
                    val result = r.open {}
                    assertTrue(result is Outcome.Failed)
                    if (primary is CancellationException) fail("Original cancellation swallowed")
                } catch (actual: CancellationException) {
                    var cause: Throwable? = actual; var retained = false
                    repeat(16) { if (cause === primary) retained = true; cause = cause?.cause?.takeUnless { it === cause } }
                    assertTrue("Coroutine cancellation lost its original cause", retained)
                }
                assertNotNull(r.hiddenChannel); assertTrue(r.hiddenChannel!!.isOpen)
                assertFalse(r.channels.single().isOpen); assertEquals(1, r.attempts[1])
                assertEquals("Opaque allocation must retain uncertain ownership", StrictReadState.CLOSE_FAILED, r.snapshot().state)
                assertEquals(r.id, registry.inspectOwnedIo().ok().entries.single().strictRead!!.id)
                repeat(2) { assertTrue(r.closeAndJoin() is Outcome.Failed) }
                assertEquals(1, r.attempts[1]); assertTrue(r.hiddenChannel!!.isOpen)
            } finally { r.hiddenChannel?.close(); r.externalTestCleanup() } // Exact test delegate cleanup is NOT issuer acknowledgement.
        }
    } }
    @Test fun swallowedOpaqueAcquisitionCannotBecomeReadyReaderSuccess() = runBlocking { fixture(byteArrayOf(1)) { path ->
        val registry = OwnedIoRegistry("strict-test"); val r = Reader(path, registry)
        r.opaqueFailure = java.io.IOException("Opaque failure swallowed by acquisition hook"); r.swallowOpaqueFailure = true
        try {
            assertTrue("Unconfirmed allocation cannot establish ready OPEN", r.open {} is Outcome.Failed)
            assertEquals(StrictReadState.CLOSE_FAILED, r.snapshot().state)
            assertTrue(r.hiddenChannel!!.isOpen); assertFalse(r.channels.single().isOpen)
            assertTrue(r.finish() is Outcome.Failed); assertEquals(0, r.actualReads)
            assertEquals(1, registry.inspectOwnedIo().ok().entries.size)
            assertTrue(r.closeAndJoin() is Outcome.Failed)
        } finally { r.hiddenChannel?.close(); r.externalTestCleanup() }
    } }
    @Test fun actualBytesPrivateBufferEofReceiptAndSameRegistryRelease() = runBlocking { fixture(byteArrayOf(1,2,3)) { path ->
        val registry = OwnedIoRegistry("strict-test"); val r = Reader(path, registry)
        r.open { assertTrue(r.channels.isEmpty()); assertEquals(StrictReadState.OPENING, it.snapshot().state)
            val fact = registry.inspectOwnedIo().ok().entries.single(); assertEquals(it.id, fact.strictRead!!.id); assertNull(fact.read); assertNull(fact.source) }.ok()
        val b = ByteArray(8) { 42 }; assertEquals(0, r.read(b, 2, 0)); assertEquals(0L, r.snapshot().readCalls)
        assertEquals(3, r.read(b, 2, 4)); assertEquals(42.toByte(), b[0]); assertEquals(42.toByte(), b[5])
        assertEquals(-1, r.read(b)); assertEquals(-1, r.read(b)); assertEquals(2, r.actualReads)
        val receipt = r.finish().ok(); assertEquals(3L, receipt.observedBytes); assertEquals(2L, receipt.readCalls); assertTrue(receipt.eofObserved)
        assertTrue(r.finish() is Outcome.Failed)
        r.closeAndJoin().ok(); r.closeAndJoin().ok(); assertEquals(1, r.attempts[1]); assertTrue(registry.inspectOwnedIo().ok().entries.isEmpty())
    } }
    @Test fun actualEmptyEofExactCapAnd32KiBCallLimitAreDistinct() = runBlocking { fixture(byteArrayOf()) { path ->
        val empty = Reader(path, OwnedIoRegistry("strict-test"), 1); empty.open {}.ok(); assertEquals(-1, empty.read(ByteArray(1)))
        assertEquals(1L, empty.finish().ok().readCalls); empty.closeAndJoin().ok()
        Files.write(path, ByteArray(40000) { 7 }); val r = Reader(path, OwnedIoRegistry("strict-test"), 40000); r.open {}.ok()
        assertEquals(32768, r.read(ByteArray(50000))); assertEquals(7232, r.read(ByteArray(50000)))
        try { r.read(ByteArray(1)); fail("Cap inferred EOF") } catch (_: java.io.IOException) {}
        assertEquals(32768, r.largest); assertEquals(2, r.actualReads); assertFalse(r.finish().ok().eofObserved); r.closeAndJoin().ok()
    } }
    @Test fun invalidCountsPoisonWithoutCallerCopyOrRepeatedUnderlyingWork() = runBlocking { fixture(byteArrayOf(1,2,3)) { path ->
        for (count in listOf(-2, 0, 100)) {
            val r = Reader(path, OwnedIoRegistry("strict-test")); r.open {}.ok(); r.overrideCount = count
            val b = ByteArray(4) { 42 }
            try { r.read(b); fail("Invalid count accepted") } catch (_: java.io.IOException) {}
            assertArrayEquals(ByteArray(4) { 42 }, b); assertEquals(0L, r.snapshot().observedBytes); assertEquals(1L, r.snapshot().readCalls)
            try { r.read(b); fail("Poisoned read retried") } catch (_: Exception) {}
            assertEquals(1, r.actualReads); assertTrue(r.finish() is Outcome.Failed); r.closeAndJoin().ok()
        }
    } }
    @Test fun changedSourceBeforeAndDuringReadDoesNotRefreshOriginalEvidence() = runBlocking { fixture("original".toByteArray()) { path ->
        val early = Reader(path, OwnedIoRegistry("strict-test")); Files.writeString(path, "changed before acquisition")
        assertEquals(FailureCode.CHANGED, (early.open {} as Outcome.Failed).failure.code); assertFalse(early.channels.single().isOpen)
        val r = Reader(path, OwnedIoRegistry("strict-test")); val chosen = r.snapshot().request; r.open {}.ok(); r.read(ByteArray(64))
        Files.writeString(path, "changed after read with other size")
        assertEquals(FailureCode.CHANGED, (r.finish() as Outcome.Failed).failure.code); assertEquals(chosen, r.snapshot().request)
        r.closeAndJoin().ok()
    } }
    @Test fun reentrantCallbackClosePreventsAcquisitionAndCallbackCancellationStaysPrimary() = runBlocking { fixture(byteArrayOf(1)) { path ->
        val r = Reader(path, OwnedIoRegistry("strict-test"))
        val result = r.open { runBlocking { r.closeAndJoin().ok() } }
        assertTrue(result is Outcome.Failed); assertTrue(r.channels.isEmpty()); assertEquals(StrictReadState.CLOSED, r.snapshot().state)
        val cancelled = Reader(path, OwnedIoRegistry("strict-test")); val primary = CancellationException("Controlled callback cancellation")
        try { cancelled.open { throw primary }; fail("Cancellation swallowed") } catch (actual: CancellationException) { assertSame(primary, actual) }
        assertTrue(cancelled.channels.isEmpty()); assertEquals(StrictReadState.CLOSED, cancelled.snapshot().state)
    } }
    @Test fun selfAndStructuredChildJoinRefuseBeforeNonCancellableWithoutDeadlock() = runBlocking { fixture(byteArrayOf(1)) { path ->
        val r = Reader(path, OwnedIoRegistry("strict-test")); var self: Outcome<Unit>? = null; var child: Outcome<Unit>? = null; var masked: Outcome<Unit>? = null
        r.onAcquire = { self = r.closeAndJoin(); coroutineScope { child = async { r.closeAndJoin() }.await() }
            masked = withContext(NonCancellable) { r.closeAndJoin() } }
        r.open {}.ok(); assertTrue(self is Outcome.Failed); assertTrue(child is Outcome.Failed); assertTrue(masked is Outcome.Failed)
        assertTrue(r.channels.single().isOpen); r.closeAndJoin().ok()
    } }
    @Test fun cancellationWaitsForActualBlockingTaskThenClosesOnlyThisOwner() = runBlocking { fixture(byteArrayOf(1)) { path ->
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val registry = OwnedIoRegistry("strict-test")
        val r = Reader(path, registry); val other = Reader(path, registry); other.open {}.ok()
        r.openGate = { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        try {
            val opening = launch(Dispatchers.Default) { r.open {} }
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) }); opening.cancel()
            val closing = async { r.closeAndJoin() }; yield(); assertFalse(opening.isCompleted)
            assertTrue(r.channels.single().isOpen); release.countDown(); opening.join(); closing.await().ok()
            assertTrue(currentCoroutineContext().isActive); assertEquals(1, other.read(ByteArray(1))); other.closeAndJoin().ok()
        } finally { release.countDown(); r.externalTestCleanup(); other.externalTestCleanup() }
    } }
    private class Caller : CoroutineDispatcher() {
        private val queue = LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { queue.put(block) }
        fun next() = queue.poll(5, TimeUnit.SECONDS) ?: error("Controlled caller delivery absent")
    }
    @Test fun cancelledActualReadDeliveryAccountsWorkButNeverWritesCallerArray() = runBlocking { fixture(byteArrayOf(1,2,3)) { path ->
        val r = Reader(path, OwnedIoRegistry("strict-test")); r.open {}.ok()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        r.readGate = { entered.complete(Unit); release.await() }
        val caller = Caller(); val b = ByteArray(8) { 42 }; val read = async(caller) { r.read(b) }
        caller.next().run(); entered.await(); release.complete(Unit); val delivery = caller.next()
        assertEquals(3L, r.snapshot().observedBytes); read.cancel(); delivery.run()
        while (!read.isCompleted) caller.next().run()
        try { read.await(); fail("Cancelled read delivered") } catch (_: CancellationException) {}
        assertArrayEquals(ByteArray(8) { 42 }, b); assertEquals(1L, r.snapshot().readCalls)
        assertEquals(StrictReadState.CLOSED, r.snapshot().state); assertFalse(r.channels.single().isOpen)
    } }
    @Test fun beforeAndAfterRawCloseFaultsStayStickyWhileOtherResourcesSettleOnce() = runBlocking { fixture(byteArrayOf(1)) { path ->
        for (after in listOf(false, true)) {
            val registry = OwnedIoRegistry("strict-test"); val r = Reader(path, registry); r.auxiliary = true; r.open {}.ok()
            r.failResource = 2; r.afterCloseFault = after
            try {
                assertTrue(r.closeAndJoin() is Outcome.Failed); assertEquals(mapOf(1 to 1, 2 to 1), r.attempts)
                assertFalse(r.channels.first().isOpen); assertEquals(!after, r.channels.last().isOpen)
                val first = r.snapshot().failure; r.failResource = 0
                assertTrue(r.closeAndJoin() is Outcome.Failed); assertEquals(first, r.snapshot().failure)
                assertEquals(mapOf(1 to 1, 2 to 1), r.attempts)
                val fact = registry.inspectOwnedIo().ok().entries.single(); assertEquals(StrictReadState.CLOSE_FAILED, fact.strictRead!!.state)
                assertNull(fact.read); assertNull(fact.source); assertNull(fact.parent)
            } finally { r.externalTestCleanup() }
        }
    } }
    @Test fun unconfirmedAdditionalJoinNeverClosesResourcesOrReleasesSlot() = runBlocking { fixture(byteArrayOf(1)) { path ->
        val registry = OwnedIoRegistry("strict-test"); val r = Reader(path, registry); r.open {}.ok(); r.joinFault = true
        try {
            assertTrue(r.closeAndJoin() is Outcome.Failed); assertTrue(r.channels.single().isOpen); assertTrue(r.attempts.isEmpty())
            r.joinFault = false; assertTrue(r.closeAndJoin() is Outcome.Failed); assertEquals(1, r.joins)
            assertEquals(1, registry.inspectOwnedIo().ok().entries.size)
        } finally { r.externalTestCleanup() }
    } }
    @Test fun actualReadCancellationRemainsPrimaryWhenRawCleanupIsUnconfirmed() = runBlocking { fixture(byteArrayOf(1,2,3)) { path ->
        val registry = OwnedIoRegistry("strict-test"); val r = Reader(path, registry); r.open {}.ok(); r.failResource = 1
        val entered = CompletableDeferred<Unit>(); r.readGate = { entered.complete(Unit); awaitCancellation() }
        val b = ByteArray(8) { 42 }; val call = async { r.read(b) }
        try {
            entered.await(); call.cancel()
            try { call.await(); fail("Cleanup replaced cancellation with successful bytes") } catch (_: CancellationException) {}
            assertArrayEquals(ByteArray(8) { 42 }, b); assertEquals(0L, r.snapshot().observedBytes)
            assertEquals(StrictReadState.CLOSE_FAILED, r.snapshot().state); assertEquals(1, r.attempts[1]); assertTrue(r.channels.single().isOpen)
            assertTrue(r.closeAndJoin() is Outcome.Failed); assertEquals(1, r.attempts[1])
            assertEquals(r.id, registry.inspectOwnedIo().ok().entries.single().strictRead!!.id)
        } finally { r.externalTestCleanup() }
    } }
    @Test fun cancelledReadyOpeningDeliveryClosesActualChannelWithoutLosingIssuerReference() = runBlocking { fixture(byteArrayOf(1)) { path ->
        val registry = OwnedIoRegistry("strict-test"); val r = Reader(path, registry)
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        r.openGate = { entered.complete(Unit); release.await() }
        val caller = Caller(); var captured: OwnedStrictRead? = null
        val opening = async(caller) { r.open { captured = it } }
        caller.next().run(); entered.await(); release.complete(Unit)
        val delivery = caller.next(); assertEquals(StrictReadState.OPEN, r.snapshot().state)
        opening.cancel(); delivery.run(); while (!opening.isCompleted) caller.next().run()
        try { opening.await(); fail("Cancelled ready opening delivered") } catch (_: CancellationException) {}
        assertSame(r, captured); assertFalse(r.channels.single().isOpen)
        assertEquals(StrictReadState.CLOSED, r.snapshot().state); assertTrue(registry.inspectOwnedIo().ok().entries.isEmpty())
    } }
    @Test fun actualReadCapacityIsSimultaneousAndSettledOwnersAllowLaterAllocations() = runBlocking { fixture(byteArrayOf(1)) { path ->
        val registry = OwnedIoRegistry("strict-test"); val readers = mutableListOf<Reader>()
        try {
            repeat(32) { readers += Reader(path, registry).also { it.open {}.ok() } }
            assertTrue(registry.reserve(OwnedIoOperation.READ) is Outcome.Failed)
            assertEquals(32, registry.inspectOwnedIo().ok().entries.size)
            for (r in readers) r.closeAndJoin().ok()
            repeat(33) { Reader(path, registry).also { it.open {}.ok(); it.closeAndJoin().ok() } }
            assertTrue(registry.inspectOwnedIo().ok().entries.isEmpty())
            assertTrue(readers.all { !it.channels.single().isOpen })
        } finally { readers.forEach { it.externalTestCleanup() } }
    } }
}
