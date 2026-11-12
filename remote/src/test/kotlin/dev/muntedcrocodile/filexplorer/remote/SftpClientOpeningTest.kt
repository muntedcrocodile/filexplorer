// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Actual unconnected sockets/state/SSHJ clients; no network/authentication proof.
 * Reflection is TEST ONLY to retrieve the existing unchanged private state; the future
 * first-init capture hook is deliberately not installed by this checkpoint. */
class SftpClientOpeningTest {
    private class Socket(private val fault: String? = null): OwnedSshSocket() {
        val attempts = AtomicInteger()
        override fun closeNativeSocket() {
            attempts.incrementAndGet()
            if (fault == "before") throw IOException("Test pre-close fault")
            super.closeNativeSocket()
            if (fault == "after") throw IOException("Test post-close fault")
        }
        fun teardown() = super.closeNativeSocket()
    }
    private fun profile(): SftpProfile {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { it.writeInt(11); it.writeBytes("ssh-ed25519"); it.writeInt(32); it.write(ByteArray(32)) }
        val key = SftpHostKey.fromOpenSshPublicKey("ssh-ed25519 " + Base64.getEncoder().encodeToString(bytes.toByteArray()))
        return SftpProfile(RemoteEndpoint(EndpointId("opening-test"), RemoteProtocol.SFTP, "example.invalid", 22),
            "fixture", listOf(key), SftpCredentials { error("No credentials") }, 1000)
    }
    private fun state(c: SftpConnection): SftpOwnedState {
        val mode = SftpConnection::class.java.getDeclaredField("mode").also { it.isAccessible = true }.get(c)
        return checkNotNull(mode.javaClass.superclass).getDeclaredField("state").also { it.isAccessible = true }.get(mode) as SftpOwnedState
    }
    @Test fun capacityBeforeAllocationAndUnknownNeverEvicts() = runBlocking<Unit> {
        val registry = SftpClientOpenings(1); val opening = registry.reserve()
        opening.beginAcquisition()
        val primary = CancellationException("Original fixture cancellation")
        opening.constructionFailed(primary)
        assertSame(primary, opening.primaryFailure())
        assertEquals(SftpClientOpening.Phase.HELD, opening.awaitRetirement().phase)
        repeat(2) {
            try { registry.reserve(); fail("Capacity") } catch (_: IOException) {}
            try { registry.retire(opening); fail("Unknown cannot retire") } catch (_: IllegalStateException) {}
        }
        assertEquals(1, registry.inspect().size)
    }
    @Test fun noAllocationCloseFreesOnlyActualMember() = runBlocking<Unit> {
        val registry = SftpClientOpenings(1); val opening = registry.reserve()
        assertEquals(SftpClientOpening.Phase.RETIRED, opening.awaitRetirement().phase)
        try { registry.retire(SftpClientOpening()); fail("Foreign") } catch (_: IllegalStateException) {}
        registry.retire(opening); assertEquals(0, registry.inspect().size)
        registry.reserve()
    }
    @Test fun socketOnlyFaultsStayStickyEvenAfterNativeClose() = runBlocking<Unit> {
        for (fault in listOf(null, "before", "after")) {
            val socket = Socket(fault); val registry = SftpClientOpenings(1); val opening = registry.reserve()
            try {
                opening.beginAcquisition(); opening.captureSocket(socket)
                val original = IOException("Test state allocation failure")
                opening.constructionFailed(original)
                val facts = withTimeout(3000) { opening.awaitRetirement() }
                assertEquals(SftpClientOpening.Phase.HELD, facts.phase)
                assertEquals(if (fault == null) OwnedSshSocket.RawClose.CONFIRMED else OwnedSshSocket.RawClose.FAILED, facts.rawClose)
                repeat(2) { opening.requestClose(); opening.awaitRetirement() }
                assertEquals(1, socket.attempts.get()); assertSame(original, opening.primaryFailure())
                assertEquals(1, registry.inspect().size)
            } finally { socket.teardown() }
        }
    }
    @Test fun closeDuringConstructionRevokesImmediatelyButWaitsForActualProducer() = runBlocking<Unit> {
        val opening = SftpClientOpenings(1).reserve(); val socket = Socket(); val state = SftpOwnedState(socket)
        try {
            opening.beginAcquisition(); opening.captureSocket(socket); opening.requestClose()
            assertTrue(socket.outputRevoked()); assertEquals(0, socket.attempts.get())
            val waiting = async { opening.awaitRetirement() }
            yield(); assertFalse(waiting.isCompleted)
            waiting.cancelAndJoin() // no producer cancellation / loss of owned refs
            opening.captureState(state)
            state.constructionFailed({}, {})
            opening.constructionFailed(IOException("Test before client capture"))
            val result = withTimeout(3000) { opening.awaitRetirement() }
            assertEquals(SftpClientOpening.Phase.HELD, result.phase)
            assertTrue(result.local!!.retired) // state alone cannot prove partial constructor cleanup
            assertEquals(1, socket.attempts.get())
        } finally { socket.teardown() }
    }
    @Test fun partialClientCapturedBeforeThrowingConsumerNeverDisappears() = runBlocking<Unit> {
        val socket = Socket(); val custody = SftpOwnedCustody(1, { socket }, { _, _ -> })
        val c = SftpConnection.owned(profile(), {}, custody); val opening = SftpClientOpenings(1).reserve()
        try {
            opening.beginAcquisition(); opening.captureSocket(socket); opening.captureState(state(c)); opening.captureConnection(c)
            val original = CancellationException("Consumer cancellation")
            // Models the exact proposed pre-consumer boundary; NOT a constructor hook proof.
            try { throw original } catch (failure: CancellationException) { opening.constructionFailed(failure) }
            val result = withTimeout(3000) { opening.awaitRetirement() }
            assertTrue(result.clientCaptured); assertTrue(result.local!!.retired)
            assertEquals(SftpClientOpening.Phase.HELD, result.phase); assertSame(original, opening.primaryFailure())
        } finally { withTimeout(3000) { c.awaitLocalRetirement() }; socket.teardown() }
    }
    @Test fun returnedClientRetirementWaitsForActualReleaseCallback() = runBlocking<Unit> {
        val socket = Socket(); val entered = CountDownLatch(1); val proceed = CountDownLatch(1)
        val custody = SftpOwnedCustody(1, { socket }, { _, _ -> })
        val c = SftpConnection.owned(profile(), { entered.countDown(); check(proceed.await(4, TimeUnit.SECONDS)) }, custody)
        val registry = SftpClientOpenings(1); val opening = registry.reserve()
        opening.beginAcquisition(); opening.captureSocket(socket); opening.captureState(state(c)); opening.captureConnection(c)
        opening.constructorReturned(c)
        val waiting = async { opening.awaitRetirement() }
        try {
            withContext(Dispatchers.IO) { check(entered.await(2, TimeUnit.SECONDS)) }
            assertFalse(waiting.isCompleted); assertEquals(1, registry.inspect().size)
            try { registry.retire(opening); fail("Callback still active") } catch (_: IllegalStateException) {}
            proceed.countDown()
            assertEquals(SftpClientOpening.Phase.RETIRED, withTimeout(3000) { waiting.await() }.phase)
            registry.retire(opening); assertTrue(registry.inspect().isEmpty()); assertEquals(1, socket.attempts.get())
        } finally { proceed.countDown(); withTimeout(3000) { c.awaitLocalRetirement() }; socket.teardown() }
    }
    @Test fun failedActualReleaseCannotBeUpgradedByRepeatedCloseOrWait() = runBlocking<Unit> {
        val socket = Socket(); val releases = AtomicInteger()
        val custody = SftpOwnedCustody(1, { socket }, { _, _ -> })
        val c = SftpConnection.owned(profile(), { releases.incrementAndGet(); throw IOException("Test callback fault") }, custody)
        val registry = SftpClientOpenings(1); val opening = registry.reserve()
        opening.beginAcquisition(); opening.captureSocket(socket); opening.captureState(state(c)); opening.captureConnection(c)
        opening.constructorReturned(c)
        try {
            repeat(3) {
                val facts = withTimeout(3000) { opening.awaitRetirement() }
                assertEquals(SftpClientOpening.Phase.HELD, facts.phase)
                assertEquals(OwnedSshSocket.RawClose.CONFIRMED, facts.rawClose)
                assertFalse(facts.local!!.retired)
                assertEquals(1, registry.inspect().size)
            }
            assertEquals(1, releases.get()); assertEquals(1, socket.attempts.get())
            assertSame(c, custody.connections().single())
        } finally { socket.teardown() }
    }

}
