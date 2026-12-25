// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.KeyType
import net.schmizz.sshj.common.Message
import net.schmizz.sshj.signature.SignatureECDSA
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyAgreement
import kotlin.concurrent.thread

/**
 * A loopback SSH server that completes the key exchange (RFC 4253, curve25519-sha256) and
 * answers nothing after it. [hostKey] gets the number of the connection, from 1. The first
 * connection is dropped once its client stays silent for [firstGraceMillis], as sshd's
 * LoginGraceTime does. 0 = never. Later ones have no limit, so a slow machine can still sign in.
 */
internal class FakeSshServer(
    private val firstGraceMillis: Int = 0,
    private val hostKey: (Int) -> KeyPair,
) : Closeable {
    companion object {
        fun newHostKey(): KeyPair {
            Ssh.ensureCrypto()
            return KeyPairGenerator.getInstance("EC", BouncyCastleProvider.PROVIDER_NAME)
                .apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        }

        fun trusted(key: KeyPair) = TrustedHostKey(Ssh.algorithm(key.public), Ssh.fingerprint(key.public))
    }

    private val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val accepted = AtomicInteger()
    private val ended = AtomicInteger()
    /** Anything but the client hanging up. */
    val failures = CopyOnWriteArrayList<Throwable>()

    val port: Int get() = listener.localPort
    /** How many connections were ever made. */
    val connections: Int get() = accepted.get()
    val open: Int get() = accepted.get() - ended.get()

    init {
        thread(name = "fake-sshd", isDaemon = true) {
            while (true) {
                val socket = try { listener.accept() } catch (_: IOException) { break }
                sockets.add(socket)
                val number = accepted.incrementAndGet()
                thread(name = "fake-sshd-$number", isDaemon = true) {
                    try {
                        socket.use { serve(it, hostKey(number), if (number == 1) firstGraceMillis else 0) }
                    } catch (_: IOException) {
                        // The client closed the connection, or the grace time ran out.
                    } catch (e: Exception) {
                        failures.add(e)
                    } finally {
                        ended.incrementAndGet()
                    }
                }
            }
        }
    }

    /** Waits up to five seconds for every connection made so far to end. */
    fun awaitNoneOpen(): Boolean {
        val end = System.nanoTime() + 5_000_000_000L
        while (open > 0) {
            if (System.nanoTime() >= end) return false
            Thread.sleep(10)
        }
        return true
    }

    override fun close() {
        listener.close()
        sockets.forEach { it.close() }
    }

    private fun serve(socket: Socket, key: KeyPair, graceMillis: Int) {
        val input = DataInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        val version = "SSH-2.0-Fake"
        output.write("$version\r\n".toByteArray())
        output.flush()
        val clientVersion = line(input)

        val kexInit = kexInit()
        send(output, kexInit)
        val clientKexInit = receive(input)
        val request = Buffer.PlainBuffer(receive(input))
        check(request.readByte() == Message.KEXDH_INIT.toByte()) { "Expected KEXDH_INIT" }
        val clientPublic = request.readBytes()

        val own = KeyPairGenerator.getInstance("X25519").generateKeyPair()
        // An encoded X25519 key is a fixed header followed by the 32 bytes that go on the wire.
        val encoded = own.public.encoded
        val header = encoded.copyOf(encoded.size - 32)
        val serverPublic = encoded.copyOfRange(encoded.size - 32, encoded.size)
        val secret = KeyAgreement.getInstance("X25519").run {
            init(own.private)
            doPhase(KeyFactory.getInstance("X25519").generatePublic(X509EncodedKeySpec(header + clientPublic)), true)
            generateSecret()
        }

        val hostKey = Buffer.PlainBuffer().putPublicKey(key.public).compactData
        val hash = MessageDigest.getInstance("SHA-256").digest(Buffer.PlainBuffer()
            .putString(clientVersion).putString(version).putBytes(clientKexInit).putBytes(kexInit)
            .putBytes(hostKey).putBytes(clientPublic).putBytes(serverPublic).putMPInt(BigInteger(1, secret))
            .compactData)
        val signature = SignatureECDSA.Factory256().create()
        signature.initSign(key.private)
        signature.update(hash)
        send(output, message(Message.KEXDH_31).putBytes(hostKey).putBytes(serverPublic)
            .putSignature(KeyType.ECDSA256.toString(), signature.encode(signature.sign())).compactData)
        send(output, message(Message.NEWKEYS).compactData)

        socket.soTimeout = graceMillis
        val rest = ByteArray(1024)
        while (input.read(rest) >= 0) Unit
    }

    private fun message(type: Message): Buffer.PlainBuffer = Buffer.PlainBuffer().putByte(type.toByte())

    private fun kexInit(): ByteArray {
        val packet = message(Message.KEXINIT).putRawBytes(ByteArray(16))
        for (names in listOf("curve25519-sha256", KeyType.ECDSA256.toString(), "aes128-ctr", "aes128-ctr",
            "hmac-sha2-256", "hmac-sha2-256", "none", "none", "", "")) packet.putString(names)
        return packet.putBoolean(false).putUInt32(0L).compactData
    }

    private fun line(input: DataInputStream): String {
        val text = StringBuilder()
        while (true) {
            val c = input.readByte().toInt().toChar()
            if (c == '\n') return text.toString().trimEnd('\r')
            text.append(c)
        }
    }

    /** RFC 4253 section 6, before encryption starts: padded to eight bytes, no MAC. */
    private fun send(output: OutputStream, payload: ByteArray) {
        val padding = 4 + (8 - (4 + 1 + payload.size + 4) % 8) % 8
        output.write(ByteBuffer.allocate(4 + 1 + payload.size + padding)
            .putInt(1 + payload.size + padding).put(padding.toByte()).put(payload).array())
        output.flush()
    }

    private fun receive(input: DataInputStream): ByteArray {
        val packet = ByteArray(input.readInt())
        input.readFully(packet)
        return packet.copyOfRange(1, packet.size - packet[0])
    }
}
