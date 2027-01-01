// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import kotlin.concurrent.thread

/** WebDAV connections that the server closes while the app does nothing. */
class WebDavIdleTest {
    /** Closes a connection after [idleMillis] without a request. Notes which connection each request used. */
    private class ClosingServer(private val idleMillis: Int) : Closeable {
        private val listener = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val open = Collections.synchronizedList(mutableListOf<Socket>())
        val port get() = listener.localPort
        val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())
        @Volatile var answers = true

        init {
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        val socket = listener.accept()
                        open += socket
                        val number = open.size
                        thread(isDaemon = true) { runCatching { socket.use { serve(it, number) } } }
                    }
                }
            }
        }

        private fun line(input: InputStream): String? {
            val line = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) return null
                if (c == '\n'.code) return line.trimEnd().toString()
                line.append(c.toChar())
            }
        }

        private fun serve(socket: Socket, number: Int) {
            val input = socket.getInputStream()
            while (true) {
                socket.soTimeout = idleMillis
                val (method, path) = try { line(input) } catch (_: SocketTimeoutException) { null }?.split(' ') ?: return
                val headers = generateSequence { line(input)?.ifEmpty { null } }.toList()
                socket.soTimeout = 30_000 // once a request has begun, its contents may take longer
                val length = headers.firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
                input.readNBytes(length)
                if (headers.any { it.equals("Transfer-Encoding: chunked", true) }) {
                    while (true) {
                        val size = line(input)!!.toInt(16)
                        input.readNBytes(size + 2)
                        if (size == 0) break
                    }
                }
                requests += "$number $method"
                if (!answers) return
                val (status, body) = when (method) {
                    "MKCOL", "PUT" -> "201 Created" to ""
                    "GET" -> "200 OK" to "contents"
                    else -> "207 Multi-Status" to """<multistatus xmlns="DAV:"><response><href>$path</href><propstat><prop><resourcetype/>
                        <getcontentlength>8</getcontentlength></prop><status>HTTP/1.1 200 OK</status></propstat></response></multistatus>"""
                }
                socket.getOutputStream().write("HTTP/1.1 $status\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray())
            }
        }

        override fun close() {
            listener.close()
            open.toList().forEach { it.close() }
        }
    }

    private fun session(server: ClosingServer, block: (WebDavSession) -> Unit) {
        val conn = Connection("idle", Protocol.WEBDAV, "label", "127.0.0.1")
        WebDavSession(conn, OkHttpClient(), "http://127.0.0.1:${server.port}/".toHttpUrl(), HttpAuth("", "", conn.host, server.port)).use(block)
    }

    @Test fun aChangeWorksAfterTheServerClosedTheConnection() = ClosingServer(idleMillis = 1_500).use { server ->
        session(server) { s ->
            s.mkdir("/a")
            s.mkdir("/b")
            Thread.sleep(2_000)
            s.mkdir("/c")
        }
        assertEquals("Only a pause costs a new connection", listOf("1 MKCOL", "1 MKCOL", "2 MKCOL"), server.requests)
    }

    /** The source of a copy can be slow, or the job can be paused before the first byte. */
    private fun slowUpload(upload: (WebDavSession) -> Unit) = ClosingServer(idleMillis = 2_000).use { server ->
        session(server) { s ->
            s.mkdir("/a")
            upload(s)
        }
        assertEquals(listOf("1 MKCOL", "1 PUT"), server.requests)
    }

    @Test fun anUploadBeginsBeforeItsContentsAreReady() = slowUpload { s ->
        s.writeWithReceipt("/file") { Thread.sleep(3_000); it.write(1) }
    }

    @Test fun anOpenedUploadBeginsBeforeItsContentsAreReady() = slowUpload { s ->
        s.openOutput("/file", append = false).use { Thread.sleep(3_000); it.write(1) }
    }

    @Test fun timeThatPassedWhileThePhoneSleptCounts() = ClosingServer(idleMillis = 30_000).use { server ->
        session(server) { s ->
            var now = 1_000_000L
            s.clock = { now }
            s.mkdir("/a")
            now += 60_000
            s.mkdir("/b")
            now -= 30_000 // somebody set the clock back
            s.mkdir("/c")
            s.mkdir("/d")
        }
        assertEquals(listOf("1 MKCOL", "2 MKCOL", "3 MKCOL", "3 MKCOL"), server.requests)
    }

    /** The server can have sent the whole file, and be waiting, long before the app has read it. */
    @Test fun aSlowDownloadCountsAsAPause() = ClosingServer(idleMillis = 30_000).use { server ->
        session(server) { s ->
            var now = 1_000_000L
            s.clock = { now }
            s.openInput("/file", 0).use {
                now += 5_000
                assertEquals("contents", String(it.readBytes()))
            }
            s.mkdir("/a")
        }
        assertEquals(listOf("1 PROPFIND", "1 GET", "2 MKCOL"), server.requests)
    }

    @Test fun aChangeWithoutAnAnswerIsNeverSentAgain() = ClosingServer(idleMillis = 30_000).use { server ->
        session(server) { s ->
            s.mkdir("/a")
            server.answers = false
            assertEquals(FsError.DISCONNECTED, assertThrows(FsException::class.java) { s.mkdir("/b") }.error)
        }
        assertEquals(listOf("1 MKCOL", "1 MKCOL"), server.requests)
    }

    /** The next connections are blocked like a server on the local network. */
    private class BlockedSockets : SocketFactory() {
        override fun createSocket(): Socket = object : Socket() {
            override fun connect(endpoint: SocketAddress?, timeout: Int) = throw LocalNetworkBlocked(null)
        }
        override fun createSocket(host: String, port: Int): Socket = error("Not used")
        override fun createSocket(host: InetAddress, port: Int): Socket = error("Not used")
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = error("Not used")
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = error("Not used")
    }

    @Test fun anUploadThatWasBlockedBeforeItBeganPausesTheJob() = ClosingServer(idleMillis = 30_000).use { server ->
        val conn = Connection("blocked", Protocol.WEBDAV, "label", "127.0.0.1")
        val client = OkHttpClient.Builder().socketFactory(BlockedSockets()).build()
        val url = "http://127.0.0.1:${server.port}/".toHttpUrl()
        WebDavSession(conn, client, url, HttpAuth("", "", conn.host, server.port)).use { s ->
            for (upload in listOf<() -> Unit>(
                { s.writeWithReceipt("/file") { error("The contents were asked for") } },
                { s.openOutput("/file", append = false).use { it.write(1) } },
            )) {
                val e = assertThrows(FsException::class.java) { upload() }
                assertEquals(FsError.DISCONNECTED, e.error)
                assertTrue("${e.cause}", e.cause is LocalNetworkPause)
            }
        }
        assertEquals(emptyList<String>(), server.requests)
    }

    @Test fun aJobGoesOnWithTheSameRequestAfterResume() = ClosingServer(idleMillis = 30_000).use { server ->
        val blocked = AtomicInteger()
        val sockets = object : SocketFactory() {
            override fun createSocket(): Socket = object : Socket() {
                override fun connect(endpoint: SocketAddress?, timeout: Int) {
                    if (blocked.getAndDecrement() > 0) throw LocalNetworkBlocked(null)
                    super.connect(endpoint, timeout)
                }
            }
            override fun createSocket(host: String, port: Int): Socket = error("Not used")
            override fun createSocket(host: InetAddress, port: Int): Socket = error("Not used")
            override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = error("Not used")
            override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = error("Not used")
        }
        val conn = Connection("blocked", Protocol.WEBDAV, "label", "127.0.0.1")
        val prompts = mutableListOf<String>()
        val job = RemoteCancellation().apply { hold = { prompts += it; true } }
        WebDavSession(conn, OkHttpClient.Builder().socketFactory(sockets).build(), "http://127.0.0.1:${server.port}/".toHttpUrl(),
            HttpAuth("", "", conn.host, server.port)).use { s ->
            blocked.set(2)
            job.run { s.writeWithReceipt("/file") { it.write(1) } }
            assertEquals("Resumed once without the permission", 2, prompts.size)
            assertEquals(2, job.holds)
            assertEquals(listOf("1 PUT"), server.requests)
        }
        WebDavSession(conn, OkHttpClient.Builder().socketFactory(sockets).build(), "http://127.0.0.1:${server.port}/".toHttpUrl(),
            HttpAuth("", "", conn.host, server.port)).use { s ->
            blocked.set(Int.MAX_VALUE)
            // There the job has a file to put back, and says so itself.
            assertThrows(FsException::class.java) { job.run { job.withoutHold { s.mkdir("/a") } } }
            assertThrows(FsException::class.java) { job.shelter().run { s.mkdir("/a") } }
        }
        assertEquals(2, prompts.size)
        assertEquals(listOf("1 PUT"), server.requests)
    }

    @Test fun anUploadThatBeganStaysUnconfirmedAndIsNotRepeated() = ClosingServer(idleMillis = 30_000).use { server ->
        server.answers = false
        session(server) { s ->
            val e = assertThrows(FsException::class.java) { s.writeWithReceipt("/file") { it.write(1) } }
            assertEquals(FsError.IO, e.error)
            assertTrue(e.userMessage, e.userMessage.startsWith("Upload not confirmed"))
        }
        assertEquals(listOf("1 PUT"), server.requests)
    }

    /** The request can be sent, but then the connection is blocked: no answer arrives. */
    private class BlockedAnswers : SocketFactory() {
        override fun createSocket(): Socket = object : Socket() {
            override fun getInputStream(): InputStream = object : InputStream() {
                override fun read(): Int = throw LocalNetworkBlocked(null)
            }
        }
        override fun createSocket(host: String, port: Int): Socket = error("Not used")
        override fun createSocket(host: InetAddress, port: Int): Socket = error("Not used")
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = error("Not used")
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = error("Not used")
    }

    @Test fun anUploadThatWasBlockedAfterItBeganStaysUnconfirmed() = ClosingServer(idleMillis = 30_000).use { server ->
        val conn = Connection("blocked", Protocol.WEBDAV, "label", "127.0.0.1")
        val client = OkHttpClient.Builder().socketFactory(BlockedAnswers()).build()
        val url = "http://127.0.0.1:${server.port}/".toHttpUrl()
        WebDavSession(conn, client, url, HttpAuth("", "", conn.host, server.port)).use { s ->
            for (upload in listOf<() -> Unit>(
                { s.writeWithReceipt("/file") { it.write(1) } },
                { s.openOutput("/file", append = false).use { it.write(1) } },
            )) {
                val e = assertThrows(FsException::class.java) { upload() }
                assertEquals(FsError.IO, e.error)
                assertTrue(e.userMessage, e.userMessage.startsWith("Upload not confirmed"))
            }
        }
    }
}
