package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.security.Security
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/** Actual loopback Samba, no system mounts or mock file IO. Opt in through the harness. */
class SmbFixtureTest {
    private lateinit var state: File
    private val owned = mutableListOf<SmbStorageBackend>()
    @Before fun fixture() {
        val path = System.getenv("FILEXPLORER_FIXTURE_STATE")
        Assume.assumeTrue("Use remote/tools/smb-fixture-test.sh", !path.isNullOrEmpty())
        state = File(path!!)
        require(state.resolve("initialized").isFile)
    }
    @After fun release() { owned.forEach { it.close() } }
    private fun endpoint(share: String = "files") = RemoteEndpoint(EndpointId("smb-fixture-$share"), RemoteProtocol.SMB3, "127.0.0.1", 24445, share)
    private fun loc(path: String = "/", share: String = "files") = Location.Remote(endpoint(share), AbsolutePath(path))
    private fun profile(wrong: Boolean = false, share: String = "files") = SmbProfile(endpoint(share), SmbCredentials {
        SmbPassword("fixture", if (wrong) "deliberately-wrong".toCharArray()
            else state.resolve("secrets/password").readText().trim().toCharArray(), "FIXTURE")
    })
    private fun backend(vararg profiles: SmbProfile) = SmbStorageBackend(profiles.toList()).also { owned.add(it) }
    private fun workspace(b: SmbStorageBackend): FileWorkspace = BackendFileWorkspace(BackendRegistry(listOf(b)))
    private fun <T> Outcome<T>.ok(): T = when (this) {
        is Outcome.Success -> value
        is Outcome.Failed -> throw AssertionError("${failure.code}: ${failure.message}")
    }
    private fun Outcome<*>.fail(code: FailureCode): Failure {
        assertTrue("Expected safe failure $code", this is Outcome.Failed)
        return (this as Outcome.Failed).failure.also { assertEquals(code, it.code) }
    }
    private suspend fun bytes(w: FileWorkspace, location: Location, offset: Long = 0): ByteArray {
        val out = ByteArrayOutputStream()
        w.openRead(location, null, offset).ok().use { r ->
            val buffer = ByteArray(70004) { 42 }
            assertEquals(0, r.read(buffer, 2, 0))
            while (true) {
                val n = r.read(buffer, 2, 70000)
                if (n == -1) break
                assertTrue(n in 1..65536)
                assertEquals(42.toByte(), buffer[0]); assertEquals(42.toByte(), buffer[1]); assertEquals(42.toByte(), buffer.last())
                out.write(buffer, 2, n)
            }
        }
        return out.toByteArray()
    }
    @Test fun negotiatedEncryptedSmb3MetadataAndShareBoundaryThroughWorkspace() = runBlocking<Unit> {
        val providers = Security.getProviders().map { it.name }
        val b = backend(profile()); val w = workspace(b)
        val protection = b.protection(loc()).ok()
        assertEquals("SMB_3_1_1", protection.dialect)
        assertTrue(protection.encryptionActive); assertTrue(protection.authenticatedIntegrity)
        val entries = mutableListOf<DirectoryEntry>(); var completed = false
        w.list(loc()) { when (it) {
            is ListingEvent.Entries -> { assertTrue(it.entries.size <= 128); entries.addAll(it.entries) }
            is ListingEvent.Totals -> completed = true
            is ListingEvent.Incomplete -> fail("Unexpected partial enumeration")
        } }.ok()
        assertTrue(completed); assertTrue(entries.any { it.rawName == ".hidden" })
        assertFalse(entries.any { it.rawName in setOf(".", "..") })
        val e = w.inspect(loc("/hello.txt")).ok()
        assertTrue(e.metadata.type is Metadata.Synthetic)
        assertEquals(EntryType.REGULAR_FILE, e.metadata.type.valueOrNull())
        assertEquals(state.resolve("data/smb/hello.txt").length(), e.metadata.sizeBytes.valueOrNull())
        assertEquals("2025-01-01T00:00:00Z", e.metadata.modified.valueOrNull().toString())
        assertTrue(e.metadata.mode is Metadata.Unknown); assertTrue(e.metadata.owner is Metadata.Unknown)
        assertTrue(e.metadata.inode is Metadata.Unknown); assertTrue(e.metadata.device is Metadata.Unknown)
        assertNull(e.evidence.objectToken); assertNull(e.evidence.revisionToken)
        assertTrue(b.properties(loc("/hello.txt")).ok().fileIndex != 0L)
        assertEquals(ParentNavigation.Available(loc()), w.parent(loc("/hello.txt")).ok())
        assertTrue(w.parent(loc()).ok() is ParentNavigation.Boundary)
        assertEquals(providers, Security.getProviders().map { it.name })
        assertEquals(0, b.activeConnectionCount)
    }
    @Test fun unicodePercentPlusAndHiddenNamesRetainExactShareQualifiedIdentity() = runBlocking<Unit> {
        val b = backend(profile()); val w = workspace(b)
        val unicode = loc("/space dir/café 雪 🦎.txt")
        assertEquals(unicode, w.inspect(unicode).ok().location)
        assertArrayEquals(state.resolve("data/smb/space dir/café 雪 🦎.txt").readBytes(), bytes(w, unicode))
        for (name in listOf("plus+percent%252F.txt", "é.txt", "e\u0301.txt", ".hidden-smb")) {
            val e = b.create(loc(), name, CreationKind.EMPTY_FILE).ok()
            assertEquals(loc("/$name"), e.location); assertEquals(name, e.rawName)
            assertTrue(state.resolve("data/smb/$name").isFile)
        }
        val names = mutableListOf<String>()
        w.list(loc()) { if (it is ListingEvent.Entries) names.addAll(it.entries.map { e -> e.rawName }) }.ok()
        assertTrue(names.containsAll(listOf("plus+percent%252F.txt", "é.txt", "e\u0301.txt", ".hidden-smb")))
    }
    @Test fun realBoundedBytesOffsetsAndSparseTailOverFourGiB() = runBlocking<Unit> {
        val w = workspace(backend(profile()))
        val payload = loc("/transfers/payload.bin")
        assertArrayEquals(state.resolve("data/smb/transfers/payload.bin").readBytes(), bytes(w, payload))
        assertArrayEquals(state.resolve("data/smb/transfers/payload.bin").readBytes().takeLast(15).toByteArray(), bytes(w, payload, 16777201))
        assertArrayEquals(byteArrayOf(), bytes(w, payload, 16777216))
        val sparse = loc("/transfers/over-4GiB.sparse")
        assertEquals(4294967313L, w.inspect(sparse).ok().metadata.sizeBytes.valueOrNull())
        assertArrayEquals("TAIL\n".toByteArray(), bytes(w, sparse, 4294967308))
        w.openRead(payload, null, -1).fail(FailureCode.INVALID_INPUT)
    }
    @Test fun badAuthenticationAndUnregisteredSharesHaveSecretFreeFailures() = runBlocking<Unit> {
        val w = workspace(backend(profile(wrong = true)))
        val f = w.inspect(loc()).fail(FailureCode.DENIED)
        assertFalse(f.toString().contains("deliberately-wrong"))
        assertFalse(f.toString().contains(state.resolve("secrets/password").readText().trim()))
        assertNull(f.location)
        val b = backend(profile()); b.inspect(loc(share = "IPC$")).fail(FailureCode.INVALID_INPUT)
        val missing = backend(profile(share = "unapproved-missing"))
        assertTrue(missing.inspect(loc(share = "unapproved-missing")) is Outcome.Failed)
        assertEquals(0, b.activeConnectionCount); assertEquals(0, missing.activeConnectionCount)
    }
    @Test fun ambiguousNamesAreRefusedBeforeRequestsAndLinksAreNeverTraversed() = runBlocking<Unit> {
        val b = backend(profile()); val w = workspace(b)
        for (path in listOf("//hello.txt", "/../hello.txt", "/space dir/", "/hello.txt:stream", "/hel*.txt", "/hello.txt.", "/bad\\name")) {
            w.inspect(loc(path)).fail(FailureCode.INVALID_INPUT)
            assertEquals(0, b.activeConnectionCount)
        }
        for (path in listOf("/link-file", "/broken-link", "/cycle/hello.txt")) {
            val result = w.openRead(loc(path), null)
            assertTrue("Observed link/refusal, never target bytes", result is Outcome.Failed)
            if (result is Outcome.Failed) assertTrue(result.failure.code in setOf(FailureCode.UNSUPPORTED, FailureCode.NOT_FOUND, FailureCode.DENIED))
        }
        w.openRead(loc("/empty"), null).fail(FailureCode.UNSUPPORTED)
    }
    @Test fun tenThousandEntriesArePagedAndCancellationReleasesConnection() = runBlocking<Unit> {
        val b = backend(profile()); val w = workspace(b)
        val names = mutableSetOf<String>(); var batches = 0
        w.list(loc("/ten-thousand")) { if (it is ListingEvent.Entries) {
            assertTrue(it.entries.size <= 128); batches++; names.addAll(it.entries.map { e -> e.rawName })
        } }.ok()
        assertEquals(10000, names.size); assertTrue(batches > 70)
        assertTrue(names.contains("entry-09999.txt"))
        val first = CompletableDeferred<Unit>()
        val job = launch { w.list(loc("/ten-thousand")) { if (it is ListingEvent.Entries) { first.complete(Unit); awaitCancellation() } } }
        withTimeout(5000) { first.await() }; withTimeout(2000) { job.cancelAndJoin() }
        assertEquals(0, b.activeConnectionCount)
    }
    @Test fun changedFactsRefuseReadsAndEqualFactsNeverBecomeIdentityTokens() = runBlocking<Unit> {
        val w = workspace(backend(profile()))
        val l = loc("/changes/object.txt"); val before = w.inspect(l).ok()
        w.openRead(l, before.evidence).fail(FailureCode.UNSUPPORTED)
        val file = state.resolve("data/smb/changes/object.txt")
        val original = file.readBytes()
        try {
            file.writeText("externally changed source with a different size\n")
            w.openRead(l, before.evidence).fail(FailureCode.CHANGED)
            val after = w.inspect(l).ok()
            assertNull(after.evidence.objectToken); assertNull(after.evidence.revisionToken)
        } finally { file.writeBytes(original) }
    }
    @Test fun exclusiveCreationCollisionsAndStrictUnsupportedMutationPolicy() = runBlocking<Unit> {
        val b = backend(profile()); val w = workspace(b)
        val original = state.resolve("data/smb/hello.txt").readBytes()
        b.create(loc(), "hello.txt", CreationKind.EMPTY_FILE).fail(FailureCode.CONFLICT)
        b.create(loc(), "empty", CreationKind.DIRECTORY).fail(FailureCode.CONFLICT)
        val dir = b.create(loc(), "smb-new-${UUID.randomUUID()}", CreationKind.DIRECTORY).ok()
        assertEquals(EntryType.DIRECTORY, dir.metadata.type.valueOrNull())
        val src = SourceObject(loc("/hello.txt"), w.inspect(loc("/hello.txt")).ok().evidence)
        for (g in MutationGuarantee.entries) {
            b.delete(src, g).fail(FailureCode.UNSUPPORTED)
            b.rename(src, loc(), "renamed", DestinationExpectation.Absent, g).fail(FailureCode.UNSUPPORTED)
        }
        b.setMode(src, PosixMode(420)).fail(FailureCode.UNSUPPORTED)
        assertArrayEquals(original, state.resolve("data/smb/hello.txt").readBytes())
        assertTrue(w.capabilities(loc("/hello.txt")).ok()[Capability.ATOMIC_REPLACE] is CapabilitySupport.Unavailable)
        assertTrue(w.capabilities(loc("/hello.txt")).ok()[Capability.RESUME_WRITE] is CapabilitySupport.Unavailable)
    }
    @Test fun originalExclusiveStageWritesRealBytesNoReopenResumeOrDurableCheckpoint() = runBlocking<Unit> {
        val b = backend(profile()); val w = workspace(b)
        val stage = b.stage(loc(), "smb-owned-write").ok()
        assertNull(stage.initialEvidence.objectToken); assertNull(stage.initialEvidence.revisionToken)
        b.openWrite(stage.copy(), null).fail(FailureCode.UNSUPPORTED)
        // A second SMB open cannot obtain the stage while the exclusive handle is alive.
        w.openRead(stage.location, null).fail(FailureCode.CONFLICT)
        val content = ByteArray(200123) { (it % 251).toByte() }
        b.openWrite(stage, null).ok().use { writer ->
            writer.write(content, 3, 180000)
            try { writer.checkpoint(); fail("No durable checkpoint authority") }
            catch (e: SmbIoException) { assertEquals(FailureCode.UNSUPPORTED, e.failure.code) }
        }
        assertEquals(0, b.pendingStageHandleCount); assertEquals(0, b.activeConnectionCount)
        assertArrayEquals(content.copyOfRange(3, 180003), bytes(w, stage.location))
        b.openWrite(stage, null).fail(FailureCode.UNSUPPORTED)
        val evidence = w.inspect(stage.location).ok().evidence
        b.openWrite(stage, ResumePoint(evidence, 1, Digest(ChecksumAlgorithm.SHA256, "0".repeat(64)))).fail(FailureCode.UNSUPPORTED)
        b.publish(stage, evidence, loc(), "published", DestinationExpectation.Absent, MutationGuarantee.CHECKED).fail(FailureCode.UNSUPPORTED)
        assertTrue(state.resolve("data/smb/${(stage.location as Location.Remote).path.value.removePrefix("/")}").isFile)
    }
    @Test fun backendCloseAndLostStageDeliveryRemoveRegistryButRetainPartial() = runBlocking<Unit> {
        val b = backend(profile())
        val stage = b.stage(loc(), "pending-close").ok()
        assertEquals(1, b.pendingStageHandleCount)
        b.close(); assertEquals(0, b.pendingStageHandleCount); assertEquals(0, b.activeConnectionCount)
        assertTrue(state.resolve("data/smb/${(stage.location as Location.Remote).path.value.removePrefix("/")}").exists())
        val b2 = backend(profile())
        val dispatcher = QueueDispatcher()
        val job = launch(dispatcher) { b2.stage(loc(), "cancel-at-delivery").ok() }
        dispatcher.runNext()
        // First resume after connect; run it to issue/create/register the real remote stage.
        dispatcher.runNext()
        val delivery = withContext(Dispatchers.IO) { dispatcher.queue.poll(8, TimeUnit.SECONDS) ?: throw AssertionError("Stage delivery missing") }
        assertEquals(1, b2.pendingStageHandleCount)
        job.cancel(); delivery.run(); dispatcher.drain(); withTimeout(3000) { job.join() }
        assertEquals(0, b2.pendingStageHandleCount); assertEquals(0, b2.activeConnectionCount)
    }
    private class QueueDispatcher : CoroutineDispatcher() {
        val queue = LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { queue.add(block) }
        fun runNext() { (queue.poll(8, TimeUnit.SECONDS) ?: throw AssertionError("Missing continuation")).run() }
        fun drain() { while (true) (queue.poll() ?: return).run() }
    }
    @Test fun stageHandleSurvivesLocalPathReplacementWithoutWritingTheReplacement() = runBlocking<Unit> {
        val b = backend(profile())
        val stage = b.stage(loc(), "handle-bound-not-path-bound").ok()
        val path = state.resolve("data/smb/${(stage.location as Location.Remote).path.value.removePrefix("/")}")
        val retained = path.resolveSibling(path.name + ".retained")
        // A local server administrator can bypass SMB share masks. This must never turn
        // the new pathname object into the writer's target or a valid publication receipt.
        Files.move(path.toPath(), retained.toPath())
        path.writeText("replacement object")
        b.openWrite(stage, null).ok().use { it.write("original handle bytes".toByteArray()) }
        assertEquals("replacement object", path.readText())
        assertEquals("original handle bytes", retained.readText())
        assertEquals(0, b.activeConnectionCount)
    }
    @Test fun releaseUnusedStageReallyReleasesHandleAndRetainsPathAndCannotSucceedTwice() = runBlocking<Unit> {
        val b = backend(profile()); val stage = b.stage(loc(), "release-handle-only").ok()
        workspace(b).openRead(stage.location, null).fail(FailureCode.CONFLICT)
        b.releaseStage(stage).ok()
        assertEquals(0, b.pendingStageHandleCount); assertEquals(0, b.activeConnectionCount)
        assertArrayEquals(byteArrayOf(), bytes(workspace(b), stage.location))
        b.releaseStage(stage).fail(FailureCode.UNSUPPORTED)
        b.openWrite(stage, null).fail(FailureCode.UNSUPPORTED)
    }
    @Test fun pausedRealPeerReadCancelsBeforeTimeoutAndClosesHandle() = runBlocking<Unit> {
        val b = backend(profile()); val reader = workspace(b).openRead(loc("/transfers/payload.bin"), null).ok()
        val digest = MessageDigest.getInstance("SHA-256").digest(state.parentFile!!.toPath().toRealPath().toString().toByteArray())
            .joinToString("") { "%02x".format(it) }.take(12)
        val container = "fx-proto-$digest-smb-1"
        fun docker(action: String) {
            val p = ProcessBuilder("docker", action, container).redirectErrorStream(true).start()
            p.inputStream.readBytes(); check(p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0) { "Owned SMB pause control failed" }
        }
        docker("pause")
        try {
            val started = CompletableDeferred<Unit>()
            val job = launch { started.complete(Unit); reader.read(ByteArray(65536)) }
            started.await(); delay(150)
            withTimeout(2000) { job.cancelAndJoin() }
            assertEquals(0, b.activeConnectionCount)
        } finally { docker("unpause"); reader.close() }
    }
}
