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

/** Actual constructor hooks, unconnected sockets/state/SSHJ clients. No reflection,
 * network/authentication proof or public facts admission. */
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
    private val states = java.util.IdentityHashMap<SftpConnection, SftpOwnedState>()
    private fun state(c: SftpConnection) = checkNotNull(states[c])
    private fun create(custody: SftpOwnedCustody, released: (SftpConnection) -> Unit = {}): SftpConnection {
        val opening = SftpClientOpenings(1).reserve()
        return SftpConnection.owned(profile(), released, custody, opening, {},
            SftpOpeningHook { c, state, _ -> states[c] = state })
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
    @Test fun actualConstructorConsumerFaultOrCancellationHappensAfterCanonicalCapture() = runBlocking<Unit> {
        for (original in listOf(IOException("Consumer fault"), CancellationException("Consumer cancellation"))) {
            val socket = Socket(); val registry = SftpClientOpenings(1); val opening = registry.reserve()
            val custody = SftpOwnedCustody(1, { socket }, { _, _ -> })
            var actual: SftpConnection? = null
            try {
                try {
                    SftpConnection.owned(profile(), {}, custody, opening, { c ->
                        assertSame(actual, c)
                        assertSame(c, custody.connections().single())
                        assertTrue(opening.snapshot().clientCaptured)
                        // Other-thread inspection would deadlock if callbacks ran under holder/state locks.
                        java.util.concurrent.CompletableFuture.supplyAsync { registry.inspect() }.get(1, TimeUnit.SECONDS)
                        throw original
                    }, SftpOpeningHook { c, state, raw ->
                        actual = c
                        c.requireOpeningState(state, raw)
                        assertTrue(opening.snapshot().clientCaptured)
                        assertEquals(SftpLocalDisposition.Phase.OPEN, state.disposition().phase)
                        assertSame(c, custody.connections().single())
                    })
                    fail("Expected original")
                } catch (caught: Exception) { assertSame(original, caught) }
                val result = withTimeout(3000) { opening.awaitRetirement() }
                assertTrue(result.clientCaptured); assertFalse(result.constructorReturned)
                assertEquals(SftpClientOpening.Phase.HELD, result.phase)
                assertSame(original, opening.primaryFailure()); assertNotNull(actual)
                assertEquals(1, registry.inspect().size)
            } finally { socket.teardown() }
        }
    }
    @Test fun returnedClientRetirementWaitsForActualReleaseCallback() = runBlocking<Unit> {
        val socket = Socket(); val entered = CountDownLatch(1); val proceed = CountDownLatch(1)
        val custody = SftpOwnedCustody(1, { socket }, { _, _ -> })
        val c = create(custody) { entered.countDown(); check(proceed.await(4, TimeUnit.SECONDS)) }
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
        val c = create(custody) { releases.incrementAndGet(); throw IOException("Test callback fault") }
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

    @Test fun privateActualStateIdentityRefusesWrongClientStateSameSocketLegacyAndWrongSocket() = runBlocking<Unit> {
        val socketA = Socket(); val socketB = Socket()
        val a = create(SftpOwnedCustody(1, { socketA }, { _, _ -> }))
        val b = create(SftpOwnedCustody(1, { socketB }, { _, _ -> }))
        val legacy = SftpConnection(profile(), {})
        try {
            a.requireOpeningState(state(a), socketA)
            val cases = listOf(Triple(a, state(b), socketB),
                Triple(a, SftpOwnedState(socketA), socketA),
                Triple(legacy, state(a), socketA), Triple(a, state(a), socketB))
            for ((client, wrongState, raw) in cases) {
                try { client.requireOpeningState(wrongState, raw); fail("Wrong identity") }
                catch (_: IllegalStateException) {}
            }
            val opening = SftpClientOpenings(1).reserve()
            opening.beginAcquisition(); opening.captureSocket(socketB); opening.captureState(state(b))
            try { opening.captureConnection(a); fail("Wrong client admission") } catch (_: IllegalStateException) {}
            assertFalse(opening.snapshot().clientCaptured)
            opening.captureConnection(b) // refused peer did not poison legitimate capture
            opening.constructorReturned(b)
            assertEquals(SftpClientOpening.Phase.RETIRED, withTimeout(3000) { opening.awaitRetirement() }.phase)
        } finally {
            withTimeout(3000) { a.awaitLocalRetirement(); b.awaitLocalRetirement() }
            legacy.close(); socketA.teardown(); socketB.teardown()
        }
    }

    @Test fun typedCustodyFullIsNoAllocationButThrowingSocketProducerRemainsUnknown() = runBlocking<Unit> {
        val socket = Socket(); val allocations = AtomicInteger()
        val custody = SftpOwnedCustody(1, { allocations.incrementAndGet(); socket }, { _, _ -> })
        val first = SftpConnection.owned(profile(), {}, custody)
        val registry = SftpClientOpenings(1); val opening = registry.reserve()
        try {
            try { SftpConnection.owned(profile(), {}, custody, opening, {}); fail("Full") } catch (_: IOException) {}
            assertEquals(1,allocations.get())
            assertEquals(SftpClientOpening.Phase.RETIRED,opening.awaitRetirement().phase)
            registry.retire(opening); assertTrue(registry.inspect().isEmpty())
        } finally { withTimeout(3000) { first.awaitLocalRetirement() }; socket.teardown() }
        val unknown = registry.reserve(); val primary = CancellationException("Opaque socket allocation")
        val throwing = SftpOwnedCustody(1, { throw primary }, { _, _ -> })
        try { SftpConnection.owned(profile(), {}, throwing, unknown, {}); fail("Throw") }
        catch (caught: CancellationException) { assertSame(primary,caught) }
        assertSame(primary,unknown.primaryFailure())
        assertEquals(SftpClientOpening.Phase.HELD,unknown.awaitRetirement().phase)
        assertEquals(1,throwing.reservedCount()) // cannot release an unknown allocation
    }
    @Test fun newResourceModeStillWaitsForActualAdmittedCallBeforeLibraryCleanup() = runBlocking<Unit> {
        val socket = Socket(); val custody = SftpOwnedCustody(1, { socket }, { _, _ -> })
        val opening = SftpClientOpenings(1).reserve(); var state: SftpOwnedState? = null
        val c = SftpConnection.owned(profile(), {}, custody, opening, {}, SftpOpeningHook { _, s, _ -> state = s })
        val entered = CountDownLatch(1); val proceed = CountDownLatch(1)
        val call = async { c.io { entered.countDown(); check(proceed.await(4,TimeUnit.SECONDS)); 17 } }
        try {
            withContext(Dispatchers.IO) { check(entered.await(2,TimeUnit.SECONDS)) }
            val waiting = async { opening.awaitRetirement() }
            withTimeout(3000) { while (!socket.rawCloseConfirmed()) delay(5) }
            assertFalse(waiting.isCompleted); assertFalse(checkNotNull(state).resources!!.facts().fenced)
            proceed.countDown(); assertEquals(17,call.await())
            assertEquals(SftpClientOpening.Phase.RETIRED,withTimeout(3000) { waiting.await() }.phase)
        } finally { proceed.countDown(); call.cancelAndJoin(); withTimeout(3000) { c.awaitLocalRetirement() }; socket.teardown() }
    }

}
