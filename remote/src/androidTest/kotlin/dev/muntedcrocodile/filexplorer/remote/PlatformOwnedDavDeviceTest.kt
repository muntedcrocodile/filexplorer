package dev.muntedcrocodile.filexplorer.remote

import android.test.InstrumentationTestCase
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/** SOURCES/COMPILATION ONLY. No fixture/network/TLS handshake or device execution claimed. */
@Suppress("DEPRECATION")
class PlatformOwnedDavDeviceTest : InstrumentationTestCase() {
    fun testActualPlatformRawCloseIsAwaitedAndPublicShutdownIsOnlySignal() = runBlocking {
        val raw = OwnedDavSocket("example.invalid", 443, 1000)
        val owner = DavTlsCustody(raw)
        raw.shutdownOutput()
        assertTrue(owner.revoked())
        assertEquals(OwnedDavSocket.RawClose.CONFIRMED, raw.awaitRawClose())
        assertTrue(owner.awaitTlsCleanup()) // No TLS delegate ever allocated.
    }
    fun testAfterNativeCloseFailureIsStickyDespiteActualSocketClosedFlag() = runBlocking {
        val attempts = AtomicInteger()
        val raw = object : OwnedDavSocket("example.invalid", 443, 1000) {
            override fun closeNativeSocket() { attempts.incrementAndGet(); super.closeNativeSocket(); throw IOException("Injected after native close") }
        }
        val owner = DavTlsCustody(raw)
        repeat(2) { raw.close(); assertEquals(OwnedDavSocket.RawClose.FAILED, raw.awaitRawClose()); assertFalse(owner.awaitTlsCleanup()) }
        assertEquals(1, attempts.get()); assertTrue(owner.failed())
    }
}
