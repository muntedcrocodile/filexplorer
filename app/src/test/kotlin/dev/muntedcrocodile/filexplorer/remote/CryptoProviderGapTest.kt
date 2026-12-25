// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyStore
import java.security.Security
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

/**
 * Android's default key store type is BKS, and only the "BC" provider supplies it. SSH and SMB
 * replace that provider on first use. This gives the JVM the same default and holds the
 * replacement halfway, where WebDAV once failed with "BKS not found".
 */
class CryptoProviderGapTest {
    private val name = BouncyCastleProvider.PROVIDER_NAME
    private val trustType = "javax.net.ssl.trustStoreType"
    private val ready = Ssh::class.java.getDeclaredField("cryptoReady").apply { isAccessible = true }

    private fun certificate(): String {
        val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
        val cert = managers.trustManagers.filterIsInstance<X509TrustManager>().first().acceptedIssuers.first()
        return "-----BEGIN CERTIFICATE-----\n" + Base64.getEncoder().encodeToString(cert.encoded) + "\n-----END CERTIFICATE-----"
    }

    @Test fun webDavTrustWaitsWhileTheProviderIsReplaced() {
        val pem = certificate()
        WebDavSession.trustManager(pem) // Loads the classes, so only the gap can hold the worker.
        val oldProvider = Security.getProvider(name)
        val oldReady = ready.get(null)
        val oldType = Security.getProperty("keystore.type")
        val oldTrustType = System.getProperty(trustType)
        try {
            Security.setProperty("keystore.type", "BKS")
            System.setProperty(trustType, "JKS") // The JVM's own trust store is not BKS.
            val result = CompletableFuture<X509TrustManager>()
            val worker = thread(start = false, isDaemon = true) {
                try { result.complete(WebDavSession.trustManager(pem)) } catch (e: Throwable) { result.completeExceptionally(e) }
            }
            // ensureCrypto() holds this lock from removing the old provider until the new one is added.
            synchronized(Ssh) {
                ready.set(null, false)
                Security.removeProvider(name)
                worker.start()
                val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (!result.isDone && System.nanoTime() < end && !(worker.state == Thread.State.BLOCKED &&
                        worker.stackTrace.any { it.className == Ssh::class.java.name })) Thread.sleep(5)
                Security.addProvider(BouncyCastleProvider())
            }
            assertTrue(result.get(10, TimeUnit.SECONDS).acceptedIssuers.isNotEmpty())
        } finally {
            Security.setProperty("keystore.type", oldType)
            if (oldTrustType == null) System.clearProperty(trustType) else System.setProperty(trustType, oldTrustType)
            Security.removeProvider(name)
            oldProvider?.let(Security::addProvider)
            ready.set(null, oldReady)
        }
    }
}
