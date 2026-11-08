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
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

/** Real external services only. Opt in using FILEXPLORER_FIXTURE_STATE; never synthetic IO. */
class SftpFixtureTest {
    private lateinit var state: File
    private val owned = mutableListOf<SftpStorageBackend>()
    @Before fun fixtures() {
        val path = System.getenv("FILEXPLORER_FIXTURE_STATE")
        Assume.assumeTrue("Use remote/tools/fixture-test.sh for real SFTP acceptance", !path.isNullOrEmpty())
        state = File(path!!)
        require(state.resolve("initialized").isFile) { "Initialized isolated fixture state required" }
    }
    @After fun release() { owned.forEach { it.close() } }
    private fun endpoint(service: String = "ssh") = RemoteEndpoint(EndpointId("fixture-$service"), RemoteProtocol.SFTP,
        "127.0.0.1", if (service == "ssh") 22222 else 22223)
    private fun loc(path: String = "/data", service: String = "ssh") = Location.Remote(endpoint(service), AbsolutePath(path))
    private fun profile(service: String = "ssh", key: Boolean = false, wrongPassword: Boolean = false,
                        wrongHost: Boolean = false, wrongPassphrase: Boolean = false): SftpProfile {
        val pin = state.resolve("trust/${if (wrongHost) "sftp-only" else service}-host.pub").readText()
        return SftpProfile(endpoint(service), "fixture", listOf(SftpHostKey.fromOpenSshPublicKey(pin)), SftpCredentials {
            if (key) SftpCredential.PrivateKey(state.resolve("secrets/client_key_encrypted").readBytes(),
                if (wrongPassphrase) "deliberately-wrong".toCharArray() else state.resolve("secrets/key-passphrase").readText().trim().toCharArray())
            else SftpCredential.Password(if (wrongPassword) "deliberately-wrong".toCharArray() else state.resolve("secrets/password").readText().trim().toCharArray())
        })
    }
    private fun backend(vararg profiles: SftpProfile) = SftpStorageBackend(profiles.toList()).also { owned.add(it) }
    private fun workspace(backend: SftpStorageBackend): FileWorkspace = BackendFileWorkspace(BackendRegistry(listOf(backend)))
    private fun <T> Outcome<T>.ok(): T = when (this) {
        is Outcome.Success -> value
        is Outcome.Failed -> throw AssertionError("${failure.code}: ${failure.message}")
    }
    private fun <T> Outcome<T>.failure(code: FailureCode): Failure {
        assertTrue("Expected $code, got $this", this is Outcome.Failed)
        return (this as Outcome.Failed).failure.also { assertEquals(code, it.code) }
    }
    private suspend fun bytes(workspace: FileWorkspace, loc: Location, offset: Long = 0): ByteArray {
        val result = ByteArrayOutputStream()
        workspace.openRead(loc, null, offset).ok().use { reader ->
            val buffer = ByteArray(65540) { 42 }
            assertEquals(0, reader.read(buffer, 2, 0))
            while (true) {
                val count = reader.read(buffer, 2, 65536)
                if (count == -1) break
                assertTrue(count in 1..32768)
                assertEquals(42.toByte(), buffer[0]); assertEquals(42.toByte(), buffer[1])
                assertEquals(42.toByte(), buffer.last())
                result.write(buffer, 2, count)
            }
        }
        return result.toByteArray()
    }
    @Test fun listingMetadataParentAndUtf8AddressesViaFileWorkspace() = runBlocking<Unit> {
        val workspace = workspace(backend(profile(), profile("sftp-only")))
        for (service in listOf("ssh", "sftp-only")) {
            val entries = mutableListOf<DirectoryEntry>()
            val events = mutableListOf<ListingEvent>()
            workspace.list(loc(service = service)) { events.add(it); if (it is ListingEvent.Entries) entries.addAll(it.entries) }.ok()
            assertTrue(events.last() is ListingEvent.Totals)
            assertFalse(entries.any { it.rawName in setOf(".", "..") })
            assertTrue(entries.any { it.rawName == ".hidden" })
            val link = entries.single { it.rawName == "link-file" }
            assertEquals(EntryType.SYMBOLIC_LINK, link.metadata.type.valueOrNull())
            assertEquals("link-target.txt", link.metadata.symlinkTarget.valueOrNull())
            assertNull(link.evidence.objectToken); assertNull(link.evidence.revisionToken)
            assertTrue(link.metadata.inode is Metadata.Unknown)
            val unicode = loc("/data/space dir/café 雪 🦎.txt", service)
            assertEquals(unicode, workspace.inspect(unicode).ok().location)
            assertArrayEquals(state.resolve("data/$service/space dir/café 雪 🦎.txt").readBytes(), bytes(workspace, unicode))
            assertEquals(ParentNavigation.Available(loc("/data/space dir", service)), workspace.parent(unicode).ok())
            assertTrue(workspace.parent(loc("/", service)).ok() is ParentNavigation.Boundary)
            assertEquals(UnknownReason.NOT_REPORTED, (workspace.inspect(unicode).ok().metadata.linkCount as Metadata.Unknown).reason)
        }
    }
    @Test fun boundedReadAndOffsetsAreRealAndLinksNeverFollowed() = runBlocking<Unit> {
        val workspace = workspace(backend(profile()))
        val payload = loc("/data/transfers/payload.bin")
        val tail = bytes(workspace, payload, 16777201)
        assertArrayEquals(state.resolve("data/ssh/transfers/payload.bin").readBytes().copyOfRange(16777201, 16777216), tail)
        assertArrayEquals(byteArrayOf(), bytes(workspace, payload, 16777216))
        workspace.openRead(payload, null, -1).failure(FailureCode.INVALID_INPUT)
        workspace.openRead(loc("/data/link-file"), null).failure(FailureCode.UNSUPPORTED)
        workspace.openRead(loc("/data/cycle/hello.txt"), null).failure(FailureCode.UNSUPPORTED)
        workspace.openRead(loc("/data/broken-link"), null).failure(FailureCode.UNSUPPORTED)
        workspace.openRead(loc("/data/empty"), null).failure(FailureCode.UNSUPPORTED)
        workspace.inspect(loc("/data/no-such-file")).failure(FailureCode.NOT_FOUND)
    }
    @Test fun passwordAndPassphraseProtectedKeyAuthenticateWithoutProviderReplacement() = runBlocking<Unit> {
        val before = Security.getProviders().map { it.name }
        for (service in listOf("ssh", "sftp-only")) for (key in listOf(false, true)) {
            val workspace = workspace(backend(profile(service, key)))
            assertArrayEquals(state.resolve("data/$service/hello.txt").readBytes(), bytes(workspace, loc("/data/hello.txt", service)))
        }
        assertEquals(before, Security.getProviders().map { it.name })
    }
    @Test fun authenticationAndUnapprovedHostKeysFailWithSafeDiagnostics() = runBlocking<Unit> {
        for (profile in listOf(profile(wrongPassword = true), profile(key = true, wrongPassphrase = true), profile(wrongHost = true))) {
            val failure = workspace(backend(profile)).inspect(loc()).failure(FailureCode.DENIED)
            val diagnostic = failure.toString()
            assertFalse(diagnostic.contains(state.resolve("secrets/password").readText().trim()))
            assertFalse(diagnostic.contains(state.resolve("secrets/key-passphrase").readText().trim()))
            assertFalse(diagnostic.contains("deliberately-wrong"))
            assertFalse(diagnostic.contains("fixture@"))
        }
    }
    @Test fun sourceChangesAreDetectedButEqualMetadataNeverClaimsIdentity() = runBlocking<Unit> {
        val workspace = workspace(backend(profile()))
        val location = loc("/data/changes/object.txt")
        val before = workspace.inspect(location).ok()
        assertNull(before.evidence.objectToken); assertNull(before.evidence.revisionToken)
        workspace.openRead(location, before.evidence).failure(FailureCode.UNSUPPORTED)
        val external = state.resolve("data/ssh/changes/object.txt")
        val original = external.readBytes()
        val time = Files.getLastModifiedTime(external.toPath())
        try {
            external.writeText("Changed externally through controlled fixture tree\n")
            Files.setLastModifiedTime(external.toPath(), FileTime.fromMillis(time.toMillis() + 86400000))
            workspace.openRead(location, before.evidence).failure(FailureCode.CHANGED)
            assertArrayEquals(external.readBytes(), bytes(workspace, location))
        } finally { external.writeBytes(original); Files.setLastModifiedTime(external.toPath(), time) }
    }
    @Test fun exclusiveCreationHandleOwnedWritesAndUnsupportedDurability() = runBlocking<Unit> {
        val backend = backend(profile())
        val workspace = workspace(backend)
        val name = "sftp-acceptance-${UUID.randomUUID()}"
        val directory = backend.create(loc(), name, CreationKind.DIRECTORY).ok().location
        val created = backend.create(directory, "created 雪.txt", CreationKind.EMPTY_FILE).ok()
        assertArrayEquals(byteArrayOf(), bytes(workspace, created.location))
        assertTrue(backend.create(directory, "created 雪.txt", CreationKind.EMPTY_FILE) is Outcome.Failed)
        val stage = backend.stage(directory, "test-operation").ok()
        assertNull(stage.initialEvidence.objectToken); assertNull(stage.initialEvidence.revisionToken)
        backend.openWrite(stage.copy(), null).failure(FailureCode.UNSUPPORTED)
        val data = ByteArray(100003) { (it % 127).toByte() }
        backend.openWrite(stage, null).ok().use { writer ->
            writer.write(data, 1, data.size - 2)
            try { writer.checkpoint(); fail("Checkpoint must not claim durable revision") }
            catch (e: SftpIoException) { assertEquals(FailureCode.UNSUPPORTED, e.failure.code) }
        }
        assertArrayEquals(data.copyOfRange(1, data.size - 1), bytes(workspace, stage.location))
        backend.openWrite(stage, null).failure(FailureCode.UNSUPPORTED)
        val spare = backend.stage(directory, "not-opened").ok()
        backend.releaseStage(spare).ok()
        backend.releaseStage(spare).failure(FailureCode.UNSUPPORTED)
        assertNotNull(workspace.inspect(spare.location).ok()) // release is not deletion/cleanup.
        val resumed = backend.stage(directory, "resume-denied").ok()
        backend.openWrite(resumed, ResumePoint(resumed.initialEvidence, 0, Digest(ChecksumAlgorithm.SHA256, "0".repeat(64)))).failure(FailureCode.UNSUPPORTED)
        backend.releaseStage(resumed).ok()
    }
    @Test fun unsafeMutationsAndJobSubmissionRefuseWithoutChangingSource() = runBlocking<Unit> {
        val backend = backend(profile())
        val workspace = workspace(backend)
        val entry = workspace.inspect(loc("/data/hello.txt")).ok()
        val source = SourceObject(entry.location, entry.evidence)
        val before = bytes(workspace, entry.location)
        for (guarantee in MutationGuarantee.entries) {
            backend.rename(source, loc(), "refused.txt", DestinationExpectation.Absent, guarantee).failure(FailureCode.UNSUPPORTED)
            backend.delete(source, guarantee).failure(FailureCode.UNSUPPORTED)
        }
        backend.setMode(source, PosixMode(0x180)).failure(FailureCode.UNSUPPORTED)
        backend.setModified(source, java.time.Instant.now()).failure(FailureCode.UNSUPPORTED)
        backend.setOwner(source, 0, null).failure(FailureCode.UNSUPPORTED)
        workspace.submit(OperationRequest.Create(loc(), "job-not-queued", CreationKind.EMPTY_FILE)).failure(FailureCode.UNSUPPORTED)
        assertArrayEquals(before, bytes(workspace, entry.location))
        val caps = workspace.capabilities(entry.location).ok()
        assertTrue(caps[Capability.RESUME_WRITE] is CapabilitySupport.Unavailable)
        assertTrue(caps[Capability.DELETE] is CapabilitySupport.Unavailable)
    }
    @Test fun linkCreationRefusesUnnegotiatedServerOrderWithoutSideEffects() = runBlocking<Unit> {
        val backend = backend(profile())
        val name = "sftp-link-${UUID.randomUUID()}"
        backend.createLink(loc(), name, LinkTarget.Symbolic("space dir/café 雪 🦎.txt"), MutationGuarantee.CONDITIONAL).failure(FailureCode.UNSUPPORTED)
        workspace(backend).inspect(loc("/data/$name")).failure(FailureCode.NOT_FOUND)
    }
    @Test fun cancellationDuringListingStopsObserverAndClosesSession() = runBlocking<Unit> {
        val workspace = workspace(backend(profile("sftp-only")))
        val entered = CompletableDeferred<Unit>()
        var batches = 0
        val task = launch {
            workspace.list(loc("/data/ten-thousand", "sftp-only")) {
                if (it is ListingEvent.Entries) { batches++; entered.complete(Unit); awaitCancellation() }
            }
            fail("Cancelled listing returned normally")
        }
        withTimeout(10000) { entered.await() }
        withTimeout(3000) { task.cancelAndJoin() }
        assertTrue(task.isCancelled)
        assertEquals(1, batches)
        assertNotNull(workspace.inspect(loc("/data/hello.txt", "sftp-only")).ok())
    }
    @Test fun cancellationWinsStageDeliveryReleasingRegistryAndRetainingRemotePartial() = runBlocking<Unit> {
        val backend = backend(profile())
        val workspace = workspace(backend)
        suspend fun partials(): Set<Location> {
            val found = mutableSetOf<Location>()
            workspace.list(loc()) { event -> if (event is ListingEvent.Entries)
                found.addAll(event.entries.filter { it.rawName.startsWith(".filexplorer-") }.map { it.location }) }.ok()
            return found
        }
        val before = partials()
        val tasks = LinkedBlockingQueue<Runnable>()
        val released = AtomicBoolean()
        val gate = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (released.get()) Dispatchers.Default.dispatch(context, block) else tasks.add(block)
            }
        }
        fun next() = tasks.poll(10, TimeUnit.SECONDS) ?: throw AssertionError("No bounded stage delivery")
        val pending = async(gate, start = CoroutineStart.UNDISPATCHED) { backend.stage(loc(), "cancel-at-delivery") }
        try {
            next().run() // Deliver successful authenticated connection, allowing exclusive OPEN.
            val delivery = next() // Exclusive OPEN completed and stage registered, caller has not received it.
            assertEquals(1, backend.pendingStageHandleCount)
            pending.cancel()
            // Prompt cancellation is checked at dispatch; run the queued delivery to lose its result.
            delivery.run()
        } finally {
            released.set(true)
            pending.cancel()
            while (true) (tasks.poll() ?: break).run()
            withTimeout(3000) { pending.join() }
        }
        assertEquals(0, backend.pendingStageHandleCount)
        assertTrue(pending.isCancelled)
        val retained = partials() - before
        assertEquals(1, retained.size)
        assertEquals(0L, workspace.inspect(retained.single()).ok().metadata.sizeBytes.valueOrNull())
        val second = backend.stage(loc(), "close-with-unused-stage").ok()
        assertEquals(1, backend.pendingStageHandleCount)
        backend.close()
        assertEquals(0, backend.pendingStageHandleCount)
        backend.releaseStage(second).failure(FailureCode.UNSUPPORTED)
        assertNotNull(workspace(backend(profile())).inspect(second.location).ok())
    }
    @Test fun cancellationClosesActualBlockedNetworkReadBeforeRequestTimeout() = runBlocking<Unit> {
        val workspace = workspace(backend(profile()))
        val reader = workspace.openRead(loc("/data/transfers/payload.bin"), null).ok()
        val digest = MessageDigest.getInstance("SHA-256").digest(requireNotNull(state.parentFile).absolutePath.toByteArray())
            .joinToString("") { "%02x".format(it) }.take(12)
        val container = "fx-proto-$digest-ssh-1"
        fun docker(action: String) {
            val process = ProcessBuilder("docker", action, container).redirectErrorStream(true).start()
            assertTrue("Bounded fixture $action", process.waitFor(5, TimeUnit.SECONDS))
            assertEquals("Fixture $action failed", 0, process.exitValue())
        }
        docker("pause")
        try {
            val entered = CompletableDeferred<Unit>()
            val task = launch {
                entered.complete(Unit)
                reader.read(ByteArray(32768))
                fail("Paused server read completed without cancellation")
            }
            entered.await()
            delay(150) // Allow the real request to reach the paused peer; server cannot answer.
            withTimeout(3000) { task.cancelAndJoin() }
            assertTrue(task.isCancelled)
        } finally {
            docker("unpause")
            runCatching { reader.close() } // Transport was intentionally closed by cancellation.
        }
        assertNotNull(workspace.inspect(loc("/data/hello.txt")).ok())
    }
    @Test fun closedBackendDoesNotReconnectAndEndpointIdentityDoesNotAlias() = runBlocking<Unit> {
        val backend = backend(profile())
        val workspace = workspace(backend)
        val wrong = loc().copy(endpoint = endpoint().copy(host = "localhost"))
        workspace.inspect(wrong).failure(FailureCode.UNSUPPORTED)
        backend.close()
        workspace.inspect(loc()).failure(FailureCode.DISCONNECTED)
    }
}
