package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Real host UID mismatch refusal only; no UID/chroot/mount spoof or positive Android claim. */
class AndroidRootBootstrapTest {
    @Test fun actualOpeningRetainedAndForeignUidRefusesBeforeRootFactory() = runBlocking {
        var gateOpening: PrivateIoGateOpening? = null
        var rootOpening: PrivateIoAndroidRootOpening? = null
        try {
            val gate = PrivateIoGate.open { gateOpening = it }
            try {
                gate.enrollAndroidApplicationRoot("dev.test.fixture", Int.MAX_VALUE, "/data/user/21474/dev.test.fixture") { rootOpening = it }
                fail("Foreign OS uid must never bootstrap")
            } catch (failure: StorageFailure) { assertEquals(FailureCode.DENIED, failure.failure.code) }
            assertNotNull(rootOpening); assertEquals(PrivateIoGatePhase.DENY_ALL, rootOpening!!.snapshot().phase)
            assertTrue(rootOpening!!.closeAndJoin() is Outcome.Success)
            assertEquals(PrivateIoGatePhase.CLOSED, gateOpening!!.snapshot().phase)
        } finally { gateOpening?.closeAndJoin() }
    }
    @Test fun callerCallbackCancellationLeavesActualRootOpeningWithoutAcquisition() = runBlocking {
        var gateOpening: PrivateIoGateOpening? = null
        var rootOpening: PrivateIoAndroidRootOpening? = null
        val cancel = java.util.concurrent.CancellationException("controlled bootstrap consumer")
        try {
            val gate = PrivateIoGate.open { gateOpening = it }
            try {
                gate.enrollAndroidApplicationRoot("dev.test.fixture", Int.MAX_VALUE, "/data/user/21474/dev.test.fixture") { rootOpening = it; throw cancel }
                fail()
            } catch (primary: java.util.concurrent.CancellationException) { assertSame(cancel, primary) }
            assertNotNull(rootOpening); assertTrue(rootOpening!!.closeAndJoin() is Outcome.Success)
        } finally { gateOpening?.closeAndJoin() }
    }
}
