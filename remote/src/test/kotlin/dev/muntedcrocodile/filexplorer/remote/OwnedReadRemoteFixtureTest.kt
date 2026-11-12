package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runners.MethodSorters
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.file.*
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Opt-in STAGE1 real protocol reads only. No backend create/write/rename/delete calls.
 * Host-side attributed empty input is the only dataset setup; original harness resets it.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class OwnedReadRemoteFixtureTest {
    companion object {
        // Actual uncertain owners stay strongly retained until this test worker exits. An
        // exit is NOT typed retirement or a durable app reconciliation acknowledgement.
        private val retainedFailures = CopyOnWriteArrayList<Fixture>()
    }
    private data class Fixture(val backend: StorageBackend, val workspace: FileWorkspace,
        val root: Location.Remote, val disk: Path, val kind: ObservedPathInterpretation,
        val readers: CopyOnWriteArrayList<OwnedObservedRead> = CopyOnWriteArrayList(),
        val notes: MutableList<String> = ArrayList())
    private fun fixture(protocol: RemoteProtocol): Fixture {
        val configured = System.getenv("FILEXPLORER_FIXTURE_STATE")
        Assume.assumeTrue("Requires assigned original cd9 Stage1 window", !configured.isNullOrEmpty())
        val state = Paths.get(configured!!)
        require(state == Paths.get("/work/filexplorer-a/test-fixtures/protocols/.state"))
        require(Files.isRegularFile(state.resolve("initialized"), LinkOption.NOFOLLOW_LINKS))
        fun password() = Files.readString(state.resolve("secrets/password")).trim().toCharArray()
        val backend: StorageBackend; val root: Location.Remote; val disk: Path; val kind: ObservedPathInterpretation
        when(protocol) {
            RemoteProtocol.SFTP -> {
                val e = RemoteEndpoint(EndpointId("owned-read-stage1-sftp"), protocol, "127.0.0.1", 22223)
                backend = SftpStorageBackend(listOf(SftpProfile(e, "fixture",
                    listOf(SftpHostKey.fromOpenSshPublicKey(Files.readString(state.resolve("trust/sftp-only-host.pub")))),
                    SftpCredentials { SftpCredential.Password(password()) })))
                root = Location.Remote(e, AbsolutePath("/data")); disk = state.resolve("data/sftp-only"); kind = ObservedPathInterpretation.SFTP_PATH_RESOLUTION
            }
            RemoteProtocol.SMB3 -> {
                val e = RemoteEndpoint(EndpointId("owned-read-stage1-smb"), protocol, "127.0.0.1", 24445, "files")
                backend = SmbStorageBackend(listOf(SmbProfile(e, SmbCredentials { SmbPassword("fixture", password(), "FIXTURE") })))
                root = Location.Remote(e, AbsolutePath("/")); disk = state.resolve("data/smb"); kind = ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE
            }
            else -> {
                val e = RemoteEndpoint(EndpointId("owned-read-stage1-dav"), protocol, "localhost", 24443)
                backend = WebDavStorageBackend(listOf(WebDavProfile(e, WebDavCredentials { WebDavPassword("fixture", password()) },
                    WebDavTrust.PrivateCa(Files.readAllBytes(state.resolve("trust/ca.crt"))))))
                root = Location.Remote(e, AbsolutePath("/")); disk = state.resolve("data/webdav"); kind = ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION
            }
        }
        return Fixture(backend, BackendFileWorkspace(BackendRegistry(listOf(backend))), root, disk, kind)
    }
    private fun <T> Outcome<T>.ok(): T = when(this) { is Outcome.Success -> value; is Outcome.Failed -> throw AssertionError("Actual port refused: ${failure.code}: ${failure.message}") }
    private fun location(f: Fixture, name: String) = f.root.copy(path = AbsolutePath(f.root.path.value.trimEnd('/') + "/" + if (f.kind == ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION) name.split('/').joinToString("/") { DavPaths.encode(it) } else name))
    private suspend fun source(f: Fixture, name: String) = f.workspace.inspect(location(f, name)).ok().let { ObservedPathSource(it.location, PathObservation.from(it), f.kind) }
    private fun hostPrefix(path: Path, limit: Int): ByteArray {
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
        val bytes = ByteBuffer.allocate(limit)
        Files.newByteChannel(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { ch ->
            while (bytes.hasRemaining()) { if (ch.read(bytes) == -1) break }
        }
        return bytes.array().copyOf(bytes.position())
    }
    private fun custody(f: Fixture) = (f.backend as OwnedIoInspection).inspectOwnedIo().ok()
    private fun capture(f: Fixture, request: ObservedReadRequest, ref: AtomicReference<OwnedObservedRead>, reader: OwnedObservedRead) {
        f.readers += reader
        check(ref.compareAndSet(null, reader)) { "Actual callback repeated" }
        val snapshot = reader.snapshot()
        assertEquals(ObservedReadState.OPENING, snapshot.state); assertEquals(request, snapshot.request)
        assertEquals(reader.id, snapshot.id); assertEquals(0L, snapshot.observedBytes); assertEquals(0L, snapshot.readCalls)
        assertTrue(custody(f).entries.any { it.read?.let { snap -> snap.id == reader.id && snap.request == request } == true })
    }
    private suspend fun open(f: Fixture, source: ObservedPathSource, cap: Long): OwnedObservedRead {
        val request = ObservedReadRequest(source, Instant.now(), cap).owned(); val ref = AtomicReference<OwnedObservedRead>()
        f.workspace.openReadObserved(request) { capture(f, request, ref, it) }.ok()
        return ref.get()!!.also { assertEquals(ObservedReadState.OPEN, it.snapshot().state); assertEquals(request, it.snapshot().request) }
    }
    private suspend fun closeReader(f: Fixture, reader: OwnedObservedRead) {
        reader.closeAndJoin().ok(); assertEquals(ObservedReadState.CLOSED, reader.snapshot().state)
        reader.closeAndJoin().ok()
        assertTrue(custody(f).entries.isEmpty())
    }
    private suspend fun eofCase(f: Fixture, name: String, expected: ByteArray) {
        val original = source(f, name); val read = open(f, original, expected.size.toLong() + 4096)
        val request = read.snapshot().request
        val zeroCalls = read.snapshot().readCalls; assertEquals(0, read.read(ByteArray(8), 2, 0)); assertEquals(zeroCalls, read.snapshot().readCalls)
        val result = ByteArrayOutputStream(); val buffer = ByteArray(32772) { 42 }
        while (true) {
            val n = read.read(buffer, 2, 32768); if (n == -1) break
            assertTrue(n in 1..32768); assertEquals(42.toByte(), buffer[0]); assertEquals(42.toByte(), buffer.last()); result.write(buffer, 2, n)
        }
        val eofCalls = read.snapshot().readCalls
        assertEquals(-1, read.read(buffer, 2, 32768)); assertEquals(eofCalls, read.snapshot().readCalls)
        assertArrayEquals(expected, result.toByteArray())
        val receipt = read.finish().ok()
        assertEquals(read.id, receipt.id); assertEquals(request, receipt.request); assertEquals(original, receipt.request.source)
        assertEquals(expected.size.toLong(), receipt.observedBytes); assertTrue(receipt.eofObserved); assertTrue(receipt.readCalls > 0)
        assertEquals(original.expected.metadata.type, receipt.before!!.metadata.type)
        assertNull(observedPathMismatch(receipt.after!!, original, afterRead = true))
        assertTrue(receipt.checks.containsAll(ObservedReadCheck.entries))
        try { read.read(buffer, 2, 32768); fail("Finished reader must refuse further IO") } catch (_: IllegalStateException) {}
        f.notes += "EOF name=$name bytes=${receipt.observedBytes} readCalls=${receipt.readCalls} id=${read.id.value} originalFrozen=true provenancePreserved=true"
        closeReader(f, read)
    }
    private suspend fun capped(f: Fixture) {
        val expected = hostPrefix(f.disk.resolve("transfers/payload.bin"), 17) // BEFORE choosing original facts.
        val original = source(f, "transfers/payload.bin"); val read = open(f, original, 17)
        val result = ByteArrayOutputStream(); val buffer = ByteArray(32)
        while (read.snapshot().observedBytes < 17) { val n = read.read(buffer); assertTrue(n > 0); result.write(buffer, 0, n) }
        assertArrayEquals(expected, result.toByteArray()); assertFalse(read.snapshot().eofObserved)
        val receipt = read.finish().ok(); assertEquals(17L, receipt.observedBytes); assertFalse(receipt.eofObserved)
        assertEquals(original, receipt.request.source)
        f.notes += "CAP observed=17 eof=false id=${read.id.value} notWireBudget=true originalFrozen=true"
        closeReader(f, read)
    }
    // Cancellation is requested in the OPENING callback, before acquisition dispatch.
    // Actual metadata acquisition may race that signal: zero byte calls is NOT zero
    // network work. The proof is retained same-owner custody plus actual close/join.
    private suspend fun cancelBeforeAcquisition(f: Fixture) = coroutineScope {
        val original = source(f, "hello.txt"); val request = ObservedReadRequest(original, Instant.now(), 4096).owned()
        val ref = AtomicReference<OwnedObservedRead>(); lateinit var invocation: Deferred<Outcome<Unit>>
        invocation = async(start = CoroutineStart.LAZY) { f.workspace.openReadObserved(request) { reader -> capture(f, request, ref, reader); invocation.cancel() } }
        invocation.start()
        try { invocation.await(); fail("Caller cancellation must propagate") } catch (_: CancellationException) {}
        val read = ref.get()!!; assertEquals(request, read.snapshot().request)
        read.abort(); closeReader(f, read)
        assertEquals(0L, read.snapshot().observedBytes); assertEquals(0L, read.snapshot().readCalls)
        f.notes += "CANCEL_BEFORE_ACQUIRE sameOwner=${read.id.value} bytes=0 calls=0 closed=true"
    }
    private suspend fun discardedOpenDelivery(f: Fixture) {
        val original = source(f, "hello.txt"); val request = ObservedReadRequest(original, Instant.now(), 4096).owned()
        val executor = Executors.newSingleThreadExecutor(); val dispatcher = executor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val blockerEntered = CountDownLatch(1); val release = CountDownLatch(1)
        val ref = AtomicReference<OwnedObservedRead>(); val retained = CompletableDeferred<Unit>(); val delivered = AtomicBoolean()
        val invocation = scope.async {
            f.workspace.openReadObserved(request) { reader ->
                capture(f, request, ref, reader)
                executor.execute { blockerEntered.countDown(); check(release.await(10, TimeUnit.SECONDS)) }
                check(blockerEntered.await(5, TimeUnit.SECONDS)); retained.complete(Unit)
            }.also { delivered.set(true) }
        }
        try {
            withTimeout(10000) { retained.await(); while (ref.get()!!.snapshot().state == ObservedReadState.OPENING) delay(5) }
            val read = ref.get()!!; assertEquals(ObservedReadState.OPEN, read.snapshot().state)
            assertEquals(0L, read.snapshot().readCalls); assertEquals(request, read.snapshot().request)
            // The actual backend is OPEN; the caller executor is blocked before delivery.
            invocation.cancel(); release.countDown()
            try { invocation.await(); fail("Discarded facade return must remain cancellation") } catch (_: CancellationException) {}
            assertFalse(delivered.get()); assertSame(read, ref.get()); assertEquals(request, read.snapshot().request)
            read.abort(); closeReader(f, read)
            f.notes += "DISCARDED_OPEN sameOwner=${read.id.value} originalFrozen=true delivered=false closed=true"
        } finally {
            release.countDown(); invocation.cancel(); withContext(NonCancellable) { invocation.join() }
            scope.cancel(); dispatcher.close(); assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }
    private suspend fun run(protocol: RemoteProtocol) {
        val f = fixture(protocol); var failed: Throwable? = null
        try {
            assertTrue(ObservedPathVerb.READ_OWNED in f.backend.observedPathCapabilities())
            eofCase(f, "hello.txt", hostPrefix(f.disk.resolve("hello.txt"), 4096))
            val unicode = "space dir/café 雪 🦎.txt"
            eofCase(f, unicode, hostPrefix(f.disk.resolve(unicode), 4096))
            val empty = ".owned-read-stage1-empty-${UUID.randomUUID()}"; Files.createFile(f.disk.resolve(empty))
            f.notes += "ATTRIBUTED_EMPTY name=$empty"
            eofCase(f, empty, byteArrayOf())
            capped(f); cancelBeforeAcquisition(f); discardedOpenDelivery(f)
            f.notes += "PASS protocol=$protocol originalObservationsUnchanged=true inspectorEmpty=true noMutationPorts=true"
        } catch (error: Throwable) { failed = error; f.notes += "STOP protocol=$protocol failureClass=${error.javaClass.simpleName} noRefreshOrFallback=true"; throw error }
        finally {
            var unknown = false
            withContext(NonCancellable) {
                for (read in f.readers) {
                    read.abort(); val result = read.closeAndJoin()
                    if (result is Outcome.Failed) { unknown = true; f.notes += "RETAIN actualOwner=${read.id.value} phase=${read.snapshot().state} cleanup=${result.failure.code}" }
                }
            }
            if (unknown) retainedFailures += f else (f.backend as AutoCloseable).close()
            f.notes += "LOCAL_CUSTODY unknown=$unknown retainedUntilWorkerExitOnly=$unknown"
            Files.write(Paths.get("/tmp/filexplorer-owned-stage1-${protocol.name.lowercase()}-result.txt"), f.notes)
            if (unknown && failed == null) throw AssertionError("Actual owner retirement uncertain; retained, adapter stopped")
        }
    }
    @Test fun stage1aSftpOwnedRead() = runBlocking { run(RemoteProtocol.SFTP) }
    @Test fun stage1bSmbOwnedRead() = runBlocking { run(RemoteProtocol.SMB3) }
    @Test fun stage1cDavOwnedRead() = runBlocking { run(RemoteProtocol.HTTPS_WEBDAV) }
}
