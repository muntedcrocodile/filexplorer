// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import com.sun.net.httpserver.HttpServer
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

class RemotePublicationTest {
    @Test fun sftpRejectsUnreportedAndSpecialTypesAndChangedHandles() {
        fun attrs(type: FileMode.Type, size: Long = 7) = FileAttributes.Builder().withType(type).withSize(size).build()
        val regular = attrs(FileMode.Type.REGULAR)
        requireRegular(regular, regular)
        for (type in listOf(FileMode.Type.FIFO_SPECIAL, FileMode.Type.SOCKET_SPECIAL, FileMode.Type.CHAR_SPECIAL,
            FileMode.Type.BLOCK_SPECIAL, FileMode.Type.SYMLINK, FileMode.Type.DIRECTORY)) {
            assertThrows(FsException::class.java) { requireRegular(attrs(type)) }
            assertThrows(FsException::class.java) { requireRegular(attrs(type), regular) }
        }
        assertThrows(FsException::class.java) { requireRegular(FileAttributes.Builder().build()) }
        assertThrows(FsException::class.java) { requireRegular(attrs(FileMode.Type.REGULAR, 3), regular) }
    }

    @Test fun smbRejectsDirectoriesDevicesAndReparsePoints() {
        requireSmbRegular(smbType(0x80, false))
        for (flags in listOf(0x10L, 0x40L, 0x400L, 0x410L)) {
            assertThrows(FsException::class.java) { requireSmbRegular(smbType(flags, false)) }
        }
        assertEquals(EntryType.DIRECTORY, smbType(0, true))
    }

    private val tag = "\"one\""
    private fun resource(path: String, collection: Boolean = false, etag: String = tag) =
        """<multistatus xmlns="DAV:"><response><href>$path</href><propstat><prop>
            <resourcetype>${if (collection) "<collection/>" else ""}</resourcetype>
            <getetag>$etag</getetag><getcontentlength>5</getcontentlength></prop>
            <status>HTTP/1.1 200 OK</status></propstat></response></multistatus>"""

    private val mixed = """<multistatus xmlns="DAV:">
        <response><href>/one</href><status>HTTP/1.1 204 OK</status></response>
        <response><href>/two</href><status>HTTP/1.1 423 Locked</status></response>
        </multistatus>"""

    @Test fun multiStatusRetainsFailuresAndRejectsIncompleteResults() {
        val base = "https://example.org/"
        val results = WebDavXml.parseMutationStatus(mixed.byteInputStream(), base)
        assertEquals(listOf(DavStatus("/one", 204), DavStatus("/two", 423)), results)
        for (bad in listOf(resource("/one"), mixed.replace("423", "oops"), mixed.replace("/two", "https://other.test/two"),
            """<multistatus xmlns="DAV:"/>""")) {
            assertTrue(runCatching { WebDavXml.parseMutationStatus(bad.byteInputStream(), base) }.isFailure)
        }
    }

    private data class Reply(val code: Int, val body: String = "", val headers: Map<String, String> = emptyMap())
    private data class Request(val method: String, val path: String, val headers: com.sun.net.httpserver.Headers)
    private val requests = CopyOnWriteArrayList<Request>()

    /** Real HTTP calls exercise OkHttp's follow-up and streaming behavior. Bound to loopback only. */
    private fun withServer(reply: (Request) -> Reply, block: (WebDavSession) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                val request = Request(it.requestMethod, it.requestURI.path, it.requestHeaders)
                requests += request
                it.requestBody.use { body -> body.readBytes() }
                val response = reply(request)
                response.headers.forEach { (key, value) -> it.responseHeaders.add(key, value) }
                val bytes = response.body.toByteArray()
                it.sendResponseHeaders(response.code, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty()) it.responseBody.use { output -> output.write(bytes) }
            }
        }
        server.start()
        try {
            val port = server.address.port
            val conn = Connection("dav", Protocol.WEBDAV, "Test", "127.0.0.1", port)
            WebDavSession(conn, OkHttpClient(), "http://127.0.0.1:$port/".toHttpUrl(),
                HttpAuth("", "", conn.host, port)).use(block)
        } finally {
            server.stop(0)
        }
    }

    @Test fun mutationsNeverFollowRedirects() {
        withServer({ if (it.path == "/follow") Reply(201) else Reply(302, headers = mapOf("Location" to "/follow")) }) {
            assertThrows(FsException::class.java) { it.createFile("/one") }
        }
        assertEquals(listOf("PUT"), requests.map { it.method })
    }

    @Test fun deletionUsesValidatorsAndFailsOnPartialResult() {
        withServer({ if (it.method == "PROPFIND") Reply(207, resource("/one")) else Reply(207, mixed) }) {
            val error = assertThrows(FsException::class.java) { it.delete("/one") }
            assertEquals(FsError.ACCESS_DENIED, error.error)
            assertTrue(error.message!!.contains("/two"))
        }
        val headers = requests.single { it.method == "DELETE" }.headers
        assertEquals("0", headers.getFirst("Depth"))
        assertEquals(tag, headers.getFirst("If-Match"))
        assertEquals("([$tag])", headers.getFirst("If"))
    }

    @Test fun unvalidatedFileDeletesAreNeverSent() {
        withServer({ Reply(207, when (it.path) {
            "/wrong" -> resource("/other")
            else -> resource(it.path, etag = "W/$tag")
        }) }) { session ->
            for (path in listOf("/wrong", "/weak")) {
                assertThrows(FsException::class.java) { session.delete(path) }
            }
        }
        assertTrue(requests.all { it.method == "PROPFIND" })
    }

    @Test fun childArrivingAtOriginalNameAfterCheckSurvives() {
        var privatePath = ""
        var childPresent = false
        withServer({ request ->
            when (request.method) {
                "MOVE" -> {
                    privatePath = java.net.URI(request.headers.getFirst("Destination")).path
                    Reply(201)
                }
                "PROPFIND" -> {
                    if (request.headers.getFirst("Depth") == "1") childPresent = true
                    Reply(207, resource(request.path, collection = true))
                }
                "DELETE" -> {
                    if (request.path == "/folder/") childPresent = false
                    Reply(204)
                }
                else -> Reply(400)
            }
        }) { it.delete("/folder") }
        assertTrue(privatePath.startsWith("/.fx-delete-"))
        assertEquals(listOf("PROPFIND", "MOVE", "PROPFIND", "DELETE"), requests.map { it.method })
        assertEquals("F", requests[1].headers.getFirst("Overwrite"))
        assertEquals(privatePath, requests[2].path)
        assertEquals(privatePath, requests[3].path)
        assertEquals("([$tag])", requests[3].headers.getFirst("If"))
        assertTrue(childPresent)
    }

    @Test fun nonEmptyMovedCollectionIsRestoredWithoutDelete() {
        withServer({ request ->
            if (request.method == "MOVE") Reply(201) else {
                val listing = resource(request.path, true)
                val child = resource(request.path + "new").substringAfter("DAV:\">").substringBefore("</multistatus>")
                Reply(207, if (request.headers.getFirst("Depth") == "1")
                    listing.replace("</multistatus>", child + "</multistatus>") else listing)
            }
        }) { session ->
            assertEquals(FsError.NOT_EMPTY, assertThrows(FsException::class.java) { session.delete("/folder") }.error)
        }
        assertEquals(listOf("PROPFIND", "MOVE", "PROPFIND", "MOVE"), requests.map { it.method })
        assertEquals("F", requests.last().headers.getFirst("Overwrite"))
        assertTrue(requests.last().headers.getFirst("Destination").endsWith("/folder/"))
    }

    @Test fun incompleteListingNeverTriggersDelete() {
        withServer({ request ->
            when {
                request.method == "MOVE" -> Reply(201)
                request.headers.getFirst("Depth") == "1" -> Reply(207, resource(request.path, true).replace(
                    "</multistatus>", "<response><href>/child</href><status>HTTP/1.1 403 Forbidden</status></response></multistatus>"))
                else -> Reply(207, resource(request.path, true))
            }
        }) { session -> assertThrows(FsException::class.java) { session.delete("/folder") } }
        assertEquals(listOf("PROPFIND", "MOVE", "PROPFIND", "MOVE"), requests.map { it.method })
    }

    @Test fun failedCollectionDeleteAndRestoreReportsPrivateName() {
        withServer({ request ->
            when (request.method) {
                "MOVE" -> Reply(if (request.path == "/folder/") 201 else 412)
                "DELETE" -> Reply(207, mixed)
                else -> Reply(207, resource(request.path, collection = true))
            }
        }) { session ->
            val error = assertThrows(FsException::class.java) { session.delete("/folder") }
            val hidden = requests.single { it.method == "DELETE" }.path.trimEnd('/')
            assertTrue(error.message!!.contains(hidden))
        }
        assertEquals("MOVE", requests.last().method)
        assertEquals("F", requests.last().headers.getFirst("Overwrite"))
    }

    @Test fun moveIsConditionalAndRefusesCollision() {
        withServer({ if (it.method == "PROPFIND") Reply(207, resource("/stage")) else Reply(412) }) {
            val error = assertThrows(FsException::class.java) { it.publishNoReplace("/stage", "/target", tag) }
            assertEquals(FsError.EXISTS, error.error)
        }
        val headers = requests.single { it.method == "MOVE" }.headers
        assertEquals("F", headers.getFirst("Overwrite"))
        assertEquals(tag, headers.getFirst("If-Match"))
    }

    @Test fun writeReceiptBelongsToThisUpload() {
        withServer({ Reply(201, headers = mapOf("ETag" to tag)) }) { session ->
            assertEquals(tag, session.writeWithReceipt("/file") { it.write(1) })
        }
        assertEquals(listOf("PUT"), requests.map { it.method })
    }

    @Test fun validatesRangesAndRefusesEofDuringFallbackSkip() {
        withServer({ request ->
            when {
                request.method == "PROPFIND" -> Reply(207, resource(request.path))
                request.path == "/wrong" -> Reply(206, "123", mapOf("Content-Range" to "bytes 1-3/5"))
                request.path == "/correct" -> Reply(206, "234", mapOf("Content-Range" to "bytes 2-4/5"))
                request.path == "/short" -> Reply(200, "0")
                request.path == "/changed" -> Reply(200, "01234", mapOf("ETag" to "\"two\""))
                else -> Reply(200, "01234")
            }
        }) { session ->
            for (path in listOf("/wrong", "/short", "/changed")) {
                assertThrows(FsException::class.java) { session.openInput(path, 2).close() }
            }
            for (path in listOf("/correct", "/ignored")) {
                assertEquals("234", session.openInput(path, 2).use { String(it.readBytes()) })
            }
        }
        assertTrue(requests.filter { it.method == "GET" }.all { it.headers.getFirst("If-Match") == tag })
    }
}
