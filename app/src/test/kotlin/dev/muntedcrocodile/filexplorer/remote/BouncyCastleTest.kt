// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import com.hierynomus.security.Cipher.CryptMode
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.security.jce.derivationfunction.CounterDerivationParameters
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.SecurityUtils
import net.schmizz.sshj.transport.cipher.Cipher.Mode
import net.schmizz.sshj.transport.kex.Curve25519DH
import net.schmizz.sshj.transport.kex.DH
import net.schmizz.sshj.transport.kex.DHBase
import net.schmizz.sshj.transport.kex.DHGroupData
import net.schmizz.sshj.transport.kex.ECDH
import net.schmizz.sshj.transport.kex.MLKEM768
import net.schmizz.sshj.userauth.password.PasswordUtils
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.openssl.PKCS8Generator
import org.bouncycastle.openssl.jcajce.JcaMiscPEMGenerator
import org.bouncycastle.openssl.jcajce.JcaPEMWriter
import org.bouncycastle.openssl.jcajce.JcaPKCS8Generator
import org.bouncycastle.openssl.jcajce.JceOpenSSLPKCS8EncryptorBuilder
import org.bouncycastle.openssl.jcajce.JcePEMEncryptorBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.pqc.jcajce.provider.BouncyCastlePQCProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.StringWriter
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.security.PublicKey
import java.security.Security
import java.security.Signature
import java.security.spec.AlgorithmParameterSpec
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.spec.DHParameterSpec
import javax.crypto.spec.GCMParameterSpec

/** The build removes six parts of Bouncy Castle (docs/development.md). Everything the app uses must still work. */
class BouncyCastleTest {
    private val provider = BouncyCastleProvider()
    private val message = ByteArray(64) { it.toByte() }

    @Before fun installProvider() = Ssh.ensureCrypto()

    @Test fun removedClassesAreGone() {
        val classes = File("../buildSrc/src/main/resources/bouncy-castle-removed.txt").readLines()
            .filter { it.startsWith("org/") }.map { it.replace('/', '.') }
        assertEquals(129, classes.size)
        // Bouncy Castle needs these two by name, so empty classes of ours take their place.
        val replaced = setOf("org.bouncycastle.crypto.engines.DSTU7624Engine", "org.bouncycastle.pqc.legacy.bike.BIKEEngine")
        for (name in replaced) assertEquals(listOf("FILEXPLORER_REPLACEMENT"), Class.forName(name).declaredFields.map { it.name })
        // The list of all post-quantum keys names BIKE too, and must still load.
        Class.forName("org.bouncycastle.pqc.crypto.util.Utils")
        for (name in classes - replaced) assertThrows(name, ClassNotFoundException::class.java) { Class.forName(name, false, javaClass.classLoader) }
    }

    @Test fun removedAlgorithmsAreRefused() {
        fun refused(name: String, get: (String) -> Any) {
            assertThrows(name, NoSuchAlgorithmException::class.java) { get(name) }
        }
        for (name in listOf("DSTU7564-256", "DSTU7564-384", "DSTU7564-512", "GOST3411-2012-256", "GOST3411-2012-512",
            "1.2.643.7.1.1.2.2", "1.2.643.7.1.1.2.3")) refused(name) { MessageDigest.getInstance(it, provider) }
        for (name in listOf("ZUC-128", "ZUC-256")) {
            refused(name) { Cipher.getInstance(it, provider) }
            refused(name) { Mac.getInstance(it, provider) }
            refused(name) { KeyGenerator.getInstance(it, provider) }
        }
        refused("DSTU7624") { Cipher.getInstance(it, provider) }
        refused("DSTU7624GMAC") { Mac.getInstance(it, provider) }
        refused("DSTU7624") { KeyGenerator.getInstance(it, provider) }
        for (name in listOf("HMACDSTU7564-256", "HMACGOST3411-2012-256", "HMACGOST3411-2012-512")) refused(name) { Mac.getInstance(it, provider) }
        for (name in listOf("ECGOST3410-2012-256", "ECGOST3410-2012-512")) {
            refused(name) { Signature.getInstance(it, provider) }
            refused(name) { KeyAgreement.getInstance(it, provider) }
        }
        // Bouncy Castle offers BIKE only in its second provider, for post-quantum methods.
        val postQuantum = BouncyCastlePQCProvider()
        KeyFactory.getInstance("NTRU", postQuantum)
        for (name in listOf("BIKE", "BIKE128", "BIKE192", "BIKE256")) refused(name) { Cipher.getInstance(it, postQuantum) }
        refused("BIKE") { KeyFactory.getInstance(it, postQuantum) }
        refused("BIKE") { KeyPairGenerator.getInstance(it, postQuantum) }
        refused("BIKE") { KeyGenerator.getInstance(it, postQuantum) }
        assertEquals(emptyList<String>(), postQuantum.services.filter { "BIKE" in (it.algorithm + it.className).uppercase() }.map { "${it.type} ${it.algorithm}" })
    }

    /** Fails if an update registers a removed algorithm under a new class, or if a class that something needs is gone. */
    @Test fun onlyStreebogIsRegisteredWithoutItsClass() {
        val missing = provider.services.filter { runCatching { Class.forName(it.className, false, javaClass.classLoader) }.isFailure }
        assertTrue(missing.isNotEmpty())
        val streebog = Regex("GOST3411\\\$(Digest|HashMac|KeyGenerator)2012_|ecgost12\\.(ECGOST2012SignatureSpi|KeyAgreementSpi\\\$ECVKO)(256|512)")
        assertEquals(emptyList<String>(), missing.filterNot { streebog.containsMatchIn(it.className) }.map { "${it.type} ${it.algorithm}" })
        val removed = Regex("(?i)zuc|7564|7624|kalyna|3411-?2012|photon|elephant|cofb|bike")
        assertEquals(emptyList<String>(), (provider.services - missing.toSet()).filter { removed.containsMatchIn(it.algorithm + it.className) }
            .map { "${it.type} ${it.algorithm}" })
    }

    @Test fun sshKeyExchanges() {
        val config = Ssh.config()
        val names = config.keyExchangeFactories.map { it.name }
        for (name in listOf("mlkem768x25519-sha256", "curve25519-sha256", "ecdh-sha2-nistp521", "diffie-hellman-group14-sha256"))
            assertTrue("$name in $names", name in names)

        fun agree(parameters: AlgorithmParameterSpec?, create: () -> DHBase) {
            val sides = List(2) { create().apply { init(parameters, config.randomFactory) } }
            // sshj calls this from its own package.
            val compute = sides[0].javaClass.getDeclaredMethod("computeK", ByteArray::class.java).apply { isAccessible = true }
            compute.invoke(sides[0], sides[1].e)
            compute.invoke(sides[1], sides[0].e)
            assertEquals(sides[0].k, sides[1].k)
            assertTrue(sides[0].k > BigInteger.ONE)
        }
        agree(null) { Curve25519DH() }
        for (curve in listOf("secp256r1", "secp384r1", "secp521r1")) agree(ECGenParameterSpec(curve)) { ECDH() }
        agree(DHParameterSpec(DHGroupData.P14, DHGroupData.G)) { DH() }

        val client = MLKEM768()
        val server = MLKEM768.encapsulate(client.generateKeyPair())
        assertArrayEquals(server.sharedSecret, client.decapsulate(server.ciphertext))
        for (name in listOf("SHA-256", "SHA-384", "SHA-512")) assertTrue(SecurityUtils.getMessageDigest(name).digest(message).size >= 32)
    }

    @Test fun sshCiphersAndMacs() {
        val config = Ssh.config()
        val names = config.cipherFactories.map { it.name }
        for (name in listOf("chacha20-poly1305@openssh.com", "aes256-gcm@openssh.com", "aes128-gcm@openssh.com", "aes256-ctr", "aes128-ctr"))
            assertTrue("$name in $names", name in names)
        for (factory in config.cipherFactories) {
            fun run(mode: Mode, data: ByteArray) = factory.create().run {
                init(mode, ByteArray(blockSize) { 1 }, ByteArray(ivSize) { 2 })
                if (authenticationTagSize > 0) updateWithAAD(data, 0, 4, message.size - 4) else update(data, 0, message.size)
            }
            val data = message.copyOf(message.size + factory.create().authenticationTagSize)
            run(Mode.Encrypt, data)
            assertFalse(factory.name, message.contentEquals(data.copyOf(message.size)))
            run(Mode.Decrypt, data)
            assertArrayEquals(factory.name, message, data.copyOf(message.size))
        }
        for (factory in config.getMACFactories()) {
            val mac = factory.create().apply { init(ByteArray(blockSize) { 1 }) }
            assertEquals(factory.name, mac.blockSize, mac.doFinal(message).size)
        }
    }

    private fun keys(algorithm: String, parameters: AlgorithmParameterSpec? = null, bits: Int = 0): KeyPair =
        SecurityUtils.getKeyPairGenerator(algorithm).run {
            if (parameters != null) initialize(parameters) else if (bits > 0) initialize(bits)
            generateKeyPair()
        }

    /** Host keys and user keys. */
    @Test fun sshSignatures() {
        val rsa = keys("RSA", bits = 2048)
        val keys = mapOf("ssh-ed25519" to keys("Ed25519"), "rsa-sha2-256" to rsa, "rsa-sha2-512" to rsa) +
            listOf(256, 384, 521).associate { "ecdsa-sha2-nistp$it" to keys("EC", ECGenParameterSpec("secp${it}r1")) }
        val factories = Ssh.config().keyAlgorithms.associateBy { it.name }
        for ((name, pair) in keys) {
            val factory = checkNotNull(factories[name]) { "$name in ${factories.keys}" }
            val algorithm = factory.create()
            val signature = algorithm.newSignature().run { initSign(pair.private); update(message); encode(sign()) }
            val blob = Buffer.PlainBuffer().putString(algorithm.keyAlgorithm).putBytes(signature).compactData
            fun accepts(data: ByteArray) = algorithm.newSignature().run { initVerify(pair.public); update(data); verify(blob) }
            assertTrue(name, accepts(message))
            assertFalse(name, runCatching { accepts(message.reversedArray()) }.getOrDefault(false))
        }
    }

    /** The fixture tests sign in with an encrypted key in OpenSSH's own format, which nothing here can write. */
    @Test fun privateKeyFiles() {
        fun pem(write: JcaPEMWriter.() -> Unit) = StringWriter().also { out -> JcaPEMWriter(out).use(write) }.toString()
        val password = "correct horse"
        for (pair in listOf(keys("RSA", bits = 2048), keys("EC", ECGenParameterSpec("secp256r1")))) {
            val texts = mapOf(
                "PEM" to pem { writeObject(pair.private) },
                "encrypted PEM" to pem {
                    writeObject(JcaMiscPEMGenerator(pair.private, JcePEMEncryptorBuilder("AES-256-CBC").setProvider(provider).build(password.toCharArray())))
                },
                "PKCS #8" to pem { writeObject(JcaPKCS8Generator(pair.private, null)) },
                "encrypted PKCS #8" to pem {
                    writeObject(JcaPKCS8Generator(pair.private, JceOpenSSLPKCS8EncryptorBuilder(PKCS8Generator.AES_256_CBC)
                        .setProvider(provider).setPassword(password.toCharArray()).build()))
                },
            )
            for ((format, text) in texts) {
                // sshj cannot read an EC key in the form of PKCS #8 that Bouncy Castle writes, with or without the removed parts.
                if ("PKCS" in format && pair.private.algorithm != "RSA") continue
                val loaded = SSHClient(Ssh.config()).loadKeys(text, null as String?, PasswordUtils.createOneOff(password.toCharArray()))
                val name = "$format ${pair.private.algorithm}"
                fun blob(key: PublicKey) = Buffer.PlainBuffer().putPublicKey(key).compactData
                assertArrayEquals(name, blob(pair.public), blob(loaded.public))
                val algorithm = if (pair.private.algorithm == "RSA") "SHA256withRSA" else "SHA256withECDSA"
                val signed = Signature.getInstance(algorithm, provider).run { initSign(loaded.private); update(message); sign() }
                assertTrue(name, Signature.getInstance(algorithm, provider).run { initVerify(pair.public); update(message); verify(signed) })
            }
        }
    }

    /** What smbj asks for to sign in, sign and encrypt with SMB 3. */
    @Test fun smbAlgorithms() {
        val security = BCSecurityProvider()
        for ((name, size) in mapOf("MD4" to 16, "MD5" to 16, "SHA-512" to 64))
            assertEquals(name, size, security.getDigest(name).run { update(message); digest().size })
        for ((name, size) in mapOf("HmacMD5" to 16, "HmacSHA256" to 32, "AesCmac" to 16))
            assertEquals(name, size, security.getMac(name).run { init(ByteArray(16)); update(message); doFinal().size })
        assertEquals(16, security.getCipher("RC4").run { init(CryptMode.ENCRYPT, ByteArray(16) { 1 }); update(message, 0, 16, ByteArray(16), 0) })
        val derived = ByteArray(16)
        security.getDerivationFunction("KDF/Counter/HMACSHA256").run {
            init(CounterDerivationParameters(ByteArray(16) { 1 }, message, 32))
            generateBytes(derived, 0, derived.size)
        }
        assertFalse(derived.contentEquals(ByteArray(16)))
        for ((name, nonce) in mapOf("AES/GCM/NoPadding" to 12, "AES/CCM/NoPadding" to 11)) {
            fun run(mode: CryptMode, data: ByteArray) = security.getAEADBlockCipher(name).run {
                init(mode, derived, GCMParameterSpec(128, ByteArray(nonce)))
                updateAAD(message, 0, 32)
                val out = ByteArrayOutputStream()
                update(data, 0, data.size)?.let(out::write)
                doFinal(ByteArray(0), 0, 0)?.let(out::write)
                out.toByteArray()
            }
            val sealed = run(CryptMode.ENCRYPT, message)
            assertEquals(name, message.size + 16, sealed.size)
            assertArrayEquals(name, message, run(CryptMode.DECRYPT, sealed))
        }
    }

    /** Android keeps trusted certificates, and so every WebDAV connection, on a BKS store from the provider named "BC". */
    @Test fun certificateStoreForWebDav() {
        val pair = keys("EC", ECGenParameterSpec("secp256r1"))
        val name = X500Name("CN=127.0.0.1")
        val now = System.currentTimeMillis()
        val holder = JcaX509v3CertificateBuilder(name, BigInteger.ONE, Date(now - 60_000), Date(now + 3_600_000), name, pair.public)
            .build(JcaContentSignerBuilder("SHA256withECDSA").setProvider(provider).build(pair.private))
        val certificate = JcaX509CertificateConverter().setProvider(provider).getCertificate(holder)
        certificate.verify(pair.public, provider)

        assertEquals(BouncyCastleProvider::class.java, Security.getProvider("BC").javaClass)
        val store = KeyStore.getInstance("BKS", "BC").apply { load(null, null); setCertificateEntry("private-ca-0", certificate) }
        val saved = ByteArrayOutputStream().also { store.store(it, "x".toCharArray()) }.toByteArray()
        val read = KeyStore.getInstance("BKS", "BC").apply { load(ByteArrayInputStream(saved), "x".toCharArray()) }
        assertEquals(certificate, read.getCertificate("private-ca-0"))
    }
}
