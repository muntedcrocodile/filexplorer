package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class OwnedPrivateSeekableTest {
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error(failure.message) }
    private suspend fun fixture(action: suspend (PrivateContentProducer, PrivateIoGate) -> Unit) {
        val root = Files.createTempDirectory("private-seek-"); var opening: PrivateIoGateOpening? = null
        try {
            val gate = PrivateIoGate.open { opening = it }; val member = gate.enrollRoot(root) {}
            val owner = member.claimFile("owner.lock", PrivateIoFilePurpose.OWNER_LOCK) {}
            val actual = Any(); val context = gate.initializeEvidence {}
            val namespace = PrivateContentNamespace.openArchive(member, member.bindStore(owner, actual), actual, context) {}
            val producer = namespace.createArchiveOutput("output", 10000, 100000) {}
            action(producer, gate); producer.freezeAndJoin().ok(); gate.closeAndJoin().ok()
        } finally { opening?.closeAndJoin(); Files.deleteIfExists(root.resolve("output")); Files.deleteIfExists(root.resolve("owner.lock")); Files.delete(root) }
    }
    private fun bounds(bytes: Long = 10000) = PrivateSeekBounds(bytes, 1000, 100, System.nanoTime() + 10000000000L)
    @Test fun actualSeekReadsAndZipCodecUseOwnedAliasWithoutFilePath() = runBlocking { fixture { producer, _ ->
        val encoded = java.io.ByteArrayOutputStream()
        ZipOutputStream(encoded).use { zip -> zip.putNextEntry(ZipEntry("界.txt")); zip.write("real codec bytes".toByteArray()); zip.closeEntry() }
        producer.write(encoded.toByteArray()); val seal = producer.seal()
        var owner: OwnedPrivateSeekable? = null
        producer.openBorrowedSeekable(bounds()) { owner = it }.ok()
        owner!!.io { channel ->
            val b = ByteBuffer.allocate(2); assertEquals(2, channel.read(b)); assertEquals('P'.code.toByte(), b.array()[0])
            channel.position(0)
            ZipInputStream(Channels.newInputStream(channel)).use { zip ->
                assertEquals("界.txt", zip.nextEntry.name); assertEquals("real codec bytes", String(zip.readBytes(), Charsets.UTF_8))
            } // closes alias only, real owner retained.
        }
        assertEquals(PrivateSeekState.OPEN, owner!!.snapshot().state)
        val receipt = owner!!.finish().ok(); assertEquals(seal.source, receipt.source)
        assertTrue(receipt.observedBytes > 0 && receipt.readCalls > 0); assertEquals(1L, receipt.seeks)
        producer.settleBorrowedSeekable(owner!!).ok()
        assertEquals(PrivateSeekState.CLOSED, owner!!.snapshot().state)
    } }
    @Test fun selfAndProducerRetirementRefuseBeforeEffectsOnActualCodecThread() = runBlocking { fixture { producer, _ ->
        producer.write(byteArrayOf(1, 2, 3)); producer.seal()
        var owner: OwnedPrivateSeekable? = null
        producer.openBorrowedSeekable(bounds()) { owner = it }.ok()
        owner!!.io { channel ->
            runBlocking {
                assertTrue(owner!!.closeAndJoin() is Outcome.Failed)
                assertTrue(producer.freezeAndJoin() is Outcome.Failed)
            }
            assertEquals(1, channel.read(ByteBuffer.allocate(1)))
        }
        assertEquals(PrivateContentProducerState.SEALED, producer.state())
        producer.freezeAndJoin().ok(); assertEquals(PrivateSeekState.CLOSED, owner!!.snapshot().state)
    } }
    @Test fun actualCodecWorkCheckpointObservesProducerAbortAndJoins() = runBlocking { fixture { producer, _ ->
        producer.write(byteArrayOf(1)); producer.seal()
        var owner: OwnedPrivateSeekable? = null
        producer.openBorrowedSeekable(bounds()) { owner = it }.ok()
        val entered = java.util.concurrent.CountDownLatch(1)
        val decoder = async(Dispatchers.IO) {
            owner!!.io { _ -> entered.countDown(); while (true) { owner!!.checkpoint(); Thread.yield() } }
        }
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        producer.freezeAndJoin().ok()
        try { decoder.await(); fail() } catch (_: CancellationException) {}
        assertTrue(decoder.isCompleted); assertEquals(PrivateSeekState.CLOSED, owner!!.snapshot().state)
    } }
    @Test fun frozenDeadlineAndByteAllowanceNeverResetAcrossIoCalls() = runBlocking { fixture { producer, _ ->
        producer.write(byteArrayOf(1, 2, 3)); producer.seal()
        var owner: OwnedPrivateSeekable? = null
        producer.openBorrowedSeekable(bounds(2)) { owner = it }.ok()
        assertEquals(2, owner!!.io { it.read(ByteBuffer.allocate(8)) })
        try { owner!!.io { it.read(ByteBuffer.allocate(1)) }; fail() } catch (_: java.io.IOException) {}
        assertEquals(2L, owner!!.snapshot().observedBytes); assertEquals(1L, owner!!.snapshot().readCalls)
        producer.settleBorrowedSeekable(owner!!).ok()
    } }
}
