package dev.muntedcrocodile.filexplorer.remote

import com.hierynomus.smbj.common.SmbPath
import dev.muntedcrocodile.filexplorer.core.*
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Source/API guard tests, not a claim of hostile DFS server wire acceptance. */
class SmbGuardsTest {
    private val endpoint = RemoteEndpoint(EndpointId("guard"), RemoteProtocol.SMB3, "127.0.0.1", 24445, "files")
    private fun rejects(code: FailureCode, action: () -> Unit) {
        try { action(); fail("Expected guarded refusal") }
        catch (e: SmbIoException) { assertEquals(code, e.failure.code); assertNull(e.failure.location) }
    }
    @Test fun resolverRejectsSameHostOtherShareAndOtherHostBeforeAnyAction() {
        val resolver = SmbScopeResolver(endpoint)
        resolver.check(SmbPath("127.0.0.1", "files", "hello.txt"))
        for (path in listOf(SmbPath("127.0.0.1", "other", "hello.txt"), SmbPath("127.0.0.2", "files"), SmbPath("127.0.0.1", "IPC$")))
            rejects(FailureCode.DENIED) { resolver.check(path) }
    }
    @Test fun socketFactoryAndEveryUnconnectedConnectPathRejectAlternateEndpoints() {
        SmbSocketFactory(endpoint, 100).use { factory ->
            rejects(FailureCode.DENIED) { factory.createSocket("127.0.0.2", endpoint.port) }
            rejects(FailureCode.DENIED) { factory.createSocket(endpoint.host, 445) }
            rejects(FailureCode.DENIED) { factory.createSocket().connect(InetSocketAddress("127.0.0.2", endpoint.port)) }
            rejects(FailureCode.DENIED) { factory.createSocket().connect(InetSocketAddress(endpoint.host, 445), 100) }
            val loopback = InetAddress.getByName("127.0.0.1")
            rejects(FailureCode.UNSUPPORTED) { factory.createSocket(loopback, endpoint.port) }
            rejects(FailureCode.UNSUPPORTED) { factory.createSocket(endpoint.host, endpoint.port, loopback, 0) }
            rejects(FailureCode.UNSUPPORTED) { factory.createSocket(loopback, endpoint.port, loopback, 0) }
            assertFalse(factory.socket.isConnected)
        }
    }
    private fun page(name: ByteArray): ByteArray {
        val bytes = ByteArray(64 + name.size)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(60, name.size)
        name.copyInto(bytes, 64)
        return bytes
    }
    @Test fun directoryNamesUseStrictSingleUtf16DecodeAndRejectMalformedBounds() {
        val raw = "plus+%252F-é-e\u0301.txt"
        assertEquals(raw, SmbDirectoryPage.decode(page(raw.toByteArray(Charsets.UTF_16LE))).single().fileName)
        rejects(FailureCode.UNSUPPORTED) { SmbDirectoryPage.decode(page(byteArrayOf(0, 0xD8.toByte()))) }
        rejects(FailureCode.IO) { SmbDirectoryPage.decode(page(byteArrayOf(1))) }
        rejects(FailureCode.IO) { SmbDirectoryPage.decode(ByteArray(63)) }
        rejects(FailureCode.IO) { SmbDirectoryPage.decode(ByteArray(65537)) }
        val badNext = page("ok".toByteArray(Charsets.UTF_16LE))
        ByteBuffer.wrap(badNext).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 4)
        rejects(FailureCode.IO) { SmbDirectoryPage.decode(badNext) }
        rejects(FailureCode.INVALID_INPUT) { SmbDirectoryPage.decode(page("bad:stream".toByteArray(Charsets.UTF_16LE))) }
    }
    @Test fun credentialsAreDisposableAndProfileRejectsNonSmb3AndAmbiguousNames() {
        val original = charArrayOf('s', 'e', 'c', 'r', 'e', 't')
        val credential = SmbPassword("user", original, "DOMAIN")
        assertFalse(credential.toString().contains(String(original)))
        credential.close(); assertTrue(credential.password.all { it == '\u0000' })
        assertEquals('s', original[0])
        for (name in listOf("a/b", "a\\b", "a:stream", "a*", "a?", "a.", "a ", "..", "\uD800", "bad\nname"))
            rejects(FailureCode.INVALID_INPUT) { SmbNames.component(name) }
        for (name in listOf("é", "e\u0301", ".hidden", "%2F", "a+b", "雪 🦎")) SmbNames.component(name)
    }
}
