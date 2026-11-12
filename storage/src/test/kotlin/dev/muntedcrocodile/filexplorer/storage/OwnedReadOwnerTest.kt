package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class OwnedReadOwnerTest {
    private fun <T> Outcome<T>.ok(): T = (this as Outcome.Success).value
    private fun entry(path: Path): DirectoryEntry {
        val a = Files.readAttributes(path, BasicFileAttributes::class.java)
        val size = Metadata.Reported(a.size()); val modified = Metadata.Reported(a.lastModifiedTime().toInstant())
        return DirectoryEntry(Location.Local(AbsolutePath(path.toString())), path.fileName.toString(),
            EntryMetadata(type = Metadata.Reported(EntryType.REGULAR_FILE), sizeBytes = size, modified = modified), ObjectEvidence(null, null, size, modified))
    }
    private inner class Reader(val path: Path, val registry: OwnedIoRegistry, cap: Long = 100,
        val opened: (() -> Unit)? = null) : OwnedObservedReadOwner(
        ObservedReadRequest(ObservedPathSource(entry(path).location, PathObservation.from(entry(path))), Instant.EPOCH, cap),
        "actual-test", registry, registry.reserve(OwnedIoOperation.READ).ok()) {
        var fd: FileChannel? = null; var failClose = false; var countOverride: Int? = null; var actualReads = 0; var closes = 0
        override suspend fun acquire(): DirectoryEntry {
            fd = FileChannel.open(path, StandardOpenOption.READ); opened?.invoke(); return entry(path)
        }
        override suspend fun readActual(buffer: ByteArray, length: Int): Int { actualReads++; return countOverride ?: fd!!.read(ByteBuffer.wrap(buffer, 0, length)) }
        override suspend fun inspectAfter() = entry(path)
        override fun abortActual() { }
        override suspend fun closeActualAndJoin() { closes++; if (failClose) throw java.io.IOException("Injected actual close refusal"); fd?.close() }
    }
    @Test fun actualBytesEofAndZeroApiReadHaveExactCountersAndHealthyRelease() = runBlocking {
        val file = Files.createTempFile("owned-read-", ".bin"); Files.write(file, byteArrayOf(1, 2, 3))
        try {
            val registry = OwnedIoRegistry("actual-test"); val r = Reader(file, registry); var captured: OwnedObservedRead? = null
            r.open { captured = it; assertEquals(ObservedReadState.OPENING, it.snapshot().state); assertNull(r.fd) }.ok()
            assertSame(r, captured)
            val buffer = ByteArray(8) { 42 }; assertEquals(0, r.read(buffer, 0, 0)); assertEquals(0L, r.snapshot().readCalls)
            assertEquals(3, r.read(buffer, 2, 4)); assertEquals(42.toByte(), buffer[0]); assertEquals(42.toByte(), buffer.last())
            assertEquals(-1, r.read(buffer)); val receipt = r.finish().ok()
            assertEquals(3L, receipt.observedBytes); assertEquals(2L, receipt.readCalls); assertTrue(receipt.eofObserved)
            assertTrue(ObservedReadCheck.READ_ACCESS_TIME_MAY_CHANGE in receipt.checks)
            r.closeAndJoin().ok(); r.closeAndJoin().ok(); assertEquals(1, r.closes)
            assertTrue(registry.inspectOwnedIo().ok().entries.isEmpty())
        } finally { Files.delete(file) }
    }
    @Test fun emptyActualFileHasEofReadCallAndExhaustedCapNeverInventsEof() = runBlocking {
        val file = Files.createTempFile("owned-empty-", ".bin")
        try {
            val registry = OwnedIoRegistry("actual-test"); val empty = Reader(file, registry)
            empty.open { }.ok(); assertEquals(-1, empty.read(ByteArray(1))); assertEquals(1L, empty.finish().ok().readCalls); empty.closeAndJoin().ok()
            Files.write(file, byteArrayOf(4)); val r = Reader(file, registry, 1); r.open { }.ok(); assertEquals(1, r.read(ByteArray(2)))
            try { r.read(ByteArray(1)); fail() } catch (_: java.io.IOException) { }
            assertFalse(r.finish().ok().eofObserved); assertEquals(1, r.actualReads); r.closeAndJoin().ok()
        } finally { Files.delete(file) }
    }
    @Test fun cancellationWaitsActualOpeningAndFailedCloseIsPubliclyDiscoverableSticky() = runBlocking {
        val file = Files.createTempFile("owned-cancel-", ".bin"); val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val registry = OwnedIoRegistry("actual-test"); val r = Reader(file, registry, opened = { entered.countDown(); release.await(5, TimeUnit.SECONDS) }); r.failClose = true
        try {
            val call = launch(Dispatchers.Default) { r.open { } }
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) }); call.cancel(); delay(20); assertFalse(call.isCompleted)
            release.countDown(); call.join(); assertTrue(call.isCancelled)
            val fact = registry.inspectOwnedIo().ok().entries.single(); assertEquals(r.id, fact.read!!.id); assertEquals(ObservedReadState.CLOSE_FAILED, fact.phase)
            assertTrue(r.closeAndJoin() is Outcome.Failed); assertEquals(1, r.closes); assertTrue(r.fd!!.isOpen)
        } finally { release.countDown(); r.fd?.close(); Files.delete(file) } // Test-only external disposal; holder remains honestly failed.
    }
    @Test fun invalidCountsPoisonWithoutBufferCopyOrRetryAndChangedSourceFailsFinish() = runBlocking {
        val file = Files.createTempFile("owned-count-", ".bin"); Files.writeString(file, "original")
        try {
            for (count in listOf(-2, 0, 100)) {
                val r = Reader(file, OwnedIoRegistry("actual-test")); r.open { }.ok(); r.countOverride = count
                val buffer = ByteArray(4) { 42 }; try { r.read(buffer); fail() } catch (_: Exception) { }
                assertArrayEquals(ByteArray(4) { 42 }, buffer); assertEquals(0L, r.snapshot().observedBytes)
                try { r.read(buffer); fail() } catch (_: Exception) { }; assertEquals(1, r.actualReads); assertTrue(r.finish() is Outcome.Failed); r.closeAndJoin().ok()
            }
            val r = Reader(file, OwnedIoRegistry("actual-test")); r.open { }.ok(); Files.writeString(file, "changed-size")
            assertEquals(FailureCode.CHANGED, (r.finish() as Outcome.Failed).failure.code); r.closeAndJoin().ok()
        } finally { Files.delete(file) }
    }
    @Test fun capacityAndBoundedInspectionNeverEvictUnknownReservations() {
        val registry = OwnedIoRegistry("actual-test")
        repeat(32) { registry.reserve(OwnedIoOperation.READ).ok() }
        assertTrue(registry.reserve(OwnedIoOperation.READ) is Outcome.Failed)
        repeat(16) { registry.reserve(OwnedIoOperation.WRITER_PREFLIGHT).ok() }
        repeat(16) { registry.reserve(OwnedIoOperation.OTHER).ok() }
        assertTrue(registry.reserve(OwnedIoOperation.OTHER) is Outcome.Failed)
        val limited = registry.inspectOwnedIo(2).ok(); assertEquals(2, limited.entries.size); assertTrue(limited.truncated)
        assertEquals(64, registry.inspectOwnedIo(1000).ok().entries.size)
        assertTrue(registry.inspectOwnedIo(0) is Outcome.Failed)
    }
    @Test fun captureFailureBeforeAcquisitionClosesWithoutOpeningAndFinishWithoutReadsHasNoAtimeExclusion() = runBlocking {
        val file = Files.createTempFile("owned-capture-", ".bin")
        try {
            val registry = OwnedIoRegistry("actual-test"); val r = Reader(file, registry)
            assertTrue(r.open { throw java.io.IOException("Actual capture rejected") } is Outcome.Failed)
            assertNull(r.fd); assertEquals(ObservedReadState.CLOSED, r.snapshot().state); assertTrue(registry.inspectOwnedIo().ok().entries.isEmpty())
            val active = Reader(file, registry); active.open { }.ok(); val receipt = active.finish().ok()
            assertEquals(0L, receipt.readCalls); assertFalse(receipt.eofObserved)
            assertFalse(ObservedReadCheck.READ_ACCESS_TIME_MAY_CHANGE in receipt.checks); active.closeAndJoin().ok()
        } finally { Files.delete(file) }
    }

    @Test fun actualEofRemainsTerminalWhenExternalFileGrowsWithoutAnotherUnderlyingRead() = runBlocking {
        val file = Files.createTempFile("owned-terminal-eof-", ".bin")
        try {
            val r = Reader(file, OwnedIoRegistry("actual-test")); r.open { }.ok()
            assertEquals(-1, r.read(ByteArray(4))); assertEquals(1, r.actualReads)
            Files.writeString(file, "new external bytes")
            repeat(2) { assertEquals(-1, r.read(ByteArray(4))) }
            assertEquals(1, r.actualReads); assertEquals(1L, r.snapshot().readCalls); assertTrue(r.snapshot().eofObserved)
            assertEquals(FailureCode.CHANGED, (r.finish() as Outcome.Failed).failure.code)
            r.closeAndJoin().ok()
        } finally { Files.delete(file) }
    }

}
