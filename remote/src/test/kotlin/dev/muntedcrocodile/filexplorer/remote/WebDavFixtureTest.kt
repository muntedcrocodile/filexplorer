package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.security.Security
import java.util.UUID

class WebDavFixtureTest {
    private lateinit var state: File
    private val owned = mutableListOf<WebDavStorageBackend>()
    private val endpoint = RemoteEndpoint(EndpointId("dav-fixture"), RemoteProtocol.HTTPS_WEBDAV, "localhost", 24443)
    @Before fun start() {
        val path = System.getenv("FILEXPLORER_FIXTURE_STATE")
        Assume.assumeTrue("Use remote/tools/webdav-fixture-test.sh", !path.isNullOrEmpty())
        state = File(path!!)
    }
    @After fun close() { owned.forEach { it.close() } }
    private fun loc(path: String = "/") = Location.Remote(endpoint, AbsolutePath(path))
    private fun backend(trust: Boolean = true, wrong: Boolean = false): WebDavStorageBackend =
        WebDavStorageBackend(listOf(WebDavProfile(endpoint, WebDavCredentials {
            WebDavPassword("fixture", (if (wrong) "deliberately-wrong" else state.resolve("secrets/password").readText().trim()).toCharArray())
        }, if (trust) WebDavTrust.PrivateCa(state.resolve("trust/ca.crt").readBytes()) else WebDavTrust.Platform))).also { owned.add(it) }
    private fun workspace(backend: WebDavStorageBackend): FileWorkspace = BackendFileWorkspace(BackendRegistry(listOf(backend)))
    private fun <T> Outcome<T>.ok(): T = when (this) {
        is Outcome.Success -> value
        is Outcome.Failed -> throw AssertionError("${failure.code}: ${failure.message}")
    }
    private fun <T> Outcome<T>.failed(code: FailureCode): Failure {
        assertTrue("Expected failure code $code", this is Outcome.Failed)
        return (this as Outcome.Failed).failure.also { assertEquals(code, it.code) }
    }
    private suspend fun read(workspace: FileWorkspace, path: Location, expected: ObjectEvidence? = null, offset: Long = 0): ByteArray {
        val out = ByteArrayOutputStream()
        workspace.openRead(path, expected, offset).ok().use { reader ->
            val buffer = ByteArray(65540) { 42 }
            assertEquals(0, reader.read(buffer, 2, 0))
            while (true) {
                val count = reader.read(buffer, 2, 65536)
                if (count < 0) break
                assertTrue(count in 1..32768)
                assertEquals(42.toByte(), buffer[0]); assertEquals(42.toByte(), buffer.last())
                out.write(buffer, 2, count)
            }
        }
        return out.toByteArray()
    }
    @Test fun realDepthOneListInspectParentAndExactNames() = runBlocking<Unit> {
        val workspace = workspace(backend())
        val entries = mutableListOf<DirectoryEntry>()
        workspace.list(loc()) { if (it is ListingEvent.Entries) entries.addAll(it.entries) }.ok()
        assertTrue(entries.any { it.rawName == ".hidden" })
        assertFalse(entries.any { it.rawName == "." || it.rawName == ".." || it.location == loc() })
        val unicode = loc("/space%20dir/caf%C3%A9%20%E9%9B%AA%20%F0%9F%A6%8E.txt")
        val entry = workspace.inspect(unicode).ok()
        assertEquals("café 雪 🦎.txt", entry.rawName)
        assertEquals(unicode, entry.location)
        assertNull(entry.evidence.objectToken)
        assertNotNull(entry.evidence.revisionToken)
        assertTrue(entry.metadata.mode is Metadata.Unknown)
        assertTrue(entry.metadata.type is Metadata.Synthetic)
        assertArrayEquals(state.resolve("data/webdav/space dir/café 雪 🦎.txt").readBytes(), read(workspace, unicode, entry.evidence))
        assertEquals(ParentNavigation.Available(loc("/space%20dir/")), workspace.parent(unicode).ok())
        assertTrue(workspace.parent(loc()).ok() is ParentNavigation.Boundary)
    }
    @Test fun privateCaIsScopedAuthRejectedAndProviderListUnchanged() = runBlocking<Unit> {
        val providers = Security.getProviders().map { it.name }
        workspace(backend(trust = false)).inspect(loc()).failed(FailureCode.DENIED)
        val failure = workspace(backend(wrong = true)).inspect(loc()).failed(FailureCode.DENIED)
        assertFalse(failure.toString().contains(state.resolve("secrets/password").readText().trim()))
        assertFalse(failure.toString().contains("deliberately-wrong"))
        assertNotNull(workspace(backend()).inspect(loc()).ok())
        // Successful profile private trust must not alter an independently built platform profile.
        workspace(backend(trust = false)).inspect(loc()).failed(FailureCode.DENIED)
        assertEquals(providers, Security.getProviders().map { it.name })
    }
    @Test fun scopedCollectionBoundarySurvivesEquivalentEscapedSpelling() = runBlocking<Unit> {
        val initial = backend()
        val root = initial.create(loc(), "scope café ${UUID.randomUUID()}", CreationKind.DIRECTORY).ok().location as Location.Remote
        val profile = WebDavProfile(endpoint, WebDavCredentials {
            WebDavPassword("fixture", state.resolve("secrets/password").readText().trim().toCharArray())
        }, WebDavTrust.PrivateCa(state.resolve("trust/ca.crt").readBytes()), rootPath = root.path)
        val scoped = WebDavStorageBackend(listOf(profile)).also { owned.add(it) }
        val workspace = workspace(scoped)
        val alias = root.copy(path = AbsolutePath(root.path.value.replace("%C3%A9", "%c3%a9")))
        assertTrue(workspace.parent(alias).ok() is ParentNavigation.Boundary)
        workspace.inspect(loc("/hello.txt")).failed(FailureCode.DENIED)
        val child = scoped.create(alias, "inside.txt", CreationKind.EMPTY_FILE).ok()
        assertEquals(ParentNavigation.Available(alias), workspace.parent(child.location).ok())
        var count = 0
        workspace.list(alias) { if (it is ListingEvent.Entries) count += it.entries.size }.ok()
        assertEquals(1, count)
    }
    @Test fun rangeUsesReal206AndStrongEvidenceWithoutInventingIdentity() = runBlocking<Unit> {
        val backend = backend(); val workspace = workspace(backend)
        val path = loc("/transfers/payload.bin")
        val entry = workspace.inspect(path).ok()
        assertNull(entry.evidence.objectToken)
        val observed = backend.discover(path).ok()
        assertNotNull(observed.strongETag); assertNull(observed.weakETag); assertNull(observed.resourceId)
        assertArrayEquals(state.resolve("data/webdav/transfers/payload.bin").readBytes().copyOfRange(16777201, 16777216), read(workspace, path, entry.evidence, 16777201))
        workspace.openRead(path, entry.evidence.copy(revisionToken = null), 1).failed(FailureCode.UNSUPPORTED)
        workspace.openRead(path, null, -1).failed(FailureCode.INVALID_INPUT)
    }
    @Test fun externalMutationRejectsStaleRepresentationAndLeavesSource() = runBlocking<Unit> {
        val backend = backend(); val workspace = workspace(backend)
        val path = loc("/changes/object.txt")
        val before = workspace.inspect(path).ok()
        val file = state.resolve("data/webdav/changes/object.txt")
        val original = file.readBytes(); val time = Files.getLastModifiedTime(file.toPath())
        try {
            file.writeText("Externally changed DAV resource, version two\n")
            Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(time.toMillis() + 86400000))
            workspace.openRead(path, before.evidence).failed(FailureCode.CHANGED)
            val current = workspace.inspect(path).ok()
            assertNotEquals(before.evidence.revisionToken, current.evidence.revisionToken)
            assertArrayEquals(file.readBytes(), read(workspace, path, current.evidence))
            backend.delete(SourceObject(path, before.evidence), MutationGuarantee.CONDITIONAL).failed(FailureCode.UNSUPPORTED)
            assertTrue(file.exists())
        } finally { file.writeBytes(original); Files.setLastModifiedTime(file.toPath(), time) }
    }
    @Test fun exclusiveCreatePreservesUnicodeEscapesAndNeverReplacesExistingBytes() = runBlocking<Unit> {
        val backend = backend(); val workspace = workspace(backend)
        val directory = backend.create(loc(), "dav-${UUID.randomUUID()}", CreationKind.DIRECTORY).ok()
        assertTrue((directory.location as Location.Remote).path.value.endsWith('/'))
        val names = listOf("café 雪 🦎.txt", "literal%2F + #?.txt")
        for (name in names) {
            val created = backend.create(directory.location, name, CreationKind.EMPTY_FILE).ok()
            assertEquals(name, created.rawName)
            assertArrayEquals(byteArrayOf(), read(workspace, created.location))
            backend.create(directory.location, name, CreationKind.EMPTY_FILE).failed(FailureCode.CONFLICT)
        }
        val bytes = read(workspace, loc("/hello.txt"))
        backend.create(loc(), "hello.txt", CreationKind.EMPTY_FILE).failed(FailureCode.CONFLICT)
        assertArrayEquals(bytes, read(workspace, loc("/hello.txt")))
        backend.create(loc(), "../escape", CreationKind.EMPTY_FILE).failed(FailureCode.INVALID_INPUT)
    }
    @Test fun apacheIfMatchRejectsChangeBetweenPropfindAndGet() = runBlocking<Unit> {
        val external = state.resolve("data/webdav/changes/object.txt")
        val original = external.readBytes(); val time = Files.getLastModifiedTime(external.toPath())
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val armed = java.util.concurrent.atomic.AtomicBoolean()
        val profile = WebDavProfile(endpoint, WebDavCredentials {
            if (armed.get() && calls.incrementAndGet() == 2) {
                external.writeText("changed after PROPFIND before conditional GET\n")
                Files.setLastModifiedTime(external.toPath(), FileTime.fromMillis(time.toMillis() + 86400000))
            }
            WebDavPassword("fixture", state.resolve("secrets/password").readText().trim().toCharArray())
        }, WebDavTrust.PrivateCa(state.resolve("trust/ca.crt").readBytes()))
        val backend = WebDavStorageBackend(listOf(profile)).also { owned.add(it) }
        val workspace = workspace(backend)
        val path = loc("/changes/object.txt")
        val before = workspace.inspect(path).ok().evidence
        try {
            armed.set(true)
            val failure = workspace.openRead(path, before).failed(FailureCode.CHANGED)
            assertTrue(failure.message.contains("HTTP 412"))
            assertEquals(2, calls.get())
        } finally { external.writeBytes(original); Files.setLastModifiedTime(external.toPath(), time) }
    }
    @Test fun unsupportedStagesMutationsAndDurabilityAreNotSuccessfulNoops() = runBlocking<Unit> {
        val backend = backend(); val workspace = workspace(backend)
        val entry = workspace.inspect(loc("/hello.txt")).ok()
        val source = SourceObject(entry.location, entry.evidence)
        backend.stage(loc(), "not-created").failed(FailureCode.UNSUPPORTED)
        val fakeStage = StagedObject(backend.id, "not-created", entry.location, entry.evidence)
        backend.openWrite(fakeStage, null).failed(FailureCode.UNSUPPORTED)
        for (guarantee in MutationGuarantee.entries) {
            backend.rename(source, loc(), "refused.txt", DestinationExpectation.Absent, guarantee).failed(FailureCode.UNSUPPORTED)
            backend.publish(fakeStage, entry.evidence, loc(), "refused.txt", DestinationExpectation.Absent, guarantee).failed(FailureCode.UNSUPPORTED)
            backend.delete(source, guarantee).failed(FailureCode.UNSUPPORTED)
        }
        val caps = workspace.capabilities(entry.location).ok()
        assertTrue(caps[Capability.RESUME_WRITE] is CapabilitySupport.Unavailable)
        assertTrue(caps[Capability.ATOMIC_REPLACE] is CapabilitySupport.Unavailable)
        assertTrue(caps[Capability.WRITE] is CapabilitySupport.Unavailable)
        assertArrayEquals(state.resolve("data/webdav/hello.txt").readBytes(), read(workspace, entry.location))
    }
    @Test fun cancelledBackpressuredListingAndBlockedNetworkReadReleaseCalls() = runBlocking<Unit> {
        val backend = backend(); val workspace = workspace(backend)
        var count = 0
        workspace.list(loc("/ten-thousand/")) { if (it is ListingEvent.Entries) count += it.entries.size }.ok()
        assertEquals(10000, count)
        val entered = CompletableDeferred<Unit>()
        var batches = 0
        val listing = launch {
            workspace.list(loc("/ten-thousand/")) {
                if (it is ListingEvent.Entries) { batches++; entered.complete(Unit); awaitCancellation() }
            }
            fail("Cancellation returned normally")
        }
        withTimeout(10000) { entered.await() }
        withTimeout(3000) { listing.cancelAndJoin() }
        assertTrue(listing.isCancelled); assertEquals(1, batches)
        val reader = workspace.openRead(loc("/transfers/payload.bin"), null).ok()
        // Consume buffered TLS bytes, then block on an own-container pause.
        val fixtureDir = requireNotNull(state.parentFile)
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(fixtureDir.absolutePath.toByteArray()).joinToString("") { "%02x".format(it) }.take(12)
        fun docker(action: String) {
            val command = ProcessBuilder("docker", action, "fx-proto-$hash-webdav-1").redirectErrorStream(true).start()
            assertTrue(command.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)); assertEquals(0, command.exitValue())
        }
        docker("pause")
        try {
            val reading = launch { while (reader.read(ByteArray(32768)) >= 0) { yield() }; fail("Paused transfer completed") }
            delay(150)
            withTimeout(3000) { reading.cancelAndJoin() }
            assertTrue(reading.isCancelled)
        } finally { docker("unpause"); reader.close() }
        assertNotNull(workspace.inspect(loc("/hello.txt")).ok())
    }
    @Test fun malformedOrAliasedInputDoesNotBecomeDifferentOperationAddress() = runBlocking<Unit> {
        val workspace = workspace(backend())
        for (path in listOf("/space dir/", "/%2E%2E/hello.txt", "/a%2Fb", "/a%00b", "/%GG", "/a?password=x"))
            workspace.inspect(loc(path)).failed(FailureCode.INVALID_INPUT)
        val credential = state.resolve("secrets/password").readText().trim()
        val invalid = workspace.inspect(loc("/a?password=$credential")).failed(FailureCode.INVALID_INPUT)
        assertNull(invalid.location)
        val refused = backend().stage(loc("/a?password=not-a-real-credential"), "invalid-uri").failed(FailureCode.INVALID_INPUT)
        assertNull(refused.location)
        assertFalse(refused.toString().contains("not-a-real-credential"))
        assertFalse(invalid.toString().contains(credential))
        val wrong = loc().copy(endpoint = endpoint.copy(host = "127.0.0.1"))
        workspace.inspect(wrong).failed(FailureCode.UNSUPPORTED)
    }
}
