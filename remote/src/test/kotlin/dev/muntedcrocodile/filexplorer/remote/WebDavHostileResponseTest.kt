package dev.muntedcrocodile.filexplorer.remote

import com.sun.net.httpserver.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.KeyFactory
import java.security.KeyStore
import java.security.spec.PKCS8EncodedKeySpec
import java.security.cert.CertificateFactory
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.*

/** Controlled HTTPS wire responses; uses only the owned fixture's disposable certificate/key. */
class WebDavHostileResponseTest {
    private lateinit var state: File
    private val servers = mutableListOf<HttpsServer>()
    private val executors = mutableListOf<java.util.concurrent.ExecutorService>()
    private val backends = mutableListOf<WebDavStorageBackend>()
    private val handlerFailures = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
    @Before fun fixtures() {
        val path = System.getenv("FILEXPLORER_FIXTURE_STATE")
        Assume.assumeTrue("Initialized owned fixtures required", !path.isNullOrEmpty())
        state = File(path!!)
    }
    @After fun close() {
        backends.forEach { it.close() }; servers.forEach { it.stop(0) }; executors.forEach { it.shutdownNow() }
        handlerFailures.firstOrNull()?.let { throw AssertionError("Controlled HTTPS handler failed", it) }
    }
    private fun serve(host: String = "127.0.0.1", handler: (HttpExchange) -> Unit): HttpsServer {
        val certificate = CertificateFactory.getInstance("X.509").generateCertificate(state.resolve("trust/server.crt").inputStream())
        val pem = state.resolve("secrets/webdav/server.key").readText().lineSequence().filterNot { it.startsWith("---") }.joinToString("")
        val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)))
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null); setKeyEntry("fixture", key, charArrayOf(), arrayOf(certificate)) }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, charArrayOf()) }
        val context = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
        val server = HttpsServer.create(InetSocketAddress(InetAddress.getByName(host), 0), 0)
        server.httpsConfigurator = HttpsConfigurator(context)
        val executor = Executors.newFixedThreadPool(2).also { executors.add(it) }
        server.executor = executor
        server.createContext("/") { exchange ->
            try { handler(exchange) } catch (_: java.io.IOException) { }
            catch (failure: Throwable) { handlerFailures.add(failure) }
            finally { exchange.close() }
        }
        servers.add(server); server.start(); return server
    }
    private fun backend(server: HttpsServer, maxBytes: Long = 1048576): Pair<WebDavStorageBackend, Location.Remote> {
        val endpoint = RemoteEndpoint(EndpointId("controlled-${server.address.port}"), RemoteProtocol.HTTPS_WEBDAV, requireNotNull(server.address.address.hostAddress), server.address.port)
        val backend = WebDavStorageBackend(listOf(WebDavProfile(endpoint, WebDavCredentials { WebDavPassword("fixture", "test-only".toCharArray()) },
            WebDavTrust.PrivateCa(state.resolve("trust/ca.crt").readBytes()), maxXmlBytes = maxBytes))).also { backends.add(it) }
        return backend to Location.Remote(endpoint, AbsolutePath("/"))
    }
    private fun workspace(backend: WebDavStorageBackend): FileWorkspace = BackendFileWorkspace(BackendRegistry(listOf(backend)))
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> throw AssertionError("${failure.code}: ${failure.message}") }
    private fun <T> Outcome<T>.failed(code: FailureCode) {
        assertTrue("Expected failure code $code", this is Outcome.Failed)
        assertEquals(code, (this as Outcome.Failed).failure.code)
    }
    private fun response(exchange: HttpExchange, code: Int, body: String, vararg headers: Pair<String, String>) {
        headers.forEach { exchange.responseHeaders.add(it.first, it.second) }
        val data = body.toByteArray(Charsets.UTF_8)
        exchange.sendResponseHeaders(code, data.size.toLong())
        exchange.responseBody.write(data)
    }
    private fun item(href: String, directory: Boolean = false, etag: String = "&quot;v1&quot;", extra: String = "") =
        "<d:response><d:href>$href</d:href><d:propstat><d:prop><d:resourcetype>${if (directory) "<d:collection/>" else ""}</d:resourcetype>" +
        "<d:getcontentlength>3</d:getcontentlength><d:getetag>$etag</d:getetag><d:getlastmodified>Wed, 01 Jan 2025 00:00:00 GMT</d:getlastmodified>$extra" +
        "</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
    private fun multi(vararg items: String) = "<d:multistatus xmlns:d=\"DAV:\">${items.joinToString("")}</d:multistatus>"
    @Test fun trustedCaStillRejectsWrongHostnameBeforeHttpAuthentication() = runBlocking<Unit> {
        val count = AtomicInteger()
        val server = serve("127.0.0.2") { count.incrementAndGet(); response(it, 200, "unexpected") }
        val (backend, root) = backend(server)
        workspace(backend).inspect(root).failed(FailureCode.DENIED)
        assertEquals(0, count.get())
    }
    @Test fun redirectsNeverForwardCredentialsAcrossPortOrToCleartext() = runBlocking<Unit> {
        val escaped = AtomicInteger()
        val trap = serve { escaped.incrementAndGet(); response(it, 200, "unexpected") }
        for (scheme in listOf("https", "http")) {
            val approved = AtomicInteger()
            val server = serve {
                approved.incrementAndGet(); assertTrue(it.requestHeaders.getFirst("Authorization") != null)
                response(it, 302, "", "Location" to "$scheme://127.0.0.1:${trap.address.port}/steal")
            }
            val (backend, root) = backend(server)
            workspace(backend).inspect(root).failed(FailureCode.UNSUPPORTED)
            assertEquals(1, approved.get())
        }
        assertEquals(0, escaped.get())
    }
    @Test fun missingOrWeakEtagsDoNotBecomeRevisionOrIdentity() = runBlocking<Unit> {
        val gets = AtomicInteger()
        val server = serve {
            if (it.requestMethod == "PROPFIND") response(it, 207, multi(item("/", etag = "W/&quot;weak&quot;")), "Content-Type" to "application/xml")
            else { gets.incrementAndGet(); response(it, 200, "abc") }
        }
        val (backend, root) = backend(server)
        val value = backend.discover(root).ok()
        assertNull(value.entry.evidence.objectToken); assertNull(value.entry.evidence.revisionToken)
        assertNull(value.strongETag); assertEquals("W/\"weak\"", value.weakETag)
        assertNotNull(value.entry.evidence.modified.valueOrNull())
        workspace(backend).openRead(root, null, 1).failed(FailureCode.UNSUPPORTED)
        assertEquals(0, gets.get())
    }
    @Test fun explicitResourceIdIsReportedButCannotAuthorizeDelete() = runBlocking<Unit> {
        val deletes = AtomicInteger()
        val server = serve {
            if (it.requestMethod == "DELETE") deletes.incrementAndGet()
            response(it, 207, multi(item("/", extra = "<d:resource-id><d:href>urn:uuid:12345678-1234-1234-1234-123456789abc</d:href></d:resource-id>")), "Content-Type" to "application/xml")
        }
        val (backend, root) = backend(server)
        val value = backend.discover(root).ok()
        assertEquals("urn:uuid:12345678-1234-1234-1234-123456789abc", value.resourceId)
        assertNotNull(value.entry.evidence.objectToken); assertNotNull(value.entry.evidence.revisionToken)
        backend.delete(SourceObject(root, value.entry.evidence), MutationGuarantee.CONDITIONAL).failed(FailureCode.UNSUPPORTED)
        assertEquals(0, deletes.get())
    }
    @Test fun rangesValidateStatusBoundsLengthAndEtagAndRefuse200Fallback() = runBlocking<Unit> {
        data class BadRange(val status: Int, val range: String, val failure: FailureCode, val tag: String = "\"v1\"", val body: String = "bc")
        val cases = listOf(
            BadRange(200, "bytes 1-2/3", FailureCode.UNSUPPORTED),
            BadRange(206, "", FailureCode.IO),
            BadRange(206, "bytes 0-1/3", FailureCode.CHANGED),
            BadRange(206, "bytes 1-2/4", FailureCode.CHANGED),
            BadRange(206, "bytes 1-2/3", FailureCode.CHANGED, tag = "\"v2\""),
            BadRange(206, "bytes 1-2/3", FailureCode.IO, body = "bcd"),
        )
        for ((status, range, failure, tag, body) in cases) {
            val server = serve {
                if (it.requestMethod == "PROPFIND") response(it, 207, multi(item("/")), "Content-Type" to "application/xml")
                else {
                    assertEquals("bytes=1-", it.requestHeaders.getFirst("Range")); assertEquals("\"v1\"", it.requestHeaders.getFirst("If-Match"))
                    response(it, status, body, "Content-Range" to range, "ETag" to tag)
                }
            }
            val (backend, root) = backend(server)
            workspace(backend).openRead(root, null, 1).failed(failure)
        }
        val stale = serve {
            if (it.requestMethod == "PROPFIND") response(it, 207, multi(item("/")), "Content-Type" to "application/xml")
            else response(it, 412, "no bytes")
        }
        val (backend, root) = backend(stale)
        workspace(backend).openRead(root, workspace(backend).inspect(root).ok().evidence, 1).failed(FailureCode.CHANGED)
    }
    @Test fun hostileXmlDepthDoctypeEntitiesAndSizeFailClosedWithoutExternalFetches() = runBlocking<Unit> {
        val external = AtomicInteger()
        val trap = serve { external.incrementAndGet(); response(it, 200, "not allowed") }
        val deep = "<d:multistatus xmlns:d=\"DAV:\">" + "<a>".repeat(50) + "</a>".repeat(50) + "</d:multistatus>"
        val documents = listOf(
            "<!DOCTYPE x SYSTEM 'https://127.0.0.1:${trap.address.port}/xxe'>" + multi(item("/")),
            "<!DOCTYPE x [<!ENTITY a 'expand'>]>" + multi(item("/", extra = "<d:creationdate>&a;</d:creationdate>")),
            deep,
            multi(item("/", extra = "<d:creationdate>${"x".repeat(2000)}</d:creationdate>")),
            "<d:multistatus xmlns:d=\"DAV:\"><d:response>",
        )
        for (xml in documents) {
            val server = serve { response(it, 207, xml, "Content-Type" to "application/xml") }
            val (backend, root) = backend(server, maxBytes = 1024)
            workspace(backend).inspect(root).failed(FailureCode.IO)
        }
        assertEquals(0, external.get())
    }
    @Test fun chunkedConditionalGetCannotReportEarlyEofAsCompleteRepresentation() = runBlocking<Unit> {
        val server = serve {
            if (it.requestMethod == "PROPFIND") response(it, 207, multi(item("/")), "Content-Type" to "application/xml")
            else {
                it.responseHeaders.add("ETag", "\"v1\"")
                it.sendResponseHeaders(200, 0) // Chunked, no Content-Length; declared metadata size remains 3.
                it.responseBody.write("ab".toByteArray())
            }
        }
        val (backend, root) = backend(server)
        val workspace = workspace(backend)
        workspace.openRead(root, workspace.inspect(root).ok().evidence).ok().use { reader ->
            val buffer = ByteArray(10)
            try { while (reader.read(buffer) >= 0) { }; fail("Truncated representation accepted") }
            catch (e: WebDavIoException) { assertEquals(FailureCode.IO, e.failure.code) }
        }
    }
    @Test fun multistatusErrorsRetainAlreadyEmittedEntriesAndMarkIncomplete() = runBlocking<Unit> {
        val xml = multi(item("/", true), (0..127).joinToString("") { item("/entry-$it") },
            "<d:response><d:href>/denied</d:href><d:status>HTTP/1.1 403 Forbidden</d:status></d:response>")
        val server = serve { response(it, 207, xml, "Content-Type" to "application/xml") }
        val (backend, root) = backend(server)
        val events = mutableListOf<ListingEvent>()
        workspace(backend).list(root) { events.add(it) }.failed(FailureCode.DENIED)
        assertEquals(128, events.filterIsInstance<ListingEvent.Entries>().sumOf { it.entries.size })
        assertTrue(events.last() is ListingEvent.Incomplete)
        assertFalse(events.any { it is ListingEvent.Totals })
    }
    @Test fun depthOneRejectsForeignAndRecursiveHrefsAndFailedOptionalPropsStayUnknown() = runBlocking<Unit> {
        for (href in listOf("https://other.invalid/stolen", "/child/grandchild", "/%2e%2e/outside", "child//", " /child")) {
            val server = serve { response(it, 207, multi(item("/", true), item(href)), "Content-Type" to "application/xml") }
            val (backend, root) = backend(server)
            assertTrue(workspace(backend).list(root) { } is Outcome.Failed)
        }
        val xml = "<d:multistatus xmlns:d=\"DAV:\"><d:response><d:href>/</d:href><d:propstat><d:prop><d:resourcetype/></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>" +
            "<d:propstat><d:prop><d:resource-id/><d:getetag/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat></d:response></d:multistatus>"
        val server = serve { response(it, 207, xml, "Content-Type" to "application/xml") }
        val (backend, root) = backend(server)
        val observed = workspace(backend).inspect(root).ok()
        assertNull(observed.evidence.objectToken); assertNull(observed.evidence.revisionToken)
        assertTrue(observed.metadata.sizeBytes is Metadata.Unknown)
    }
    @Test fun responseTriggeredRetryDoesNotReplayCreateAndPostCreateFailuresAreAmbiguous() = runBlocking<Unit> {
        for (kind in CreationKind.entries) for (status in listOf(503, 408, 401, 407, 307)) {
            val creates = AtomicInteger()
            val server = serve {
                if (it.requestMethod == "PROPFIND") response(it, 207, multi(item("/", true)), "Content-Type" to "application/xml")
                else {
                    creates.incrementAndGet()
                    assertEquals("*", it.requestHeaders.getFirst("If-None-Match"))
                    response(it, status, "uncertain", "Retry-After" to "0", "WWW-Authenticate" to "Basic realm=\"fixture\"",
                        "Proxy-Authenticate" to "Basic realm=\"fixture\"", "Location" to "/must-not-follow")
                }
            }
            val (backend, root) = backend(server)
            backend.create(root, "new", kind).failed(if (status == 401) FailureCode.DENIED else FailureCode.AMBIGUOUS_OUTCOME)
            assertEquals(1, creates.get())
        }
        val created = AtomicInteger()
        val server = serve {
            when {
                it.requestMethod == "PUT" -> { created.incrementAndGet(); response(it, 201, "") }
                it.requestURI.rawPath == "/" -> response(it, 207, multi(item("/", true)), "Content-Type" to "application/xml")
                else -> response(it, 403, "observation unavailable")
            }
        }
        val (backend, root) = backend(server)
        backend.create(root, "new", CreationKind.EMPTY_FILE).failed(FailureCode.AMBIGUOUS_OUTCOME)
        assertEquals(1, created.get())
    }
}
