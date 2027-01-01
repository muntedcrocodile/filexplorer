// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsServer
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
import net.schmizz.sshj.sftp.Response.StatusCode
import net.schmizz.sshj.sftp.SFTPException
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
    @Test fun sftpV3FailureRequiresPositiveCollisionEvidence() {
        val failure = SFTPException(StatusCode.FAILURE, "rename failed")
        for (confirmed in listOf(true, false, null)) {
            var checks = 0
            val error = assertThrows(Exception::class.java) {
                sftpRenameExclusive("/target", {
                    if (++checks == 1) false else confirmed ?: throw IOException("stat failed")
                }) { throw failure }
            }
            assertEquals(2, checks)
            if (confirmed == true) assertEquals(FsError.EXISTS, (error as FsException).error)
            else assertSame(failure, error)
        }
        val denied = SFTPException(StatusCode.PERMISSION_DENIED, "denied")
        var checks = 0
        assertSame(denied, assertThrows(SFTPException::class.java) {
            sftpRenameExclusive("/target", { ++checks > 1 }) { throw denied }
        })
        assertEquals(1, checks)
        assertEquals(FsError.EXISTS, assertThrows(FsException::class.java) {
            sftpRenameExclusive("/target", { true }) { fail("occupied target") }
        }.error)
    }

    @Test fun smbBackupCleanupChecksTheLockedHandleAndKeepsConcurrentEdits() {
        val backup = RemoteStat("/saved", "saved", EntryType.FILE, size = 3, modified = 10, changed = 11, inode = 91)
        for (actual in listOf(backup, backup.copy(size = 4), backup.copy(modified = 12), backup.copy(changed = 13),
            backup.copy(inode = 92), backup.copy(inode = null), backup.copy(type = EntryType.OTHER))) {
            val events = mutableListOf<String>()
            val handle = AutoCloseable { events += "close" }
            val failure = runCatching {
                deleteSmbBackup(backup.path, backup, open = { access, sharing, options ->
                    assertEquals(setOf(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES), access)
                    assertEquals(setOf(SMB2ShareAccess.FILE_SHARE_READ), sharing)
                    assertTrue(SMB2CreateOptions.FILE_OPEN_REPARSE_POINT in options)
                    assertTrue(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE in options)
                    events += "open"
                    handle
                }, stat = {
                    assertSame(handle, it)
                    events += "stat"
                    actual
                }, markDeleted = {
                    assertSame(handle, it)
                    events += "delete"
                })
            }.exceptionOrNull()
            if (actual == backup) {
                assertNull(failure)
                assertEquals(listOf("open", "stat", "delete", "close"), events)
            } else {
                assertTrue(failure is FsException)
                assertEquals(listOf("open", "stat", "close"), events)
            }
        }
    }

    @Test fun smbValidatorOnlyBackupCleanupStillLocksAndRefusesNonFiles() {
        val backup = RemoteStat("/saved", "saved", EntryType.FILE, size = 3, modified = 10)
        for (actual in listOf(backup, backup.copy(size = 4, inode = 5), backup.copy(type = EntryType.OTHER),
            backup.copy(type = EntryType.DIRECTORY), backup.copy(type = EntryType.SYMLINK))) {
            val events = mutableListOf<String>()
            val handle = AutoCloseable { events += "close" }
            val failure = runCatching {
                deleteSmbBackup(backup.path, null, open = { access, sharing, options ->
                    assertEquals(setOf(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES), access)
                    assertEquals(setOf(SMB2ShareAccess.FILE_SHARE_READ), sharing)
                    assertTrue(SMB2CreateOptions.FILE_OPEN_REPARSE_POINT in options)
                    assertTrue(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE in options)
                    events += "open"
                    handle
                }, stat = { events += "stat"; actual }, markDeleted = { events += "delete" })
            }.exceptionOrNull()
            if (actual.type == EntryType.FILE) {
                assertNull(failure)
                assertEquals(listOf("open", "stat", "delete", "close"), events)
            } else {
                assertTrue(failure is FsException)
                assertEquals(listOf("open", "stat", "close"), events)
            }
        }
    }

    @Test fun smbBackupSharingViolationIsReportedWithoutDeleting() {
        val backup = RemoteStat("/saved", "saved", EntryType.FILE, size = 3, modified = 10)
        val failure = assertThrows(SMBApiException::class.java) {
            deleteSmbBackup<AutoCloseable>(backup.path, backup, open = { _, sharing, _ ->
                assertEquals(setOf(SMB2ShareAccess.FILE_SHARE_READ), sharing)
                throw SMBApiException(NtStatus.STATUS_SHARING_VIOLATION.value, SMB2MessageCommandCode.SMB2_CREATE, null)
            }, stat = { error("no handle") }, markDeleted = { fail("backup must survive") })
        }
        val mapped = SmbSession.smbError(backup.path, failure)
        assertEquals(FsError.IO, mapped.error)
        assertTrue(mapped.userMessage.contains("in use") && mapped.userMessage.contains(backup.path))
    }

    @Test fun smbDeleteChecksAndDeletesOnOneNoFollowHandle() {
        for (flags in listOf(0x80L, 0x10L, 0x400L, 0x410L)) {
            var closed = false
            var deleted = false
            val handle = AutoCloseable { closed = true }
            val error = runCatching {
                deleteSmbEntry(open = { access, options ->
                    assertTrue(AccessMask.DELETE in access)
                    assertTrue(SMB2CreateOptions.FILE_OPEN_REPARSE_POINT in options)
                    handle
                }, type = {
                    assertSame(handle, it)
                    smbType(flags, false)
                }, markDeleted = {
                    assertFalse(closed)
                    assertSame(handle, it)
                    deleted = true
                })
            }.exceptionOrNull()
            assertTrue(closed)
            if (flags and 0x400L != 0L) {
                assertEquals(FsError.UNSUPPORTED, (error as FsException).error)
                assertFalse(deleted)
            } else {
                assertNull(error)
                assertTrue(deleted)
            }
        }
    }

    @Test fun smbStageRequiresFullWriteFlushAndClose() {
        for (failure in listOf("short", "flush", "close", "none")) {
            val events = mutableListOf<String>()
            val output = smbOutput("/stage", 4, { _, _, _, size ->
                events += "write"
                if (failure == "short") 1L else size.toLong()
            }, {
                events += "flush"
                if (failure == "flush") throw IOException("flush failed")
            }, {
                events += "close"
                if (failure == "close") throw IOException("close failed")
            })
            val error = runCatching { output.use { it.write(ByteArray(4)) } }.exceptionOrNull()
            if (failure == "none") assertNull(error) else assertTrue(error is FsException)
            assertEquals(if (failure == "short") listOf("write", "close") else listOf("write", "flush", "close"), events)
        }
    }

    @Test fun sftpRejectsUnreportedAndSpecialTypesAndChangedHandles() {
        fun attrs(type: FileMode.Type, size: Long = 7) = FileAttributes.Builder().withType(type).withSize(size).build()
        val regular = attrs(FileMode.Type.REGULAR)
        requireRegular(regular, regular)
        val link = assertThrows(FsException::class.java) { requireRegular(attrs(FileMode.Type.SYMLINK)) }
        assertEquals("This is a symbolic link. Open the file it points to if it still exists.", link.userMessage)
        for (type in listOf(FileMode.Type.FIFO_SPECIAL, FileMode.Type.SOCKET_SPECIAL, FileMode.Type.CHAR_SPECIAL,
            FileMode.Type.BLOCK_SPECIAL, FileMode.Type.SYMLINK, FileMode.Type.DIRECTORY)) {
            assertThrows(FsException::class.java) { requireRegular(attrs(type)) }
            assertThrows(FsException::class.java) { requireRegular(attrs(type), regular) }
        }
        assertThrows(FsException::class.java) { requireRegular(FileAttributes.Builder().build()) }
        assertThrows(FsException::class.java) { requireRegular(attrs(FileMode.Type.REGULAR, 3), regular) }
    }

    @Test fun smbExplicitFlushFailureCannotBeRetriedAsSuccessfulClose() {
        var flushes = 0
        var closed = false
        val output = smbOutput("/stage", 4, { _, _, _, n -> n.toLong() }, {
            if (++flushes == 1) throw IOException("flush failed")
        }, { closed = true })
        output.write(1)
        assertEquals(FsError.DISCONNECTED, assertThrows(FsException::class.java) { output.flush() }.error)
        assertThrows(FsException::class.java) { output.close() }
        assertEquals(1, flushes)
        assertTrue(closed)
    }

    @Test fun smbRejectsDirectoriesDevicesAndReparsePoints() {
        requireSmbRegular(smbType(0x80, false))
        for (flags in listOf(0x10L, 0x40L, 0x400L, 0x410L)) {
            assertThrows(FsException::class.java) { requireSmbRegular(smbType(flags, false)) }
        }
        assertEquals(EntryType.DIRECTORY, smbType(0, true))
    }

    @Test fun smbRejectsAlternatePathsStreamsAndDeviceAliases() {
        validateSmbName("x".repeat(255))
        assertEquals(FsError.INVALID, assertThrows(FsException::class.java) { validateSmbName("x".repeat(256)) }.error)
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

    /** What [resource] reports for a file. */
    private fun tagged(path: String, type: EntryType = EntryType.FILE) = dev.muntedcrocodile.filexplorer.fs.Entry(
        Location.Remote("dav", path), path.removePrefix("/"), type, size = 5, etag = tag)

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

    /** Ephemeral loopback TLS certificate so the real HTTPS-only authenticator runs. */
    private fun tlsClient(server: HttpsServer): OkHttpClient {
        val keys = java.security.KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val subject = org.bouncycastle.asn1.x500.X500Name("CN=127.0.0.1")
        val now = System.currentTimeMillis()
        val builder = org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder(
            subject, java.math.BigInteger.ONE, java.util.Date(now - 60000), java.util.Date(now + 3600000), subject, keys.public)
        builder.addExtension(org.bouncycastle.asn1.x509.Extension.subjectAlternativeName, false,
            org.bouncycastle.asn1.x509.GeneralNames(org.bouncycastle.asn1.x509.GeneralName(
                org.bouncycastle.asn1.x509.GeneralName.iPAddress, "127.0.0.1")))
        val signed = builder.build(org.bouncycastle.operator.jcajce.JcaContentSignerBuilder("SHA256withECDSA").build(keys.private))
        val cert = org.bouncycastle.cert.jcajce.JcaX509CertificateConverter().getCertificate(signed)
        val store = java.security.KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("server", keys.private, charArrayOf(), arrayOf(cert))
            setCertificateEntry("trusted", cert)
        }
        val km = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm())
        km.init(store, charArrayOf())
        val tm = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
        tm.init(store)
        val context = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(km.keyManagers, tm.trustManagers, null) }
        server.httpsConfigurator = com.sun.net.httpserver.HttpsConfigurator(context)
        return OkHttpClient.Builder().sslSocketFactory(context.socketFactory,
            tm.trustManagers.filterIsInstance<javax.net.ssl.X509TrustManager>().single()).build()
    }

    /** Real HTTP calls exercise OkHttp's follow-up and streaming behavior. Bound to loopback only. */
    private fun withServer(
        reply: (Request) -> Reply, tls: Boolean = false, onAuthenticated: (() -> Unit)? = null,
        block: (WebDavSession) -> Unit,
    ) {
        val address = InetSocketAddress("127.0.0.1", 0)
        val server = if (tls) HttpsServer.create(address, 0) else HttpServer.create(address, 0)
        val client = if (server is HttpsServer) tlsClient(server) else OkHttpClient()
        val scheme = if (tls) "https" else "http"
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
            WebDavSession(conn, client, "$scheme://127.0.0.1:$port/".toHttpUrl(),
                HttpAuth("", "", conn.host, port, onAuthenticated)).use(block)
        } finally {
            server.stop(0)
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

    @Test fun cancelledCollectionCheckUsesFreshSessionAndPreservesUncertainRecoveryPath() {
        for (restoreStatus in listOf(201, 412)) {
            requests.clear()
            val operation = CompletableFuture<Job>()
            val isolationName = webDavIsolationName("folder")
            withServer({ request ->
                when {
                    request.method == "MOVE" -> Reply(if (request.path == "/folder/") 201 else restoreStatus)
                    request.path != "/folder/" && request.headers.getFirst("Depth") == "1" -> {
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
                                withRemoteCancellation { RemoteFileSystem(pool).delete(location, isolationName, tagged("/folder", EntryType.DIRECTORY).copy(location = location)) }
                            }.exceptionOrNull())
                        }
                        operation.complete(job)
                        job.start()
                        withTimeout(10000) { failure.await() }
                    }
                    assertFalse(session.alive)
                    assertEquals(listOf("PROPFIND", "MOVE", "PROPFIND", "MOVE"), requests.map { it.method })
                    val hidden = requests[2].path.trimEnd('/')
                    assertEquals("/$isolationName", hidden)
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

    @Test fun isolationNameIsBoundedDeterministicAndPassedToTheServerExactly() {
        for (name in listOf("x".repeat(255), "📁".repeat(63), " ".repeat(230) + "end")) {
            val prefix = webDavDeletePrefix(name)
            val hidden = webDavIsolationName(name)
            assertTrue(hidden.startsWith(prefix))
            assertNotEquals(hidden, webDavIsolationName(name))
            assertNotEquals(prefix, webDavDeletePrefix(name + "z"))
            assertTrue("https://a/".toHttpUrl().newBuilder().addPathSegment(hidden).build().encodedPath.length <= 256)
            assertFalse(hidden.contains('\uFFFD'))
        }
        val folder = "x".repeat(255)
        val requested = webDavIsolationName(folder)
        withServer({ request ->
            when (request.method) {
                "MOVE" -> Reply(201)
                "DELETE" -> Reply(204)
                else -> Reply(207, resource(request.path, true))
            }
        }) { session ->
            val seen = tagged("/$folder", EntryType.DIRECTORY)
            assertThrows(FsException::class.java) { session.deleteObserved("/$folder", seen, "../wrong") }
            session.deleteObserved("/$folder", seen, requested)
        }
        assertTrue(requests.single { it.method == "MOVE" }.headers.getFirst("Destination").endsWith("/$requested/"))
        assertEquals("/$requested/", requests.single { it.method == "DELETE" }.path)
    }

    @Test fun depthBoundAppliesToBothStreamingParsers() {
        val url = "https://example.org/"
        fun nested(levels: Int) = mixed.replace("</multistatus>",
            "<x a='>'>".repeat(levels) + "</x>".repeat(levels) + "</multistatus>")
        val deep = nested(WebDavXml.MAX_DEPTH)
        assertFalse(WebDavXml.listing(deep.byteInputStream(), url).complete)
        assertThrows(IllegalArgumentException::class.java) { WebDavXml.parseMutationStatus(deep.byteInputStream(), url) }
        val valid = nested(WebDavXml.MAX_DEPTH - 1).replace("</multistatus>", "<!-- <x> --><?test <y>?><![CDATA[<tag>]]></multistatus>")
        assertEquals(2, WebDavXml.parseMutationStatus(valid.byteInputStream(), url).size)
        withServer({ req ->
            if (req.path == "/file" && req.method == "PROPFIND") Reply(207, resource("/file")) else Reply(207, deep)
        }) { session ->
            assertEquals(FsError.IO, assertThrows(FsException::class.java) { session.stat("/deep") }.error)
            assertEquals(FsError.IO, assertThrows(FsException::class.java) { session.delete("/file") }.error)
        }
    }

    @Test fun firstAuthenticatedChildCommitsOnceAfterAnonymousRoot() {
        var count = 0
        withServer({ req ->
            when {
                req.path == "/" -> Reply(207, resource("/", collection = true))
                req.headers.getFirst("Authorization") == null ->
                    Reply(401, headers = mapOf("WWW-Authenticate" to """Basic realm="fixture""""))
                else -> Reply(207, resource(req.path))
            }
        }, tls = true, onAuthenticated = { count++ }) { session ->
            session.stat("/")
            assertEquals(0, count)
            session.stat("/protected")
            assertEquals(1, count)
            session.stat("/next")
            assertEquals(1, count)
        }
    }

    @Test fun authenticatedMutationsOnlyRetryOnceForStaleDigest() {
        val digest = """Digest realm="fixture", nonce="first", qop="auth", algorithm=SHA-256"""
        for (stale in listOf(false, true)) {
            requests.clear()
            val challenge = if (stale) digest.replace("first", "next") + ", stale=true" else digest
            withServer({ req ->
                when {
                    req.method == "PROPFIND" && req.headers.getFirst("Authorization") == null ->
                        Reply(401, headers = mapOf("WWW-Authenticate" to digest))
                    req.method == "PROPFIND" -> Reply(207, resource(req.path))
                    else -> Reply(401, headers = mapOf("WWW-Authenticate" to challenge))
                }
            }, tls = true) { session ->
                session.stat("/one")
                assertEquals("Digest", session.auth.scheme)
                fun refused(action: () -> Unit) {
                    assertEquals(FsError.AUTH, assertThrows(FsException::class.java) { action() }.error)
                }
                refused { session.rename("/one", "/two") }
                refused { session.delete("/one") }
                refused { session.mkdir("/dir") }
                refused { session.createFile("/new") }
            }
            val mutations = requests.filter { it.method != "PROPFIND" }
            val methods = listOf("MOVE", "DELETE", "MKCOL", "PUT")
            assertEquals(methods.flatMap { method -> List(if (stale) 2 else 1) { method } }, mutations.map { it.method })
            assertTrue(mutations.all { it.headers.getFirst("Authorization").startsWith("Digest ") })
        }
    }

    @Test fun webDavCreatePointsToTheParentWhenTheServerCannotFindIt() {
        for (code in listOf(404, 409, 410)) withServer({ Reply(code) }) { session ->
            for (create in listOf(session::mkdir, session::createFile)) {
                val error = assertThrows(FsException::class.java) { create("/parent/new") }
                assertEquals(if (code == 409) FsError.IO else FsError.NOT_FOUND, error.error)
                assertEquals("Check that the folder \"/parent\" still exists. Refresh and try again.", error.userMessage)
            }
        }
    }

    @Test fun unauthenticatedCreateCanAnswerOneChallenge() {
        withServer({ req ->
            if (req.headers.getFirst("Authorization") == null)
                Reply(401, headers = mapOf("WWW-Authenticate" to """Basic realm="fixture""""))
            else Reply(201)
        }, tls = true) { it.createFile("/new") }
        assertEquals(listOf("PUT", "PUT"), requests.map { it.method })
        assertNull(requests.first().headers.getFirst("Authorization"))
        assertTrue(requests.last().headers.getFirst("Authorization").startsWith("Basic "))
    }

    @Test fun mutationsNeverFollowRedirectsOrRetry503() {
        for (response in listOf(Reply(302, headers = mapOf("Location" to "/follow")),
            Reply(503, headers = mapOf("Retry-After" to "0")))) {
            requests.clear()
            withServer({ if (it.method == "PROPFIND") Reply(207, resource(it.path)) else response }) {
                assertThrows(FsException::class.java) { it.rename("/one", "/two") }
                assertThrows(FsException::class.java) { it.delete("/one") }
                assertThrows(FsException::class.java) { it.mkdir("/dir") }
                assertThrows(FsException::class.java) { it.createFile("/one") }
            }
            assertEquals(listOf("MOVE", "DELETE", "MKCOL", "PUT"),
                requests.map { it.method }.filter { it != "PROPFIND" })
            assertTrue(requests.none { it.path == "/follow" })
        }
    }

    /** OkHttp would repeat a read by itself and send the password again. */
    @Test fun aReadAnsweredWith503SendsThePasswordOnce() {
        for (method in listOf("PROPFIND", "GET")) {
            requests.clear()
            withServer({ req ->
                when {
                    req.method != method -> Reply(207, resource(req.path))
                    req.headers.getFirst("Authorization") == null ->
                        Reply(401, headers = mapOf("WWW-Authenticate" to """Basic realm="fixture""""))
                    else -> Reply(503, headers = mapOf("Retry-After" to "0"))
                }
            }, tls = true) { session ->
                val e = assertThrows(FsException::class.java) { session.openInput("/one", 0).close() }
                assertEquals(FsError.IO, e.error)
            }
            assertEquals(method, 1, requests.count { it.headers.getFirst("Authorization") != null })
        }
    }

    @Test fun propfindFollowsOnlyOneSameOriginAddedSlash() {
        withServer({ req ->
            when (req.path) {
                "/permanent" -> Reply(301, headers = mapOf("Location" to "/permanent/"))
                "/canonical" -> Reply(308, headers = mapOf("Location" to "/canonical/"))
                "/missing" -> Reply(308)
                "/other" -> Reply(301, headers = mapOf("Location" to "/elsewhere/"))
                "/foreign" -> Reply(301, headers = mapOf("Location" to "http://127.0.0.1:1/foreign/"))
                "/loop", "/loop/" -> Reply(308, headers = mapOf("Location" to "/loop/"))
                else -> Reply(207, resource(req.path, true))
            }
        }) { session ->
            for (path in listOf("/permanent", "/canonical")) {
                assertEquals(EntryType.DIRECTORY, session.stat(path).type)
            }
            for (path in listOf("/other", "/foreign", "/loop", "/missing")) {
                assertThrows(FsException::class.java) { session.stat(path) }
            }
        }
        assertTrue(requests.all { it.method == "PROPFIND" && it.headers.getFirst("Depth") == "0" })
        assertEquals(listOf("/permanent", "/permanent/", "/canonical", "/canonical/", "/other", "/foreign",
            "/loop", "/loop/", "/missing"), requests.map { it.path })
    }

    @Test fun statRequiresExactlyOneMatchingEncodedHref() {
        withServer({ req -> Reply(207, when (req.path) {
            "/duplicate", "/extra" -> resource(req.path).substringBefore("</multistatus>") +
                resource(if (req.path == "/duplicate") req.path else "/another").substringAfter("DAV:\">")
            "/a;b" -> resource("/a%3Bb")
            "/plain" -> resource("/plain/")
            "/folder" -> resource("/folder/", true)
            else -> resource("/%78")
        }) }) { session ->
            for (path in listOf("/duplicate", "/extra", "/a;b", "/plain")) {
                assertThrows(FsException::class.java) { session.stat(path) }
            }
            assertEquals("/x", session.stat("/x").path)
            assertEquals(EntryType.DIRECTORY, session.stat("/folder").type)
        }
    }

    @Test fun mutationCannotConfirmAFileUsingADifferentEncodedHref() {
        withServer({ req ->
            val href = if (req.path == "/a;b") "/a%3bb" else "/plain/"
            if (req.method == "PROPFIND") Reply(207, resource(req.path))
            else Reply(207, """<multistatus xmlns="DAV:"><response><href>$href</href>
                <status>HTTP/1.1 204 OK</status></response></multistatus>""")
        }) { session ->
            for (path in listOf("/a;b", "/plain")) assertThrows(FsException::class.java) { session.delete(path) }
        }
    }

    @Test fun bothMultiStatusParsersRejectLargeBodiesAndDeclarations() {
        val base = "https://example.org/"
        fun reject(bytes: ByteArray) {
            assertTrue(runCatching { WebDavXml.listing(bytes.inputStream(), base) }
                .fold({ !it.complete && it.resources.isEmpty() }, { it is IllegalArgumentException }))
            assertThrows(IllegalArgumentException::class.java) { WebDavXml.parseMutationStatus(bytes.inputStream(), base) }
        }
        reject(ByteArray(WebDavXml.MAX_BYTES + 1) { ' '.code.toByte() })
        for (encoding in listOf(Charsets.UTF_8, Charsets.UTF_16, Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            for (prefix in listOf("<!DOCTYPE multistatus>", "<!ENTITY e 'test'>")) {
                reject((prefix + mixed).toByteArray(encoding))
            }
            assertEquals(2, WebDavXml.parseMutationStatus(mixed.toByteArray(encoding).inputStream(), base).size)
        }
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
                request.path.trimEnd('/') == "/folder" -> Reply(207, resource(request.path, collection = true))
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
            session.publishNoReplace("/original", "/.backup", tagged("/original"))
            assertThrows(FsException::class.java) { session.stat("/.backup") }
            session.restoreBackup("/.backup", "/original", EntryType.FILE)
        }
        assertEquals(listOf("PROPFIND", "MOVE", "PROPFIND", "MOVE"), requests.map { it.method })
        val restore = requests.last()
        assertEquals("/.backup", restore.path)
        assertEquals("F", restore.headers.getFirst("Overwrite"))
        assertTrue(restore.headers.getFirst("Destination").endsWith("/original"))
    }

    @Test fun conflictingSuccessfulPropertiesCannotAuthorizeAFileDelete() {
        val file = resource("/item")
        val collection = "<resourcetype><collection/></resourcetype>"
        fun extra(prop: String) = file.replace("</response>",
            "<propstat><prop>$prop</prop><status>HTTP/1.1 200 OK</status></propstat></response>")
        for (xml in listOf(file.replace("<prop>", "<prop>$collection"), extra(collection),
            extra("<getetag>other</getetag>"), extra("<getcontentlength>6</getcontentlength>"))) {
            val listing = WebDavXml.listing(xml.byteInputStream(), "https://example.org/")
            assertFalse(listing.complete)
            assertTrue(listing.resources.isEmpty())
            withServer({ Reply(207, xml) }) { session ->
                assertEquals(FsError.IO, assertThrows(FsException::class.java) { session.delete("/item") }.error)
            }
        }
        assertTrue(requests.all { it.method == "PROPFIND" })
        assertTrue(WebDavXml.listing(extra("<resourcetype/>").byteInputStream(), "https://example.org/").complete)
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
                    if (request.path == privatePath) childPresent = true
                    Reply(207, resource(request.path, collection = true))
                }
                "DELETE" -> {
                    if (request.path == "/folder/") childPresent = false
                    Reply(204)
                }
                else -> Reply(400)
            }
        }) { it.delete("/folder") }
        assertTrue(privatePath.startsWith("/" + webDavDeletePrefix("folder")))
        assertEquals(listOf("PROPFIND", "PROPFIND", "MOVE", "PROPFIND", "DELETE"), requests.map { it.method })
        assertEquals("1", requests[1].headers.getFirst("Depth"))
        assertEquals("/folder/", requests[1].path)
        assertEquals("F", requests[2].headers.getFirst("Overwrite"))
        assertEquals(privatePath, requests[3].path)
        assertEquals(privatePath, requests[4].path)
        val headers = requests[4].headers
        assertEquals("<http://${headers.getFirst("Host")}$privatePath> ([$tag])", headers.getFirst("If"))
        assertTrue(childPresent)
    }

    @Test fun nonEmptyMovedCollectionIsRestoredWithoutDelete() {
        withServer({ request ->
            if (request.method == "MOVE") Reply(201) else {
                val listing = resource(request.path, true)
                val child = resource(request.path + "new").substringAfter("DAV:\">").substringBefore("</multistatus>")
                Reply(207, if (request.path.startsWith("/.folder."))
                    listing.replace("</multistatus>", child + "</multistatus>") else listing)
            }
        }) { session ->
            assertEquals(FsError.NOT_EMPTY, assertThrows(FsException::class.java) { session.delete("/folder") }.error)
        }
        assertEquals(listOf("PROPFIND", "PROPFIND", "MOVE", "PROPFIND", "MOVE"), requests.map { it.method })
        assertEquals("F", requests.last().headers.getFirst("Overwrite"))
        assertTrue(requests.last().headers.getFirst("Destination").endsWith("/folder/"))
    }

    @Test fun weakEtagOnMovedCollectionIsRestoredWithoutDelete() {
        withServer({ request ->
            when (request.method) {
                "MOVE" -> Reply(201)
                else -> Reply(207, resource(request.path, collection = true,
                    etag = if (request.path.startsWith("/.folder.")) "W/$tag" else tag))
            }
        }) { session ->
            val error = assertThrows(FsException::class.java) { session.delete("/folder") }
            assertEquals(FsError.UNSUPPORTED, error.error)
            assertTrue(error.message!!.contains("Can't confirm the folder"))
        }
        assertEquals(listOf("PROPFIND", "PROPFIND", "MOVE", "PROPFIND", "MOVE"), requests.map { it.method })
        assertTrue(requests.last().headers.getFirst("Destination").endsWith("/folder/"))
        assertEquals("F", requests.last().headers.getFirst("Overwrite"))
    }

    @Test fun collectionWithoutEtagTakesTheExplicitUnconditionalPath() {
        withServer({ request ->
            when (request.method) {
                "MOVE" -> Reply(201)
                "DELETE" -> Reply(204)
                else -> Reply(207, resource(request.path, collection = true).replace("<getetag>$tag</getetag>", ""))
            }
        }) { it.delete("/folder") }
        assertEquals(listOf("PROPFIND", "PROPFIND", "MOVE", "PROPFIND", "DELETE"), requests.map { it.method })
        val delete = requests.last().headers
        assertNull(delete.getFirst("If-Match"))
        assertNull(delete.getFirst("If"))
    }

    @Test fun nonEmptyPublicFolderIsNeverMoved() {
        withServer({ request ->
            val listing = resource(request.path, true)
            Reply(207, if (request.headers.getFirst("Depth") == "1") listing.substringBefore("</multistatus>") +
                resource("/folder/new").substringAfter("DAV:\">") else listing)
        }) { session ->
            assertEquals(FsError.NOT_EMPTY, assertThrows(FsException::class.java) { session.delete("/folder") }.error)
        }
        assertEquals(listOf("PROPFIND", "PROPFIND"), requests.map { it.method })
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
        assertEquals(listOf("PROPFIND", "PROPFIND"), requests.map { it.method })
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

    @Test fun conditionalMoveDoesNotAssume412IsACollision() {
        withServer({ if (it.method == "PROPFIND") Reply(207, resource("/stage")) else Reply(412) }) {
            val error = assertThrows(FsException::class.java) { it.publishNoReplace("/stage", "/target", tagged("/stage")) }
            assertEquals(FsError.IO, error.error)
            assertTrue(error.message!!.contains("condition failed"))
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

    @Test fun receiptRefusesExistingStage() {
        withServer({ if (it.headers.getFirst("If-None-Match") == "*") Reply(412) else Reply(201) }) { session ->
            val error = assertThrows(FsException::class.java) { session.writeWithReceipt("/.stage") { it.write(1) } }
            assertEquals(FsError.EXISTS, error.error)
        }
        assertEquals(listOf("/.stage"), requests.map { it.path })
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

    @Test fun conditionalMoveReportsConfirmedCollision() {
        withServer({ if (it.method == "PROPFIND") Reply(207, resource(it.path)) else Reply(412) }) {
            val error = assertThrows(FsException::class.java) { it.publishNoReplace("/stage", "/new", tagged("/stage")) }
            assertEquals(FsError.EXISTS, error.error)
        }
    }

    @Test fun exclusiveMutationRequires201() {
        for (code in listOf(200, 204)) {
            withServer({ if (it.method == "PROPFIND") Reply(207, resource(it.path)) else Reply(code) }) {
                assertTrue(it.moveChangesValidators)
                val error = assertThrows(FsException::class.java) { it.publishNoReplace("/stage", "/new", tagged("/stage")) }
                assertEquals(FsError.IO, error.error)
                assertTrue(error.message!!.contains("/stage") && error.message!!.contains("/new"))
                assertEquals(tag, requests.last().headers.getFirst("If-Match"))
                val put = assertThrows(FsException::class.java) { it.createFile("/stage") }
                assertEquals(FsError.IO, put.error)
                assertTrue(put.message!!.contains("/stage"))
            }
        }
    }

    @Test fun fullResponseToRangeMustMatchKnownLengthIncludingChunkedRemainder() {
        withServer({ req ->
            if (req.method == "PROPFIND") Reply(207, resource(req.path))
            else Reply(200, req.path.substringAfterLast('/'), chunked = req.path.startsWith("/chunk/"))
        }) { session ->
            for (body in listOf("0123", "012345")) {
                assertThrows(FsException::class.java) { session.openInput("/fixed/$body", 2).close() }
                assertThrows(FsException::class.java) { session.openInput("/chunk/$body", 2).use { it.readBytes() } }
            }
            assertThrows(FsException::class.java) { session.openInput("/chunk/012345", 5).use { it.read() } }
            assertEquals("234", session.openInput("/chunk/01234", 2).use { String(it.readBytes()) })
        }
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

    // ---- fresh weak validators (Apache serves W/ within a second of a change) ----

    private fun httpDate(ms: Long) = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", java.util.Locale.US)
        .apply { timeZone = java.util.TimeZone.getTimeZone("GMT") }.format(java.util.Date(ms))

    private fun dated(path: String, etag: String, modified: Long, size: Int = 5, collection: Boolean = false) =
        """<multistatus xmlns="DAV:"><response><href>$path</href><propstat><prop>
            <resourcetype>${if (collection) "<collection/>" else ""}</resourcetype><getetag>$etag</getetag>
            ${if (collection) "" else "<getcontentlength>$size</getcontentlength>"}
            <getlastmodified>${httpDate(modified)}</getlastmodified></prop>
            <status>HTTP/1.1 200 OK</status></propstat></response></multistatus>"""

    private fun weakEntry(path: String, modified: Long) = dev.muntedcrocodile.filexplorer.fs.Entry(
        Location.Remote("dav", path), path.removePrefix("/"), EntryType.FILE, size = 5,
        modified = modified / 1000 * 1000, etag = "W/$tag")

    @Test fun freshWeakValidatorIsAwaitedAndTheStrongFormBindsTheOperation() {
        val now = System.currentTimeMillis()
        val operations = listOf<Pair<String, (WebDavSession) -> Unit>>(
            "delete" to { it.delete("/item") },
            "backup" to { it.deleteBackup("/item", weakEntry("/item", now)) },
            "publish" to { it.publishNoReplace("/item", "/target", weakEntry("/item", now)) },
            "check" to { it.checkPublish("/item", weakEntry("/item", now)) },
        )
        for ((name, operation) in operations) {
            requests.clear()
            var looks = 0
            withServer({ request ->
                when (request.method) {
                    "PROPFIND" -> Reply(207, dated(request.path, if (++looks < 3) "W/$tag" else tag, now))
                    "DELETE" -> Reply(204)
                    "MOVE" -> Reply(201)
                    else -> Reply(400)
                }
            }) { session ->
                session.weakWait = WebDavSession.WeakValidatorWait(stepMs = 100)
                operation(session)
            }
            assertEquals(name, 3, requests.count { it.method == "PROPFIND" })
            val mutation = requests.filter { it.method != "PROPFIND" }
            if (name == "check") assertTrue(name, mutation.isEmpty())
            else assertEquals(name, tag, mutation.single().headers.getFirst("If-Match"))
        }

        // A folder emptied just before its isolated DELETE.
        requests.clear()
        var hiddenLooks = 0
        withServer({ request ->
            when {
                request.method == "MOVE" -> Reply(201)
                request.method == "DELETE" -> Reply(204)
                request.path.trimEnd('/') == "/folder" -> Reply(207, dated(request.path, tag, now - 60_000, collection = true))
                else -> Reply(207, dated(request.path, if (++hiddenLooks < 2) "W/$tag" else tag, now, collection = true))
            }
        }) { session ->
            session.weakWait = WebDavSession.WeakValidatorWait(stepMs = 100)
            session.delete("/folder")
        }
        assertEquals(tag, requests.single { it.method == "DELETE" }.headers.getFirst("If-Match"))
    }

    @Test fun oldWeakValidatorIsRefusedWithoutWaiting() {
        val old = System.currentTimeMillis() - 60_000
        withServer({ Reply(207, dated(it.path, "W/$tag", old)) }) { session ->
            session.weakWait = WebDavSession.WeakValidatorWait(stepMs = 10_000, totalMs = 10_000)
            val started = System.nanoTime()
            val delete = assertThrows(FsException::class.java) { session.delete("/item") }
            assertEquals(FsError.UNSUPPORTED, delete.error)
            assertEquals("WebDAV deletion requires a strong ETag", delete.message)
            val publish = assertThrows(FsException::class.java) { session.publishNoReplace("/item", "/target", weakEntry("/item", old)) }
            assertEquals(FsError.UNSUPPORTED, publish.error)
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 5_000)
        }
        assertEquals(listOf("PROPFIND", "PROPFIND"), requests.map { it.method })
    }

    @Test fun weakValidatorThatNeverTurnsStrongIsRefusedAfterTheBound() {
        val now = System.currentTimeMillis()
        withServer({ Reply(207, dated(it.path, "W/$tag", now)) }) { session ->
            // A wide window keeps the file "fresh" so only the attempt bound ends the wait.
            session.weakWait = WebDavSession.WeakValidatorWait(windowMs = 600_000, stepMs = 50, attempts = 3, totalMs = 5_000)
            val error = assertThrows(FsException::class.java) { session.delete("/item") }
            assertEquals(FsError.UNSUPPORTED, error.error)
            assertEquals("WebDAV deletion requires a strong ETag", error.message)
        }
        assertEquals(List(4) { "PROPFIND" }, requests.map { it.method })

        // Anything beyond the W/ prefix changing while waiting is a change, not the same version.
        for (changed in listOf(
            dated("/item", tag, now, size = 6),
            dated("/item", tag, now + 1_000),
            dated("/item", "\"two\"", now),
        )) {
            requests.clear()
            var looks = 0
            withServer({ Reply(207, if (++looks == 1) dated(it.path, "W/$tag", now) else changed) }) { session ->
                session.weakWait = WebDavSession.WeakValidatorWait(stepMs = 50)
                val error = assertThrows(FsException::class.java) { session.delete("/item") }
                assertEquals(FsError.IO, error.error)
                assertEquals("File changed before deletion", error.message)
                val publish = assertThrows(FsException::class.java) { session.publishNoReplace("/item", "/target", weakEntry("/item", now)) }
                assertEquals(FsError.IO, publish.error)
            }
            assertTrue(requests.all { it.method == "PROPFIND" })
        }
    }

    @Test fun cancellationInterruptsTheWeakValidatorWait() {
        val now = System.currentTimeMillis()
        val firstLook = CountDownLatch(1)
        withServer({ firstLook.countDown(); Reply(207, dated(it.path, "W/$tag", now)) }) { session ->
            session.weakWait = WebDavSession.WeakValidatorWait(windowMs = 600_000, stepMs = 30_000, totalMs = 30_000)
            val scope = RemoteCancellation()
            val result = CompletableFuture<Throwable?>()
            val worker = Thread {
                result.complete(runCatching { scope.run { session.delete("/item") } }.exceptionOrNull())
            }
            worker.start()
            assertTrue(firstLook.await(10, TimeUnit.SECONDS))
            Thread.sleep(200)
            val started = System.nanoTime()
            scope.cancel()
            val failure = result.get(10, TimeUnit.SECONDS)
            assertTrue("$failure", failure is java.util.concurrent.CancellationException)
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 5_000)
        }
        assertEquals(listOf("PROPFIND"), requests.map { it.method })
    }
}
