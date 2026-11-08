package dev.muntedcrocodile.filexplorer.remote

import android.test.InstrumentationTestCase
import com.hierynomus.security.Cipher.CryptMode
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.NtlmAuthenticator
import com.hierynomus.smbj.event.ConnectionClosed
import com.hierynomus.smbj.event.SMBEventBus
import dev.muntedcrocodile.filexplorer.core.*
import net.engio.mbassy.listener.Handler
import java.security.Security
import javax.crypto.spec.GCMParameterSpec

/** Compiled/dexed only here. Actual Android provider/reflection/network execution outstanding. */
@Suppress("DEPRECATION")
class PlatformSmbDeviceTest : InstrumentationTestCase() {
    fun testSmbLightweightCryptoAndReflectiveEventsWithoutGlobalProviderChanges() {
        val before = Security.getProviders().map { it.name }
        val endpoint = RemoteEndpoint(EndpointId("compiled-smb-no-network"), RemoteProtocol.SMB3, "no-network.invalid", 24445, "files")
        var acquired = false
        val profile = SmbProfile(endpoint, SmbCredentials {
            acquired = true
            throw AssertionError("Construction must never acquire credentials or start network IO")
        })
        // Instantiates the actual selected SMBJ config, NTLM factory, scoped socket/transport,
        // lightweight security provider, synchronous event bus AND SMBClient path. Never
        // call connect(). A later device run must expose linkage failures, not mask them.
        SmbConnection(profile) {}.use { assertFalse(it.isClosed) }
        assertFalse(acquired)
        val crypto = BCSecurityProvider()
        assertEquals(16, crypto.getDigest("MD4").digest().size)
        crypto.getMac("AesCmac").apply { init(ByteArray(16)); update(byteArrayOf(1)); assertEquals(16, doFinal().size) }
        for (name in listOf("AES/CCM/NoPadding", "AES/GCM/NoPadding")) {
            val nonce = ByteArray(if (name.contains("CCM")) 11 else 12)
            val input = byteArrayOf(1, 2, 3, 4)
            val encrypted = crypto.getAEADBlockCipher(name).apply { init(CryptMode.ENCRYPT, ByteArray(16), GCMParameterSpec(128, nonce)) }
                .doFinal(input, 0, input.size)
            val clear = crypto.getAEADBlockCipher(name).apply { init(CryptMode.DECRYPT, ByteArray(16), GCMParameterSpec(128, nonce)) }
                .doFinal(encrypted, 0, encrypted.size)
            assertTrue(input.contentEquals(clear))
        }
        val config = SmbConfig.builder().withAuthenticators(NtlmAuthenticator.Factory()).build()
        assertEquals(1, config.supportedAuthenticators.size)
        val listener = Listener()
        val bus = SMBEventBus(); bus.subscribe(listener)
        bus.publish(ConnectionClosed("approved", 445))
        assertTrue(listener.received)
        assertEquals(before, Security.getProviders().map { it.name })
    }
    private class Listener {
        var received = false
        @Handler private fun closed(@Suppress("UNUSED_PARAMETER") event: ConnectionClosed) { received = true }
    }
}
