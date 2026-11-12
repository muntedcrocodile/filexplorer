package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import java.io.ByteArrayOutputStream
import java.nio.file.*
import java.util.UUID

/** Opt-in actual protocol bytes. No synthetic transport success or Android execution. */
class ObservedRemoteFixtureTest {
    companion object {
        // Actual failed owners, not just their copied facts, remain held until worker exit.
        // Exit/reset is NOT a successful production close or reconciliation acknowledgement.
        private val rejectedCustody = java.util.concurrent.CopyOnWriteArrayList<Pair<StorageBackend, ObservedPathStreamWriter>>()
    }
    private lateinit var state: Path
    private val owned = ArrayList<AutoCloseable>()
    private data class Fixture(val backend: StorageBackend, val root: Location.Remote, val disk: Path, val kind: ObservedPathInterpretation)
    @Before fun setup() { val raw = System.getenv("FILEXPLORER_FIXTURE_STATE"); Assume.assumeTrue(!raw.isNullOrEmpty()); state = Paths.get(raw!!); require(Files.exists(state.resolve("initialized"))) }
    @After fun close() { owned.asReversed().forEach { it.close() } }
    private fun fixture(protocol: RemoteProtocol): Fixture {
        fun password() = Files.readString(state.resolve("secrets/password")).trim().toCharArray()
        return when (protocol) {
            RemoteProtocol.SFTP -> {
                val e = RemoteEndpoint(EndpointId("observed-sftp"), protocol, "127.0.0.1", 22223)
                val p = SftpProfile(e, "fixture", listOf(SftpHostKey.fromOpenSshPublicKey(Files.readString(state.resolve("trust/sftp-only-host.pub")))), SftpCredentials { SftpCredential.Password(password()) })
                val b = SftpStorageBackend(listOf(p)); owned += b
                Fixture(b, Location.Remote(e, AbsolutePath("/data")), state.resolve("data/sftp-only"), ObservedPathInterpretation.SFTP_PATH_RESOLUTION)
            }
            RemoteProtocol.SMB3 -> {
                val e = RemoteEndpoint(EndpointId("observed-smb"), protocol, "127.0.0.1", 24445, "files")
                val b = SmbStorageBackend(listOf(SmbProfile(e, SmbCredentials { SmbPassword("fixture", password(), "FIXTURE") }))); owned += b
                Fixture(b, Location.Remote(e, AbsolutePath("/")), state.resolve("data/smb"), ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE)
            }
            else -> {
                val e = RemoteEndpoint(EndpointId("observed-dav"), protocol, "localhost", 24443)
                val b = WebDavStorageBackend(listOf(WebDavProfile(e, WebDavCredentials { WebDavPassword("fixture", password()) }, WebDavTrust.PrivateCa(Files.readAllBytes(state.resolve("trust/ca.crt")))))); owned += b
                Fixture(b, Location.Remote(e, AbsolutePath("/")), state.resolve("data/webdav"), ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION)
            }
        }
    }
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> throw AssertionError("${failure.code}:${failure.message}") }
    private suspend fun parent(f: Fixture): ObservedPathDirectory {
        // Explicit caller preview BEFORE freezing original chosen evidence. Some Samba servers
        // derive creation-time from old atime; changed facts during a later scan still refuse.
        var count = 0; var complete = false
        f.backend.list(f.root) { when (it) {
            is ListingEvent.Entries -> { count += it.entries.size; check(count <= 10000) }
            is ListingEvent.Totals -> complete = true
            is ListingEvent.Incomplete -> error("Actual caller preview incomplete")
        } }.ok()
        check(complete)
        return f.backend.inspect(f.root).ok().let { ObservedPathDirectory(it.location, PathObservation.from(it)) }
    }
    private fun child(f: Fixture, name: String) = f.root.copy(path = AbsolutePath(f.root.path.value.trimEnd('/') + "/" + if (f.kind == ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION) DavPaths.encode(name) else name))
    private suspend fun source(f: Fixture, name: String) = f.backend.inspect(child(f, name)).ok().let { ObservedPathSource(it.location, PathObservation.from(it), f.kind) }
    private suspend fun read(f: Fixture, source: ObservedPathSource): ByteArray {
        val out = ByteArrayOutputStream()
        f.backend.openReadObserved(source).ok().use { r -> val buffer = ByteArray(33000) { 42 }; while (true) {
            val n = r.read(buffer, 2, 32768); if (n == -1) break
            assertTrue(n in 1..32768); assertEquals(42.toByte(), buffer[0]); assertEquals(42.toByte(), buffer.last()); out.write(buffer, 2, n)
        } }; return out.toByteArray()
    }
    @Test fun actualOwnedCreateReadbackExactNamesAndNoPlaceholderBeforeFirstWrite() = runBlocking {
        for (protocol in listOf(RemoteProtocol.SFTP, RemoteProtocol.SMB3, RemoteProtocol.HTTPS_WEBDAV)) {
            val f = fixture(protocol); val name = "owned β-${UUID.randomUUID()}.txt"; val expected = ByteArray(80011) { (it * 31).toByte() }; var captured: ObservedPathOutput? = null
            val writer = f.backend.openCreateObserved(ObservedPathCreateRequest(parent(f), name, "observed-test", f.kind, 10000, 100000)) { captured = it }.ok()
            assertFalse(Files.exists(f.disk.resolve(name)))
            try { writer.write(expected, 0, 41000); writer.write(expected, 41000, expected.size - 41000)
                val result = writer.finish().result
                if (protocol == RemoteProtocol.HTTPS_WEBDAV) assertTrue(DavPaths.samePath(child(f, name).path.value, (captured!!.location as Location.Remote).path.value))
                else assertEquals(child(f, name), captured!!.location)
                assertEquals(f.kind, captured!!.interpretation)
                assertEquals(ObservedPathDurability.NOT_CONFIRMED, result.durability)
                assertEquals(if (protocol == RemoteProtocol.HTTPS_WEBDAV) expected.size.toLong() else null, result.streamedBodyBytesWritten)
                assertArrayEquals(expected, read(f, result.actual!!))
                assertArrayEquals(expected, Files.readAllBytes(f.disk.resolve(name)))
            } finally { writer.abort(); writer.closeAndJoin() }
        }
    }
    @Test fun actualOwnedReplacementDoesNotTruncateAtOpenAndPreservesReturnedAddress() = runBlocking {
        for (protocol in listOf(RemoteProtocol.SFTP, RemoteProtocol.SMB3)) {
            val f = fixture(protocol); val name = "replace-${UUID.randomUUID()}"; val file = Files.writeString(f.disk.resolve(name), "original external bytes"); var captured: ObservedPathOutput? = null
            val old = source(f, name)
            val writer = f.backend.openReplaceOwnedObserved(ObservedPathReplaceRequest(old, parent(f), "replace-op", 10000, 100)) { captured = it }.ok()
            assertEquals("original external bytes".toByteArray().size.toLong(), Files.size(file))
            try { writer.write("new bytes".toByteArray()); val result = writer.finish().result
                assertEquals(old.location, captured!!.location); assertNull(result.streamedBodyBytesWritten)
                assertArrayEquals("new bytes".toByteArray(), read(f, result.actual!!)); assertEquals("new bytes", Files.readString(file))
            } finally { writer.abort(); writer.closeAndJoin() }
        }
    }
    @Test fun destinationArrivalIsNotOverwrittenAndStaleOriginalIsNeverRefreshed() = runBlocking {
        for (protocol in listOf(RemoteProtocol.SFTP, RemoteProtocol.SMB3, RemoteProtocol.HTTPS_WEBDAV)) {
            val f = fixture(protocol); val name = "race-${UUID.randomUUID()}"; var captured = false
            val writer = f.backend.openCreateObserved(ObservedPathCreateRequest(parent(f), name, "arrival", f.kind, 10000, 100)) { captured = true }.ok()
            Files.writeString(f.disk.resolve(name), "outside occupant")
            try { try { writer.write("wrong".toByteArray()); writer.finish(); fail("Must not overwrite arrival") } catch (_: Exception) { }
                assertEquals("outside occupant", Files.readString(f.disk.resolve(name))); assertFalse(captured)
            } finally { writer.abort(); writer.closeAndJoin() }
            val old = source(f, name); Files.writeString(f.disk.resolve(name), "different changed external source")
            val checked = f.backend.inspectObservedFile(old)
            assertEquals(FailureCode.CHANGED, (checked as Outcome.Failed).failure.code)
            assertEquals("different changed external source", Files.readString(f.disk.resolve(name)))
        }
    }
    @Test fun actualSmbAbsentRenameDeleteAndKnownDirectoryOrLinkRefusal() = runBlocking {
        val f = fixture(RemoteProtocol.SMB3); val original = "rename-${UUID.randomUUID()}"; val next = "$original-next"
        Files.writeString(f.disk.resolve(original), "held bytes")
        var captured: Location? = null
        val renamed = f.backend.renameObserved(source(f, original), parent(f), next, ObservedPathDestinationExpectation.Absent, 10000) { captured = it }.ok().result
        assertEquals(child(f, next), captured); assertEquals("held bytes", Files.readString(f.disk.resolve(next))); assertFalse(Files.exists(f.disk.resolve(original)))
        f.backend.deleteObserved(source(f, next), 10000).ok(); assertFalse(Files.exists(f.disk.resolve(next)))
        for (protocol in listOf(RemoteProtocol.SFTP, RemoteProtocol.SMB3)) {
            val linkFixture = if (protocol == RemoteProtocol.SMB3) f else fixture(protocol)
            var linkEntry: DirectoryEntry? = null
            linkFixture.backend.list(linkFixture.root) { if (it is ListingEvent.Entries) linkEntry = it.entries.firstOrNull { e -> e.rawName == "link-file" } ?: linkEntry }.ok()
            if (linkEntry != null) {
                val link = linkEntry!!.let { ObservedPathSource(it.location, PathObservation.from(it), linkFixture.kind) }
                assertTrue(linkFixture.backend.openReadObserved(link) is Outcome.Failed)
            } else {
                // This Samba configuration hides link entries and refuses inspect. There is
                // no available original observation to authorize; do not fabricate one.
                assertTrue(linkFixture.backend.inspect(child(linkFixture, "link-file")) is Outcome.Failed)
            }
            val dir = Files.createDirectory(linkFixture.disk.resolve("directory-${UUID.randomUUID()}"))
            val observedDir = source(linkFixture, dir.fileName.toString())
            assertTrue(linkFixture.backend.openReplaceOwnedObserved(ObservedPathReplaceRequest(observedDir, parent(linkFixture), "no-dir", 10000, 100)) { fail("No returned output") } is Outcome.Failed)
            assertTrue(Files.isDirectory(dir))
        }
    }
    @Test fun rejectedKnownResultDeliveryRetainsActualFileAndJoinedWriterNeverReplaysOrDeletes() = runBlocking {
        val notes = ArrayList<String>()
        try { for (protocol in listOf(RemoteProtocol.SFTP, RemoteProtocol.SMB3, RemoteProtocol.HTTPS_WEBDAV)) {
            val f = fixture(protocol); val name = "capture-${UUID.randomUUID()}"; var actual: ObservedPathOutput? = null
            val chosenParent = parent(f)
            val writer = f.backend.openCreateObserved(ObservedPathCreateRequest(chosenParent, name, "capture-op", f.kind, 10000, 100)) {
                actual = it; throw java.io.IOException("Injected journal-result custody failure")
            }.ok()
            var closeFailure: Exception? = null
            try {
                try { writer.write("bytes".toByteArray()); writer.finish(); fail("Callback failure cannot become success") } catch (_: Exception) { }
                assertNotNull(actual); assertEquals("capture-op", actual!!.operationId); assertEquals(f.backend.id, actual!!.backendId)
                assertEquals(child(f, name), actual!!.location); assertTrue(Files.exists(f.disk.resolve(name)))
            } finally {
                writer.abort()
                try { writer.closeAndJoin() } catch (error: Exception) { closeFailure = error; rejectedCustody += f.backend to writer }
            }
            val bytes = Files.readAllBytes(f.disk.resolve(name))
            val names = Files.list(f.disk).use { files -> files.map { it.fileName.toString() }.toList().toSet() }
            val inspector = f.backend as OwnedIoInspection
            if (protocol == RemoteProtocol.HTTPS_WEBDAV) {
                // A known-result callback failure is sticky even after native cleanup. Never
                // turn repeated close/no-op or a still-existing file into healthy closure.
                assertNotNull(closeFailure); assertTrue(closeFailure is WebDavIoException)
                assertEquals(FailureCode.AMBIGUOUS_OUTCOME, (closeFailure as WebDavIoException).failure.code)
                val first = inspector.inspectOwnedIo().ok(); assertFalse(first.truncated)
                val held = first.entries.single()
                assertEquals(ObservedReadState.CLOSE_FAILED, held.phase); assertNotNull(held.cleanupFailure)
                assertEquals("capture-op", held.operationId); assertEquals(actual!!.location, held.attribution); assertEquals(chosenParent, held.parent)
                repeat(2) {
                    try { writer.closeAndJoin(); fail("Failed owner must remain failed") } catch (_: Exception) { }
                    val again = inspector.inspectOwnedIo().ok().entries.single()
                    assertEquals(held.owner, again.owner); assertEquals(ObservedReadState.CLOSE_FAILED, again.phase)
                }
                notes += "protocol=$protocol actual=${actual!!.location} operation=capture-op owner=${held.owner.value} phase=CLOSE_FAILED retainedActualOwner=true noHealthyCloseClaim=true"
            } else {
                assertNull(closeFailure); assertTrue(inspector.inspectOwnedIo().ok().entries.isEmpty())
                notes += "protocol=$protocol actual=${actual!!.location} operation=capture-op closeAndJoinReturned=true inspectorEmpty=true"
            }
            try { writer.write("MUST NOT REPLAY".toByteArray()); fail("Stopped writer must refuse") } catch (_: Exception) { }
            assertArrayEquals(bytes, Files.readAllBytes(f.disk.resolve(name)))
            assertEquals(names, Files.list(f.disk).use { files -> files.map { it.fileName.toString() }.toList().toSet() })
            assertTrue(Files.exists(f.disk.resolve(name)))
        } } finally { Files.write(Paths.get("/tmp/test.txt"), notes) }
    }
    @Test fun nonmutatingOpenCanBeAbandonedAndChangedRegularPathBeforeTruncateRetainsBothFiles() = runBlocking {
        for (protocol in listOf(RemoteProtocol.SFTP, RemoteProtocol.SMB3)) {
            val f = fixture(protocol); val name = "swap-${UUID.randomUUID()}"; val path = Files.writeString(f.disk.resolve(name), "original held bytes")
            val old = source(f, name); val chosen = parent(f)
            val writer = f.backend.openReplaceOwnedObserved(ObservedPathReplaceRequest(old, chosen, "swap-op", 10000, 100)) { }.ok()
            val outside = Files.writeString(f.disk.resolve("$name-outside"), "outside unchanged")
            val retained = f.disk.resolve("$name-retained")
            Files.move(path, retained); Files.createSymbolicLink(path, outside.fileName)
            try {
                // SFTP detects the known changed pathname before FSETSTAT. SMB may continue
                // on the already validated held ordinary file; it must NEVER touch outside.
                try { writer.write("new held bytes".toByteArray()); writer.finish() } catch (_: Exception) { }
                assertEquals("outside unchanged", Files.readString(outside)); assertTrue(Files.isSymbolicLink(path))
                if (protocol == RemoteProtocol.SFTP) assertEquals("original held bytes", Files.readString(retained))
            } finally { writer.abort(); writer.closeAndJoin() }
            val fresh = "abandon-${UUID.randomUUID()}"
            val unopened = f.backend.openCreateObserved(ObservedPathCreateRequest(parent(f), fresh, "abandon", f.kind, 10000, 100)) { fail("No effects permitted") }.ok()
            unopened.abort(); unopened.closeAndJoin(); assertFalse(Files.exists(f.disk.resolve(fresh)))
        }
    }

}
