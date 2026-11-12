package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.time.Instant

class ApplicationIoCustodyTest {
    private fun <T> Outcome<T>.ok() = (this as Outcome.Success).value
    private class Backend : StorageBackend by LocalStorageBackend(), OwnedIoInspection {
        override val id = "actual-host-io"
        val registry = OwnedIoRegistry(id)
        override fun inspectOwnedIo(limit: Int) = registry.inspectOwnedIo(limit)
    }
    private inner class Reader(val file: Path, val backend: Backend, val failClose: Boolean = false) :
        OwnedObservedReadOwner(ObservedReadRequest(ObservedPathSource(Location.Local(AbsolutePath(file.toString())),
            PathObservation(file.fileName.toString(), ObjectEvidence(null, null), EntryMetadata(type = Metadata.Reported(EntryType.REGULAR_FILE)))), Instant.EPOCH, 64),
            backend.id, backend.registry, backend.registry.reserve(OwnedIoOperation.READ).ok()) {
        var channel: FileChannel? = null; var closes = 0
        private fun entry() = DirectoryEntry(Location.Local(AbsolutePath(file.toString())), file.fileName.toString(),
            EntryMetadata(type = Metadata.Reported(EntryType.REGULAR_FILE)), ObjectEvidence(null, null))
        override suspend fun acquire(): DirectoryEntry { channel = FileChannel.open(file, StandardOpenOption.READ); return entry() }
        override suspend fun readActual(buffer: ByteArray, length: Int) = channel!!.read(ByteBuffer.wrap(buffer, 0, length))
        override suspend fun inspectAfter() = entry()
        override fun abortActual() { }
        override suspend fun closeActualAndJoin() { closes++; if (failClose) throw java.io.IOException("Injected actual channel close failure"); channel?.close() }
    }
    @Test fun actualFailedCloseRemainsInspectableAndCannotReleaseOriginalBackend() = runBlocking {
        val file = Files.createTempFile("application-owned-io-", ".bin"); Files.write(file, byteArrayOf(1, 2, 3))
        val backend = Backend(); val custody = ApplicationIoCustody(); val lease = custody.reserve().ok()
        custody.capture(lease, listOf(backend)); val reader = Reader(file, backend, failClose = true)
        try {
            reader.open { }.ok(); assertEquals(3, reader.read(ByteArray(8)))
            assertTrue(reader.closeAndJoin() is Outcome.Failed)
            val facts = custody.inspect().ok(); assertEquals(lease.generation, facts.generation)
            val actual = facts.entries.single(); assertEquals(reader.id, actual.read!!.id); assertEquals(ObservedReadState.CLOSE_FAILED, actual.phase)
            assertTrue(reader.channel!!.isOpen); assertTrue(custody.releaseIfEmpty(lease) is Outcome.Failed)
            assertTrue(custody.reserve() is Outcome.Failed); assertTrue(reader.closeAndJoin() is Outcome.Failed)
            assertEquals(1, reader.closes); assertEquals(reader.id, custody.inspect().ok().entries.single().read!!.id)
        } finally { reader.channel?.close(); Files.delete(file) } // Test-only disposal never changes the retained failure facts.
    }
    @Test fun actualHealthyClosureReleasesOneGenerationAndStaleLeaseCannotReleaseAnother() = runBlocking {
        val file = Files.createTempFile("application-owned-healthy-", ".bin")
        val backend = Backend(); val custody = ApplicationIoCustody(); val lease = custody.reserve().ok()
        custody.capture(lease, listOf(backend)); val reader = Reader(file, backend)
        try {
            reader.open { }.ok(); assertEquals(-1, reader.read(ByteArray(1))); reader.finish().ok(); reader.closeAndJoin().ok()
            custody.releaseIfEmpty(lease).ok(); assertFalse(custody.holdsOwner()); assertNull(custody.inspect().ok().generation)
            val next = custody.reserve().ok(); custody.capture(next, listOf(backend))
            assertNotEquals(lease.generation, next.generation); assertTrue(custody.releaseIfEmpty(lease) is Outcome.Failed)
            assertEquals(next.generation, custody.inspect().ok().generation); custody.releaseIfEmpty(next).ok()
        } finally { reader.channel?.close(); Files.delete(file) }
    }
    @Test fun incompleteBackendCaptureNeverDropsActualInstancesOrReportsEmptySuccess() {
        val custody = ApplicationIoCustody(); val lease = custody.reserve().ok(); val backend = Backend()
        try { custody.capture(lease, List(17) { backend }); fail() } catch (_: IllegalArgumentException) { }
        assertTrue(custody.inspect() is Outcome.Failed); assertTrue(custody.releaseIfEmpty(lease) is Outcome.Failed)
        assertTrue(custody.holdsOwner()); assertTrue(custody.reserve() is Outcome.Failed)
    }
    @Test fun boundedFactsDoNotHideOtherActualOwnersOrGrantClosure() {
        val backend = Backend(); val custody = ApplicationIoCustody(); val lease = custody.reserve().ok(); custody.capture(lease, listOf(backend))
        repeat(2) { backend.registry.reserve(OwnedIoOperation.READ).ok() }
        val limited = custody.inspect(1).ok(); assertEquals(1, limited.entries.size); assertTrue(limited.truncated)
        assertEquals(2, custody.inspect(1000).ok().entries.size); assertTrue(custody.releaseIfEmpty(lease) is Outcome.Failed)
        assertTrue(custody.inspect(0) is Outcome.Failed); assertTrue(custody.inspect(1001) is Outcome.Failed)
    }
}
