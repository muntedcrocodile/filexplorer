package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import java.nio.file.*
import java.nio.file.attribute.PosixFilePermissions
import org.apache.commons.compress.archivers.tar.*
import org.apache.commons.compress.archivers.zip.*

class ArchiveWorkspaceTest {
    private lateinit var root: Path
    private lateinit var cache: Path
    private val delegate = DiskWorkspace()
    @Before fun setup() {
        root = Files.createTempDirectory("archive-workspace")
        cache = Files.createDirectory(root.resolve("cache"), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
    }
    @After fun cleanup() { Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    private suspend fun source(name: String, bytes: ByteArray) = delegate.source(Files.write(root.resolve(name), bytes))
    private suspend fun archive(format: ArchiveFormat, names: List<String> = listOf("dir/.hidden café %2F 雪.txt")): SourceObject {
        val input = source("input", "actual member bytes".toByteArray())
        ArchiveCreator(delegate, cache).create(names.map { CreationSource(it, input) }, format, "output.bin", ArchiveConsent.EXPLICIT_STAGING).use { output ->
            return delegate.source(Files.copy(Paths.get((output.source().location as Location.Local).navigationPath.value), root.resolve("source-${format.name}"), StandardCopyOption.REPLACE_EXISTING))
        }
    }
    private suspend fun listing(w: FileWorkspace, location: Location): List<DirectoryEntry> {
        val entries = mutableListOf<DirectoryEntry>()
        assertTrue(w.list(location) { if (it is ListingEvent.Entries) entries.addAll(it.entries) } is Outcome.Success)
        return entries
    }
    private fun <T> success(result: Outcome<T>): T = (result as Outcome.Success).value
    private fun failed(result: Outcome<*>) = (result as Outcome.Failed).failure.code
    private suspend fun bytes(reader: ContentReader): ByteArray = reader.useContent({actual->withContext(NonCancellable+Dispatchers.IO){actual.closeContent()}}) {
        val out = java.io.ByteArrayOutputStream(); val buffer = ByteArray(100000)
        while (true) { val n = it.read(buffer); if (n < 0) break; assertTrue(n in 1..65536); out.write(buffer, 0, n) }
        out.toByteArray()
    }
    private fun paths() = Files.list(cache).use { it.toList().toSet() }

    @Test fun realFormatsBrowseAndReadThroughFileWorkspaceWithoutAdditionalContainerDownloads() = runBlocking<Unit> {
        for (format in listOf(ArchiveFormat.ZIP, ArchiveFormat.TAR, ArchiveFormat.TAR_GZ, ArchiveFormat.TAR_XZ, ArchiveFormat.SEVEN_Z)) {
            val source = if (format == ArchiveFormat.SEVEN_Z) source("fixture.7z", javaClass.getResourceAsStream("/sevenz/plain-aes.7z")!!.readBytes()) else archive(format)
            ArchiveService(delegate, cache).open(source.location, source.expected, format, ArchiveConsent.EXPLICIT_STAGING, if (format == ArchiveFormat.SEVEN_Z) "FixtureOnly".toCharArray() else null).use { session ->
                val reads = delegate.reads
                val w: FileWorkspace = session.workspace()
                val root = (w as ArchiveWorkspace).root
                assertEquals(Location.Archive(source.location, ""), root)
                val top = listing(w, root).single()
                val file = if (format == ArchiveFormat.SEVEN_Z) top else listing(w, top.location).single()
                assertEquals(reads, delegate.reads) // facade metadata/hierarchy causes no content acquisition
                assertNull(file.evidence.objectToken); assertNull(file.evidence.revisionToken)
                val content = bytes(success(w.openRead(file.location, file.evidence, 0)))
                assertEquals(if (format == ArchiveFormat.SEVEN_Z) "archive fixture: café 雪\n" else "actual member bytes", String(content))
                assertEquals(CapabilitySupport.Supported, success(w.capabilities(file.location))[Capability.READ])
                assertTrue(success(w.capabilities(file.location))[Capability.WRITE] is CapabilitySupport.Unavailable)
            }
        }
        assertTrue(paths().isEmpty())
    }
    @Test fun hierarchyPreservesExactStoredDirectoryIdentityAndLabelsImplicitMetadata() = runBlocking<Unit> {
        val file = root.resolve("explicit.zip")
        ZipArchiveOutputStream(file.toFile()).use { z ->
            for ((name, mode) in listOf("explicit" to 0x41ed, "explicit/%2F.txt" to 0x81a4, "implied/子/.hidden" to 0x81a4)) {
                val entry = ZipArchiveEntry(name).apply { unixMode = mode }
                z.putArchiveEntry(entry); if (mode != 0x41ed) z.write(byteArrayOf(7)); z.closeArchiveEntry()
            }
        }
        val source = delegate.source(file)
        ArchiveService(delegate, cache).open(source.location, source.expected, ArchiveFormat.ZIP, ArchiveConsent.EXPLICIT_STAGING).use { session ->
            val w = session.workspace(); val rows = listing(w, w.root).associateBy { it.rawName }
            val explicit = rows.getValue("explicit"); val implied = rows.getValue("implied")
            assertEquals(Location.Archive(source.location, "explicit"), explicit.location)
            assertTrue(explicit.metadata.type is Metadata.Reported)
            assertEquals(Location.Archive(source.location, "implied/"), implied.location)
            assertTrue(implied.metadata.type is Metadata.Synthetic); assertTrue(implied.metadata.sizeBytes is Metadata.Unknown)
            assertTrue(success(w.inspect(w.root)).metadata.type is Metadata.Synthetic)
            assertEquals(FailureCode.NOT_FOUND, failed(w.inspect(Location.Archive(source.location, "explicit/"))))
            assertEquals(FailureCode.NOT_FOUND, failed(w.inspect(Location.Archive(source.location, "implied"))))
            val literal = listing(w, explicit.location).single()
            assertEquals("%2F.txt", literal.rawName)
            assertEquals(FailureCode.NOT_FOUND, failed(w.inspect(Location.Archive(source.location, "explicit//.txt"))))
            assertEquals(ParentNavigation.Available(explicit.location), success(w.parent(literal.location)))
            assertEquals(ParentNavigation.Available(w.root), success(w.parent(explicit.location)))
            assertEquals(BoundaryKind.ARCHIVE_ROOT, (success(w.parent(w.root)) as ParentNavigation.Boundary).kind)
            assertTrue(listing(w, w.root).none { it.rawName == "." || it.rawName == ".." })
        }
    }
    @Test fun noAutomaticNestedOpensAndUnsupportedSpecialMembersNeverGrantRead() = runBlocking<Unit> {
        val file = root.resolve("special.tar")
        TarArchiveOutputStream(Files.newOutputStream(file)).use { tar ->
            for ((name, flag) in listOf("link" to TarConstants.LF_SYMLINK, "fifo" to TarConstants.LF_FIFO)) {
                tar.putArchiveEntry(TarArchiveEntry(name, flag).apply { linkName = "../../outside" }); tar.closeArchiveEntry()
            }
        }
        val source = delegate.source(file)
        ArchiveService(delegate, cache).open(source.location, source.expected, ArchiveFormat.TAR, ArchiveConsent.EXPLICIT_STAGING).use { session ->
            val w = session.workspace(); val baseline = paths(); val reads = delegate.reads
            for (entry in listing(w, w.root)) {
                assertTrue(entry.metadata.type is Metadata.Unknown)
                assertTrue(success(w.capabilities(entry.location))[Capability.READ] is CapabilitySupport.Unavailable)
                assertEquals(FailureCode.UNSUPPORTED, failed(w.openRead(entry.location, entry.evidence)))
            }
            val nested = Location.Archive(Location.Archive(source.location, "link"), "")
            assertEquals(FailureCode.UNSUPPORTED, failed(w.list(nested) { fail("Nested listing emitted") }))
            assertEquals(baseline, paths()); assertEquals(reads, delegate.reads)
            assertEquals(FailureCode.UNSUPPORTED, failed(w.submit(OperationRequest.Create(w.root, "new", CreationKind.EMPTY_FILE))))
            assertEquals(FailureCode.UNSUPPORTED, failed(w.submit(OperationRequest.Checksum(listOf(SourceObject(w.root, ObjectEvidence(null, null))), ChecksumAlgorithm.SHA256))))
        }
    }
    @Test fun boundedOffsetReaderRetainsOutputAfterSessionCloseAndNeverAcceptsFabricatedTokens() = runBlocking<Unit> {
        val source = archive(ArchiveFormat.ZIP, listOf("file"))
        val session = ArchiveService(delegate, cache).open(source.location, source.expected, ArchiveFormat.ZIP, ArchiveConsent.EXPLICIT_STAGING)
        val w = session.workspace(); val entry = listing(w, w.root).single(); val baseline = paths()
        assertEquals(FailureCode.UNSUPPORTED, failed(w.openRead(entry.location, entry.evidence.copy(objectToken = "invented"))))
        assertEquals(FailureCode.UNSUPPORTED, failed(w.openRead(entry.location, entry.evidence.copy(revisionToken = "invented"))))
        assertEquals(FailureCode.CHANGED, failed(w.openRead(entry.location, entry.evidence.copy(sizeBytes = Metadata.Reported(999)))))
        for (offset in listOf(-1L, Long.MAX_VALUE)) assertEquals(FailureCode.INVALID_INPUT, failed(w.openRead(entry.location, null, offset)))
        assertEquals(baseline, paths())
        success(w.openRead(entry.location, entry.evidence, entry.metadata.sizeBytes.valueOrNull()!!)).useContent({it.closeContent()}) { assertEquals(-1, it.read(ByteArray(1))) }
        val reader = success(w.openRead(entry.location, entry.evidence, 7))
        val offsetBytes=ByteArray(12);assertEquals(12,reader.read(offsetBytes));assertEquals("member bytes",String(offsetBytes))
        try{session.close();fail("Active actual reader must block snapshot disposal")}catch(e:ArchiveException){assertEquals(ArchiveCode.UNSUPPORTED,e.code)}
        reader.closeContent();session.close();assertTrue(paths().isEmpty())
        assertEquals(FailureCode.DISCONNECTED, failed(w.inspect(entry.location)))
        assertEquals(FailureCode.DISCONNECTED, failed(w.openRead(entry.location, null)))
    }
    @Test fun listingBackpressureCancellationAndMidListingCloseCannotReportComplete() = runBlocking<Unit> {
        val source = archive(ArchiveFormat.TAR, (0..129).map { "file$it" })
        ArchiveService(delegate, cache).open(source.location, source.expected, ArchiveFormat.TAR, ArchiveConsent.EXPLICIT_STAGING).use { session ->
            val w = session.workspace(); val entered = CompletableDeferred<Unit>(); var batches = 0
            val job = launch { w.list(w.root) { if (it is ListingEvent.Entries) { batches++; entered.complete(Unit); awaitCancellation() } } }
            entered.await(); job.cancelAndJoin(); assertEquals(1, batches)
            var entries = 0; var incomplete = false
            val result = w.list(w.root) { when (it) {
                is ListingEvent.Entries -> { entries += it.entries.size; session.close() }
                is ListingEvent.Incomplete -> incomplete = true
                else -> Unit
            } }
            assertEquals(64, entries); assertTrue(incomplete); assertEquals(FailureCode.DISCONNECTED, failed(result))
        }
    }
    @Test fun cancelledReaderReturnClosesActualReaderAndOutput() = runBlocking<Unit> {
        val source = archive(ArchiveFormat.ZIP, listOf("file"))
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); var closes = 0
        val blocked = object : FileWorkspace by delegate {
            override suspend fun openRead(location: Location, expected: ObjectEvidence?, offsetBytes: Long): Outcome<ContentReader> {
                val actual = success(delegate.openRead(location, expected, offsetBytes))
                if (location !is Location.Local || !location.navigationPath.value.endsWith("/file")) return Outcome.Success(actual)
                return Outcome.Success(object : ContentReader,AsyncContentClose {
                    private var closed=false
                    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int { entered.complete(Unit); release.await(); return actual.read(buffer, offset, length) }
                    override fun abort(){(actual as AsyncContentClose).abort()}
                    override suspend fun closeAndJoin():Outcome<Unit>{
                        if(!closed){closes++;val result=(actual as AsyncContentClose).closeAndJoin();if(result is Outcome.Failed)return result;closed=true}
                        return Outcome.Success(Unit)
                    }
                    override fun close(){actual.close()}
                })
            }
        }
        ArchiveService(blocked, cache).open(source.location, source.expected, ArchiveFormat.ZIP, ArchiveConsent.EXPLICIT_STAGING).use { session ->
            val w = session.workspace(); val entry = listing(w, w.root).single(); val baseline = paths()
            val dispatcher = DeliveryDispatcher(); var delivered = false
            val job = launch(dispatcher) { success(w.openRead(entry.location, entry.evidence, 1)).useContent({it.closeContent()}) { delivered = true } }
            dispatcher.untilEntered(entered); release.complete(Unit)
            val delivery = dispatcher.next(); assertEquals(baseline.size + 1, paths().size)
            job.cancel(); delivery.run(); dispatcher.finish(job)
            assertFalse(delivered); assertEquals(1, closes); assertEquals(baseline, paths())
            success(w.openRead(entry.location, entry.evidence)).closeContent(); assertEquals(2, closes)
        }
    }
    @Test fun explicitNestedFacadeRetainsContainerChainAndArchiveRootBoundary() = runBlocking<Unit> {
        val inner = archive(ArchiveFormat.ZIP, listOf("dir/file"))
        ArchiveCreator(delegate, cache).create(listOf(CreationSource("inner.zip", inner)), ArchiveFormat.TAR, "outer.tar", ArchiveConsent.EXPLICIT_STAGING).use { output ->
            val outer = output.source()
            ArchiveService(delegate, cache).open(outer.location, outer.expected, ArchiveFormat.TAR, ArchiveConsent.EXPLICIT_STAGING).use { session ->
                val w = session.workspace(); val member = listing(w, w.root).single()
                assertEquals(FailureCode.UNSUPPORTED, failed(w.list(Location.Archive(member.location, "")) { fail("Implicit nested open") }))
                val handles = mutableListOf<ArchiveMember>(); session.list { handles.add(it) }
                session.openNested(handles.single(), ArchiveFormat.ZIP, ArchiveConsent.EXPLICIT_STAGING).use { child ->
                    val nested = child.workspace()
                    assertEquals(Location.Archive(member.location, ""), nested.root)
                    assertEquals(BoundaryKind.ARCHIVE_ROOT, (success(nested.parent(nested.root)) as ParentNavigation.Boundary).kind)
                    val directory = listing(nested, nested.root).single(); val file = listing(nested, directory.location).single()
                    assertEquals(Location.Archive(member.location, "dir/file"), file.location)
                    assertEquals(ParentNavigation.Available(directory.location), success(nested.parent(file.location)))
                    assertEquals("actual member bytes", String(bytes(success(nested.openRead(file.location, file.evidence)))))
                }
            }
        }
    }
    @Test fun implicitDirectoryCaseAndUnicodeCollisionsAreRefusedWithoutAliasing() = runBlocking<Unit> {
        for (names in listOf(listOf("dir/one", "DIR/two"), listOf("café/one", "cafe\u0301/two"))) {
            val source = root.resolve("prefix-collision.zip")
            ZipArchiveOutputStream(source.toFile()).use { zip -> for (name in names) {
                zip.putArchiveEntry(ZipArchiveEntry(name)); zip.write(byteArrayOf(1)); zip.closeArchiveEntry()
            } }
            val input = delegate.source(source)
            ArchiveService(delegate, cache).open(input.location, input.expected, ArchiveFormat.ZIP, ArchiveConsent.EXPLICIT_STAGING).use { session ->
                try { session.workspace(); fail("Implicit directory alias accepted") } catch (e: ArchiveException) { assertEquals(ArchiveCode.UNSAFE, e.code) }
            }
        }
    }
    @Test fun hierarchyHasItsOwnBoundAndAnOpenedSnapshotDoesNotReacquireChangedContainer() = runBlocking<Unit> {
        val source = archive(ArchiveFormat.ZIP)
        ArchiveService(delegate, cache, ArchiveLimits(entries = 1)).open(source.location, source.expected, ArchiveFormat.ZIP, ArchiveConsent.EXPLICIT_STAGING).use { session ->
            val baseline = paths()
            try { session.workspace(); fail("Implicit hierarchy node limit ignored") } catch (e: ArchiveException) { assertEquals(ArchiveCode.LIMIT, e.code) }
            assertEquals(baseline, paths())
        }
        ArchiveService(delegate, cache).open(source.location, source.expected, ArchiveFormat.ZIP, ArchiveConsent.EXPLICIT_STAGING).use { session ->
            val w = session.workspace(); val dir = listing(w, w.root).single(); val file = listing(w, dir.location).single()
            Files.write(Paths.get((source.location as Location.Local).navigationPath.value), byteArrayOf(0))
            assertEquals("actual member bytes", String(bytes(success(w.openRead(file.location, file.evidence)))))
            assertEquals(source.expected, session.acquisitionChain.single().expected)
        }
    }
}
