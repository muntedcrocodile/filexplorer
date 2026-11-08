package dev.muntedcrocodile.filexplorer.remote

import com.hierynomus.sshj.key.KeyAlgorithms
import dev.muntedcrocodile.filexplorer.core.*
import net.schmizz.sshj.DefaultSecurityProviderConfig
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.KeyType
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyPairGenerator
import java.util.Base64

class SftpSecurityTest {
    @Test fun rsaWirePinUsesSameKeyFormatAsSha2SignatureAlgorithms() {
        val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val wire = Buffer.PlainBuffer().putPublicKey(rsa.public).compactData
        val pin = SftpHostKey.fromOpenSshPublicKey("ssh-rsa " + Base64.getEncoder().encodeToString(wire))
        DefaultSecurityProviderConfig()
        assertEquals("ssh-rsa", pin.algorithm)
        for (algorithm in listOf(KeyAlgorithms.RSASHA512(), KeyAlgorithms.RSASHA256())) {
            val verifier = algorithm.create()
            assertEquals(KeyType.RSA, verifier.keyFormat)
            val buffer = Buffer.PlainBuffer(wire)
            assertEquals("ssh-rsa", buffer.readString())
            val parsed = verifier.readPubKeyFromBuffer(buffer)
            assertArrayEquals(rsa.public.encoded, parsed.encoded)
        }
    }
    @Test fun absentOrInconsistentPinCannotEnableTrustOnFirstUse() {
        val endpoint = RemoteEndpoint(EndpointId("test"), RemoteProtocol.SFTP, "localhost", 22)
        try {
            SftpProfile(endpoint, "account", emptyList(), SftpCredentials { SftpCredential.Password(charArrayOf()) })
            fail("Empty trust must be rejected")
        } catch (_: IllegalArgumentException) { }
        try { SftpHostKey.fromOpenSshPublicKey("ssh-ed25519 !!!"); fail("Malformed pin must fail") }
        catch (_: IllegalArgumentException) { }
    }
    @Test fun credentialContainersDoNotRenderSecretsAndWipeTheirOwnedCopies() {
        val password = SftpCredential.Password("test-secret".toCharArray())
        assertEquals("Password([redacted])", password.toString())
        password.close()
        assertTrue(password.chars.all { it == '\u0000' })
        val key = SftpCredential.PrivateKey(byteArrayOf(1, 2, 3), charArrayOf('x'))
        assertEquals("PrivateKey([redacted])", key.toString())
        key.close()
        assertTrue(key.pem.all { it == 0.toByte() }); assertTrue(key.passphrase!!.all { it == '\u0000' })
    }
}
