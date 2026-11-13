package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.channels.Channels
import java.nio.file.Files
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/** Actual JDK ZIP/owned native input. Controlled closer faults, NOT kernel failures. */
class PrivateCodecCleanupTest {
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error(failure.message) }
    private suspend fun fixture(action: suspend (PrivateContentProducer) -> Unit) {
        val root = Files.createTempDirectory("owned-codec-cleanup-")
        val gate = PrivateIoGate.open {}; val member = gate.enrollRoot(root) {}
        val lock = member.claimFile("owner.lock", PrivateIoFilePurpose.OWNER_LOCK) {}
        val actual = Any(); val context = gate.initializeEvidence {}
        val namespace = PrivateContentNamespace.openArchive(member, member.bindStore(lock, actual), actual, context) {}
        val producer = namespace.createArchiveOutput("output", 10000, 100000) {}
        val encoded = java.io.ByteArrayOutputStream()
        ZipOutputStream(encoded).use { it.putNextEntry(ZipEntry("entry")); it.write(byteArrayOf(1, 2)); it.closeEntry() }
        producer.write(encoded.toByteArray()); producer.seal()
        try { action(producer) } finally {
            // Exact fixture teardown only, NEVER an upgrade of logical failed ownership.
            for (resource in listOf(producer.resource, lock.resource, member.resource)) {
                val result = NativePrivateIo.closeSlot0(resource.token)
                assertTrue(result == 0 || result == 9)
            }
            assertEquals(0, NativePrivateIo.closeGate0(gate.nativeId))
            Files.delete(root.resolve("output")); Files.delete(root.resolve("owner.lock")); Files.delete(root)
        }
    }
    private fun bounds() = PrivateSeekBounds(10000, 1000, 100, System.nanoTime() + 10000000000L)
    private class Caller : CoroutineDispatcher() {
        private val queue = LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { queue.put(block) }
        fun next() = queue.poll(5, TimeUnit.SECONDS) ?: error("Controlled codec delivery absent")
    }
    @Test fun cancelledCodecReturnRetainsCapturedZipUntilActualCloseOnlyCleanup() = runBlocking { fixture { producer ->
        lateinit var owner: OwnedPrivateSeekable
        producer.openBorrowedSeekable(bounds()) { owner = it }.ok()
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val caller = Caller(); var closes = 0; var readRefused = false
        val decoding = async(caller) {
            owner.io { channel ->
                val ticket = owner.beginCodecAcquisition()
                val zip = ZipInputStream(Channels.newInputStream(channel))
                ticket.capture(zip) {
                    closes++
                    try { channel.size(); fail("Cleanup retained data authority") }
                    catch (_: java.io.IOException) { readRefused = true }
                    zip.close()
                }
                assertEquals("entry", zip.nextEntry.name)
                entered.countDown(); check(release.await(5, TimeUnit.SECONDS))
                zip
            }
        }
        try {
            caller.next().run() // Actual IO is blocked until this initial dispatch returns.
            assertTrue(entered.await(5, TimeUnit.SECONDS)); release.countDown()
            val delivery = caller.next(); decoding.cancel(); delivery.run()
            while (!decoding.isCompleted) caller.next().run()
            try { decoding.await(); fail("Cancelled codec delivered") } catch (_: CancellationException) {}
            assertEquals(0, closes)
            owner.closeAndJoin().ok(); assertEquals(1, closes); assertTrue(readRefused)
            producer.freezeAndJoin().ok()
        } finally { release.countDown() }
    } }
    @Test fun abortRunsActualZipCloserOnceOnOwnedCloseOnlyCleanup() = runBlocking { fixture { producer ->
        var owner: OwnedPrivateSeekable? = null; var closes = 0
        producer.openBorrowedSeekable(bounds()) { owner = it }.ok()
        owner!!.io { channel ->
            val ticket = owner!!.beginCodecAcquisition()
            val zip = ZipInputStream(Channels.newInputStream(channel))
            ticket.capture(zip) { closes++; zip.close() }
            assertEquals("entry", zip.nextEntry.name)
        }
        owner!!.abort(); owner!!.closeAndJoin().ok()
        assertEquals(1, closes); owner!!.closeAndJoin().ok(); assertEquals(1, closes)
        producer.freezeAndJoin().ok()
    } }
    @Test fun normalTicketCloseAcknowledgesActualCodecWithoutSecondClose() = runBlocking { fixture { producer ->
        var owner: OwnedPrivateSeekable? = null; var closes = 0
        producer.openBorrowedSeekable(bounds()) { owner = it }.ok()
        owner!!.io { channel ->
            val ticket = owner!!.beginCodecAcquisition(); val zip = ZipInputStream(Channels.newInputStream(channel))
            ticket.capture(zip) { closes++; zip.close() }; zip.nextEntry; ticket.closeCaptured()
        }
        owner!!.finish().ok(); producer.settleBorrowedSeekable(owner!!).ok()
        assertEquals(1, closes); producer.freezeAndJoin().ok()
    } }
    @Test fun opaqueConstructorClaimNeverTurnsAbsenceIntoSuccessfulClosure() = runBlocking { fixture { producer ->
        var owner: OwnedPrivateSeekable? = null
        producer.openBorrowedSeekable(bounds()) { owner = it }.ok()
        try { owner!!.io { owner!!.beginCodecAcquisition(); throw java.io.IOException("Opaque builder failed") }; fail() }
        catch (_: java.io.IOException) {}
        assertTrue(owner!!.closeAndJoin() is Outcome.Failed)
        assertEquals(PrivateSeekState.CLOSE_FAILED, owner!!.snapshot().state)
        assertTrue(producer.freezeAndJoin() is Outcome.Failed)
        assertTrue(owner!!.closeAndJoin() is Outcome.Failed)
    } }
    @Test fun beforeAndAfterActualZipCloserFailuresRemainStickyWithoutRetry() = runBlocking {
        for (after in listOf(false, true)) fixture { producer ->
            var owner: OwnedPrivateSeekable? = null; var attempts = 0
            producer.openBorrowedSeekable(bounds()) { owner = it }.ok()
            owner!!.io { channel ->
                val ticket = owner!!.beginCodecAcquisition(); val zip = ZipInputStream(Channels.newInputStream(channel))
                ticket.capture(zip) {
                    attempts++
                    if (!after) throw java.io.IOException("Controlled BEFORE codec close")
                    zip.close(); throw java.io.IOException("Controlled AFTER codec close")
                }
                zip.nextEntry
            }
            assertTrue(owner!!.closeAndJoin() is Outcome.Failed); assertEquals(1, attempts)
            assertTrue(owner!!.closeAndJoin() is Outcome.Failed); assertEquals(1, attempts)
            assertTrue(producer.freezeAndJoin() is Outcome.Failed)
        }
    }
    @Test fun confirmedSequentialZipChildrenReclaimOnlyLiveCapacityAndTicketsStayConsumed() = runBlocking { fixture { producer ->
        lateinit var owner: OwnedPrivateSeekable; var closes = 0
        producer.openBorrowedSeekable(bounds()) { owner = it }.ok()
        owner.io { channel ->
            repeat(64) {
                channel.position(0)
                val ticket = owner.beginCodecAcquisition()
                // Child reference preserves the parent channel. Zip.close still
                // actually retires this child's Inflater and input reference.
                val ref = object : java.io.FilterInputStream(Channels.newInputStream(channel)) {
                    override fun close() { /* Borrow reference only, no parent FD authority. */ }
                }
                val zip = ZipInputStream(ref)
                ticket.capture(zip) { closes++; zip.close() }
                assertEquals("entry", zip.nextEntry.name)
                assertArrayEquals(byteArrayOf(1, 2), zip.readBytes())
                ticket.closeCaptured()
                try { ticket.capture(Any()) {}; fail("Retired ticket recaptured") } catch (_: IllegalArgumentException) {}
                try { ticket.closeCaptured(); fail("Retired ticket replayed") } catch (_: IllegalArgumentException) {}
            }
        }
        assertEquals(64, closes); assertTrue(owner.snapshot().observedBytes > 64)
        owner.finish().ok(); producer.settleBorrowedSeekable(owner).ok()
        assertEquals(64, closes); producer.freezeAndJoin().ok()
    } }
    @Test fun failedNormalCloserStaysAtCapacityAndNeverRetriesOrReclaimsUnknownClaims() = runBlocking { fixture { producer ->
        lateinit var owner: OwnedPrivateSeekable; var attempts = 0
        producer.openBorrowedSeekable(bounds()) { owner = it }.ok()
        owner.io {
            val failed = owner.beginCodecAcquisition()
            failed.capture(Any()) { attempts++; throw java.io.IOException("Controlled actual closer failure") }
            try { failed.closeCaptured(); fail() } catch (_: java.io.IOException) {}
            repeat(7) { owner.beginCodecAcquisition() } // Opaque, unfulfilled claims remain held.
            try { owner.beginCodecAcquisition(); fail("Unknown child capacity evicted") } catch (_: IllegalArgumentException) {}
        }
        assertTrue(owner.closeAndJoin() is Outcome.Failed); assertEquals(1, attempts)
        assertTrue(owner.closeAndJoin() is Outcome.Failed); assertEquals(1, attempts)
        assertTrue(producer.freezeAndJoin() is Outcome.Failed)
    } }
}
