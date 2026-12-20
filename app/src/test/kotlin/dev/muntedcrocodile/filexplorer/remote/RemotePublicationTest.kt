// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import com.sun.net.httpserver.HttpServer
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CompletableFuture
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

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

    @Test fun smbRejectsAlternatePathsStreamsAndDeviceAliases() {
        for (name in listOf("notes\\draft", "a/b", "a:b", "a\tb", "a\u007fb", "a.", "a ", "CoN",
            "nul.txt", "AUX.", "prn", "COM1", "Lpt9.pdf", "CONIN$", "CONOUT$", "COM¹", "LPT².txt")) {
            assertEquals(name, FsError.INVALID, assertThrows(FsException::class.java) { validateSmbName(name) }.error)
        }
        for (name in listOf("com10", "auxiliary", ".stage", "notes 1.txt")) validateSmbName(name)
        assertThrows(FsException::class.java) { SmbSession.smbPath("/ok/notes\\draft") }
        assertThrows(FsException::class.java) { SmbSession.smbPath("/nul.txt/file") }
        assertEquals("dir\\real.txt", SmbSession.smbPath("/dir/real.txt"))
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

    private data class Reply(val code: Int, val body: String = "", val headers: Map<String, String> = emptyMap(),
        val chunked: Boolean = false)
    private data class Request(val method: String, val path: String, val headers: com.sun.net.httpserver.Headers)
    private val requests = CopyOnWriteArrayList<Request>()
    private val bodyStarted = CountDownLatch(1)
    private val bodyAborted = CountDownLatch(1)

    /** Real HTTP calls exercise OkHttp's follow-up and streaming behavior. Bound to loopback only. */
    private fun withServer(reply: (Request) -> Reply, block: (WebDavSession) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                val request = Request(it.requestMethod, it.requestURI.path, it.requestHeaders)
                requests += request
                try {
                    it.requestBody.use { body ->
                        if (body.read() >= 0) bodyStarted.countDown()
                        body.readBytes()
                    }
                } catch (_: IOException) {
                    bodyAborted.countDown()
                    return@use
                }
                val response = reply(request)
                response.headers.forEach { (key, value) -> it.responseHeaders.add(key, value) }
                val bytes = response.body.toByteArray()
                it.sendResponseHeaders(response.code, if (response.chunked) 0 else if (bytes.isEmpty()) -1 else bytes.size.toLong())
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

    @Test fun propfindRetriesOnlyTheSameCollectionWithTrailingSlash() {
        for ((code, headers) in listOf(301 to mapOf("Location" to "/folder/"), 308 to emptyMap())) {
            requests.clear()
            withServer({ request ->
                if (request.path == "/folder") Reply(code, headers = headers)
                else Reply(207, resource("/folder/", collection = true))
            }) { session -> assertEquals(EntryType.DIRECTORY, session.stat("/folder").type) }
            assertEquals(listOf("/folder", "/folder/"), requests.map { it.path })
            assertTrue(requests.all { it.method == "PROPFIND" })
        }
    }

    @Test fun propfindRefusesChangedOriginPathAndRepeatedRedirect() {
        for (location in listOf("https://other.test/folder/", "/elsewhere/", "/folder/?query", "/folder/")) {
            requests.clear()
            withServer({ Reply(301, headers = mapOf("Location" to location)) }) { session ->
                assertThrows(FsException::class.java) { session.stat("/folder") }
            }
            assertEquals(if (location == "/folder/") 2 else 1, requests.size)
        }
    }

    @Test fun overLimitEnumerationIsVisibleAsPartialAtTheFileSystemBoundary() {
        val xml = resource("/folder/", collection = true).replace("</multistatus>",
            "<x>" + "a".repeat(20_000) + "</x></multistatus>")
        withServer({ Reply(207, xml) }) { session ->
            val profile = Connection("id", Protocol.WEBDAV, "Example", "localhost")
            val dir = java.nio.file.Files.createTempDirectory("fx-dav-limit").toFile()
            val pool = SessionPool({ profile }, InteractiveCredentials(ConnectionStore(dir, dir, null)), opener = { session })
            try {
                val location = Location.Remote(profile.id, "/folder", profile.address, profile.fingerprint)
                val listing = RemoteFileSystem(pool).list(location)
                assertFalse(listing.complete)
                assertTrue(listing.note.orEmpty().contains("Partial"))
                assertThrows(FsException::class.java) { session.stat("/folder") }
            } finally {
                pool.shutdown()
                dir.deleteRecursively()
            }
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
            assertEquals(FsError.IO, error.error)
            assertTrue(error.message!!.contains("423"))
            assertTrue(error.message!!.contains("/two"))
        }
        val headers = requests.single { it.method == "DELETE" }.headers
        assertEquals("0", headers.getFirst("Depth"))
        assertEquals(tag, headers.getFirst("If-Match"))
        assertEquals("<http://${headers.getFirst("Host")}/one> ([$tag])", headers.getFirst("If"))
    }

    @Test fun member404IsNeverReportedAsMissingRoot() {
        withServer({ if (it.method == "PROPFIND") Reply(207, resource("/one")) else Reply(207, mixed.replace("423", "404")) }) {
            val error = assertThrows(FsException::class.java) { it.delete("/one") }
            assertEquals(FsError.IO, error.error)
            assertTrue(error.message!!.contains("/two"))
            assertTrue(error.message!!.contains("404"))
        }
    }

    @Test fun conflictAndHidden404AfterRollbackAreFailures() {
        withServer({ request ->
            when {
                request.method == "MOVE" -> Reply(201)
                request.path == "/conflict" -> Reply(409)
                request.path == "/folder" -> Reply(207, resource(request.path, collection = true))
                else -> Reply(404)
            }
        }) { session ->
            assertEquals(FsError.IO, assertThrows(FsException::class.java) { session.delete("/conflict") }.error)
            assertEquals(FsError.IO, assertThrows(FsException::class.java) { session.delete("/folder") }.error)
            assertEquals("MOVE", requests.last().method)
            assertTrue(requests.last().headers.getFirst("Destination").endsWith("/folder/"))
            assertEquals(FsError.NOT_FOUND, assertThrows(FsException::class.java) { session.delete("/absent") }.error)
        }
    }

    @Test fun restoreUsesConfirmedBackupWithoutRepeatingFailedPropfind() {
        withServer({ request ->
            when {
                request.method == "MOVE" -> Reply(201)
                request.path == "/.backup" -> Reply(403)
                else -> Reply(207, resource(request.path))
            }
        }) { session ->
            session.publishNoReplace("/original", "/.backup", tag)
            assertThrows(FsException::class.java) { session.stat("/.backup") }
            session.restoreBackup("/.backup", "/original", EntryType.FILE)
        }
        assertEquals(listOf("PROPFIND", "MOVE", "PROPFIND", "MOVE"), requests.map { it.method })
        val restore = requests.last()
        assertEquals("/.backup", restore.path)
        assertEquals("F", restore.headers.getFirst("Overwrite"))
        assertTrue(restore.headers.getFirst("Destination").endsWith("/original"))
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
        val headers = requests[3].headers
        assertEquals("<http://${headers.getFirst("Host")}$privatePath> ([$tag])", headers.getFirst("If"))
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

    @Test fun cancelledCollectionCheckUsesFreshSessionAndPreservesUncertainRecoveryPath() {
        for (restoreStatus in listOf(201, 412)) {
            requests.clear()
            val operation = CompletableFuture<Job>()
            withServer({ request ->
                when {
                    request.method == "MOVE" -> Reply(if (request.path == "/folder/") 201 else restoreStatus)
                    request.headers.getFirst("Depth") == "1" -> {
                        operation.get().cancel()
                        Reply(503)
                    }
                    else -> Reply(207, resource(request.path, collection = true))
                }
            }) { session ->
                val profile = Connection("id", Protocol.WEBDAV, "Example", "localhost")
                val dir = java.nio.file.Files.createTempDirectory("fx-dav-rollback").toFile()
                val pool = SessionPool({ profile }, InteractiveCredentials(ConnectionStore(dir, dir, null)), opener = { session })
                try {
                    val location = Location.Remote(profile.id, "/folder", profile.address, profile.fingerprint)
                    val error = runBlocking {
                        val failure = CompletableDeferred<Throwable?>()
                        val job = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                            failure.complete(runCatching {
                                withRemoteCancellation { RemoteFileSystem(pool).delete(location) }
                            }.exceptionOrNull())
                        }
                        operation.complete(job)
                        job.start()
                        withTimeout(10000) { failure.await() }
                    }
                    assertFalse(session.alive)
                    assertEquals(listOf("PROPFIND", "MOVE", "PROPFIND", "MOVE"), requests.map { it.method })
                    val hidden = requests[2].path.trimEnd('/')
                    val restore = requests.last()
                    assertEquals(hidden, restore.path.trimEnd('/'))
                    assertTrue(restore.headers.getFirst("Destination").endsWith("/folder/"))
                    assertEquals("F", restore.headers.getFirst("Overwrite"))
                    if (restoreStatus == 201) assertTrue(error is java.util.concurrent.CancellationException)
                    else {
                        assertEquals(FsError.IO, (error as FsException).error)
                        assertTrue(error.userMessage.contains(hidden))
                    }
                } finally {
                    pool.shutdown()
                    dir.deleteRecursively()
                }
            }
        }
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
            assertEquals(tag, session.writeWithReceipt("/.stage") { it.write(1) })
        }
        assertEquals(listOf("PUT"), requests.map { it.method })
        assertEquals("*", requests.single().headers.getFirst("If-None-Match"))
    }

    @Test fun receiptRefusesExistingStageAndLegacySaveKeepsItsContract() {
        withServer({ if (it.headers.getFirst("If-None-Match") == "*") Reply(412) else Reply(204) }) { session ->
            val error = assertThrows(FsException::class.java) { session.writeWithReceipt("/.stage") { it.write(1) } }
            assertEquals(FsError.EXISTS, error.error)
            assertFalse(session.replaceContents("/existing") { it.write(2) })
        }
        assertEquals(listOf("/.stage", "/existing"), requests.map { it.path })
        assertNull(requests.last().headers.getFirst("If-None-Match"))
    }

    @Test fun throwingWriterDoesNotFinishAPartialPut() {
        var destination = "original"
        withServer({ destination = "committed"; Reply(201) }) { session ->
            val failure = IOException("injected failure")
            val caught = assertThrows(IOException::class.java) {
                session.writeWithReceipt("/.stage") { out ->
                    out.write(ByteArray(16384))
                    out.flush()
                    assertTrue(bodyStarted.await(10, TimeUnit.SECONDS))
                    throw failure
                }
            }
            assertSame(failure, caught)
            assertTrue(bodyAborted.await(10, TimeUnit.SECONDS))
            assertEquals("original", destination)
        }
    }

    @Test fun chunkedRangeMustMatchTheDeclaredByteCount() {
        withServer({ request ->
            if (request.method == "PROPFIND") Reply(207, resource(request.path))
            else Reply(206, request.path.removePrefix("/"), mapOf("Content-Range" to "bytes 2-4/5"), chunked = true)
        }) { session ->
            for (path in listOf("/23", "/2345")) {
                assertThrows(FsException::class.java) { session.openInput(path, 2).use { it.readBytes() } }
            }
            assertEquals("234", session.openInput("/234", 2).use { String(it.readBytes()) })
        }
    }

    @Test fun moveAccepts204AndBindsTheCurrentEtag() {
        withServer({ if (it.method == "PROPFIND") Reply(207, resource(it.path)) else Reply(204) }) {
            assertTrue(it.moveChangesValidators)
            it.publishNoReplace("/stage", "/new", tag)
        }
        assertEquals(tag, requests.last().headers.getFirst("If-Match"))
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
