package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Owned loopback relay to actual Samba. It never logs or persists packets/NTLM tokens.
 * This is an actual plaintext-envelope injection test, not a hostile DFS referral suite. */
class SmbWireFixtureTest {
    private lateinit var state: File
    @Before fun setup() {
        val path = System.getenv("FILEXPLORER_FIXTURE_STATE")
        Assume.assumeTrue("Use SMB fixture harness", !path.isNullOrEmpty())
        state = File(path!!)
    }
    @Test fun wireOffersOnlySmb3AndRejectsPlaintextAfterActualAuthentication() = runBlocking<Unit> {
        Relay(injectPlaintext = true).use { relay ->
            val endpoint = RemoteEndpoint(EndpointId("smb-owned-relay"), RemoteProtocol.SMB3, "127.0.0.1", relay.port, "files")
            SmbStorageBackend(listOf(SmbProfile(endpoint, SmbCredentials {
                SmbPassword("fixture", state.resolve("secrets/password").readText().trim().toCharArray(), "FIXTURE")
            }))).use { backend ->
                val w: FileWorkspace = BackendFileWorkspace(BackendRegistry(listOf(backend)))
                val result = w.inspect(Location.Remote(endpoint, AbsolutePath("/hello.txt")))
                assertTrue(result is Outcome.Failed)
                assertEquals(FailureCode.DISCONNECTED, (result as Outcome.Failed).failure.code)
                assertEquals(0, backend.activeConnectionCount)
                assertEquals(1, relay.negotiates.get())
                assertTrue(relay.authPackets.get() >= 2)
                assertEquals(1, relay.encryptedRequests.get())
                assertEquals(setOf(0x300, 0x302, 0x311), relay.offeredDialects.toSet())
                relay.assertHealthy()
            }
        }
    }
    private class Relay(private val injectPlaintext: Boolean) : AutoCloseable {
        private val server = ServerSocket().apply { bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0)); soTimeout = 10000 }
        val port: Int get() = server.localPort
        val negotiates = AtomicInteger(); val authPackets = AtomicInteger(); val encryptedRequests = AtomicInteger()
        val offeredDialects = CopyOnWriteArrayList<Int>()
        private val errors = CopyOnWriteArrayList<Throwable>()
        private var downstream: Socket? = null
        private var upstream: Socket? = null
        private val thread = Thread({
            try {
                server.accept().use { client ->
                    downstream = client; client.soTimeout = 10000
                    Socket("127.0.0.1", 24445).use { samba ->
                        upstream = samba; samba.soTimeout = 10000
                        while (true) {
                            val request = readFrame(client.getInputStream()) ?: break
                            if (request[0] == 0xFD.toByte()) {
                                encryptedRequests.incrementAndGet()
                                if (injectPlaintext) {
                                    // Well-formed SMB2 envelope, deliberately unauthenticated.
                                    // The packet guard must reject before body processing.
                                    val plain = ByteArray(64)
                                    byteArrayOf(0xFE.toByte(), 0x53, 0x4D, 0x42).copyInto(plain)
                                    ByteBuffer.wrap(plain).order(ByteOrder.LITTLE_ENDIAN).apply {
                                        putShort(4, 64); putShort(12, 3); putShort(14, 1); putInt(16, 1)
                                    }
                                    writeFrame(client.getOutputStream(), plain)
                                    break
                                }
                            } else {
                                assertEquals(0xFE.toByte(), request[0])
                                val body = ByteBuffer.wrap(request).order(ByteOrder.LITTLE_ENDIAN)
                                when (body.getShort(12).toInt()) {
                                    0 -> {
                                        negotiates.incrementAndGet()
                                        val count = body.getShort(66).toInt()
                                        assertEquals(3, count)
                                        repeat(count) { offeredDialects.add(body.getShort(100 + it * 2).toInt() and 0xffff) }
                                        assertEquals(2, body.getShort(68).toInt()) // Signing required.
                                    }
                                    1 -> authPackets.incrementAndGet()
                                    else -> fail("Unexpected unencrypted post-auth request")
                                }
                            }
                            writeFrame(samba.getOutputStream(), request)
                            val response = readFrame(samba.getInputStream()) ?: break
                            writeFrame(client.getOutputStream(), response)
                        }
                    }
                }
            } catch (e: Throwable) { errors.add(e) }
        }, "owned-smb-envelope-relay").apply { isDaemon = true; start() }
        private fun readFrame(input: InputStream): ByteArray? {
            val first = input.read(); if (first == -1) return null
            val tail = input.readNBytes(3)
            assertEquals(0, first); assertEquals(3, tail.size)
            val count = ((tail[0].toInt() and 255) shl 16) or ((tail[1].toInt() and 255) shl 8) or (tail[2].toInt() and 255)
            assertTrue(count in 4..1048576)
            return input.readNBytes(count).also { assertEquals(count, it.size) }
        }
        private fun writeFrame(output: OutputStream, bytes: ByteArray) {
            output.write(byteArrayOf(0, (bytes.size ushr 16).toByte(), (bytes.size ushr 8).toByte(), bytes.size.toByte()))
            output.write(bytes); output.flush()
        }
        fun assertHealthy() {
            thread.join(3000)
            assertFalse("Relay did not finish", thread.isAlive)
            if (errors.isNotEmpty()) throw AssertionError("Owned relay failed without exposing packets", errors.first())
        }
        override fun close() {
            server.close(); downstream?.close(); upstream?.close(); thread.join(3000)
        }
    }
}
