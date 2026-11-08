package dev.muntedcrocodile.filexplorer.remote

import android.test.InstrumentationTestCase
import net.schmizz.sshj.DefaultSecurityProviderConfig
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Security
import java.security.Signature
import javax.crypto.Cipher
import javax.crypto.KeyAgreement

/** Compiled/dexed here; runtime device acceptance is explicitly outstanding. */
@Suppress("DEPRECATION")
class PlatformCryptoDeviceTest : InstrumentationTestCase() {
    fun testPlatformCryptoWithoutReplacingProviders() {
        val before = Security.getProviders().map { it.name }
        DefaultSecurityProviderConfig()
        // SSHJ requests X25519 explicitly; a platform supporting only XDH is insufficient.
        KeyAgreement.getInstance("X25519")
        KeyFactory.getInstance("X25519")
        KeyPairGenerator.getInstance("X25519").generateKeyPair()
        val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        KeyFactory.getInstance("Ed25519")
        val signature = Signature.getInstance("Ed25519")
        signature.initSign(keys.private)
        signature.update(byteArrayOf(1, 2, 3))
        val signed = signature.sign()
        signature.initVerify(keys.public)
        signature.update(byteArrayOf(1, 2, 3))
        assertTrue(signature.verify(signed))
        Cipher.getInstance("AES/CTR/NoPadding")
        Cipher.getInstance("AES/GCM/NoPadding")
        assertEquals(before, Security.getProviders().map { it.name })
    }
}
