// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.HttpAuth
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.WebDavSession
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.archivers.zip.Zip64Mode
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ArchiveLimitsTest {
    private val root = TestEnv.init()
    private val out = Files.createDirectory(root.resolve("out"))
    private val tar = root.resolve("input.tar")
    private val zip = root.resolve("input.zip")

    private fun rejectBeforeWriting(path: Path, reason: String) {
        ArchiveFileSystem.invalidate(path.loc())
        val browse = assertThrows(FsException::class.java) { ArchiveFileSystem.list(archiveRootOf(path.loc())) }
        assertTrue(browse.message, reason in browse.message.orEmpty())
        val spec = ExtractJob.spec(path.loc(), null, out.loc(), "new", null)
        val extract = assertThrows(FsException::class.java) { runBlocking { ExtractJob.run(spec, FakeJobContext()) } }
        assertEquals(FsError.INVALID, extract.error)
        assertTrue(extract.message, reason in extract.message.orEmpty())
        assertTrue(out.toFile().list()!!.isEmpty())
    }

    @Test fun conflictingZipEncodingsFailBeforeIndexOrExtraction() {
        ZipArchiveOutputStream(zip.toFile()).use { stream ->
            for (name in listOf("rAsumA", "résumé")) {
                stream.putArchiveEntry(ZipArchiveEntry(name))
                stream.write(42)
                stream.closeArchiveEntry()
            }
        }
        // Commons writes every central name with the encoding active at finish().
        // Set the first spelling explicitly in both headers, keeping their lengths.
        val bytes = Files.readAllBytes(zip)
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val central = data.getInt(bytes.size - 6)
        assertEquals(0x02014b50, data.getInt(central))
        for ((flag, name) in listOf(6 to 30, central + 8 to central + 46)) {
            data.putShort(flag, (data.getShort(flag).toInt() and 0x0800.inv()).toShort())
            "résumé".toByteArray(charset("IBM437")).copyInto(bytes, name)
        }
        Files.write(zip, bytes)
        rejectBeforeWriting(zip, "Ambiguous")
    }

    @Test fun ambiguousParentComponentsAreNeverMerged() {
        for ((a, b) in listOf("Docs" to "docs", "résumé" to "re\u0301sume\u0301", "ß" to "ẞ", "ẞ" to "ss")) {
            TarFixtures.write(tar) {
                it.file("prefix/$a/one", byteArrayOf(1))
                it.file("prefix/$b/two", byteArrayOf(2))
            }
            rejectBeforeWriting(tar, "Ambiguous")
        }
    }

    @Test fun fatBackslashNamesKeepMatchingWireComponents() = runBlocking {
        // java.util.zip preserves the DOS separators in both stored names.
        ZipOutputStream(Files.newOutputStream(zip)).use { stream ->
            for (name in listOf("one", "two")) {
                stream.putNextEntry(ZipEntry("docs\\$name.txt"))
                stream.write(name.toByteArray())
                stream.closeEntry()
            }
        }
        val docs = ArchiveFileSystem.list(archiveRootOf(zip.loc())).entries.single()
        assertEquals("docs", docs.name)
        assertEquals(setOf("one.txt", "two.txt"), ArchiveFileSystem.list(docs.location).entries.map { it.name }.toSet())
        ExtractJob.run(ExtractJob.spec(zip.loc(), null, out.loc(), null, null), FakeJobContext())
        assertEquals("one", Files.readString(out.resolve("docs/one.txt")))
        assertEquals("two", Files.readString(out.resolve("docs/two.txt")))
    }

    @Test fun zip32PrependedStubUsesAdjustedDirectoryAndLocalOffsets() = runBlocking {
        ZipOutputStream(Files.newOutputStream(zip)).use { stream ->
            stream.putNextEntry(ZipEntry("file"))
            stream.write("data".toByteArray())
            stream.closeEntry()
        }
        val stub = "MZ".toByteArray() + ByteArray(126)
        val bytes = stub + Files.readAllBytes(zip)
        Files.write(zip, bytes)
        val file = ArchiveFileSystem.list(archiveRootOf(zip.loc())).entries.single()
        assertEquals("data", ArchiveFileSystem.openInput(file.location).use { String(it.readBytes()) })
        ExtractJob.run(ExtractJob.spec(zip.loc(), null, out.loc(), null, null), FakeJobContext())
        assertEquals("data", Files.readString(out.resolve("file")))

        // A directory that needs zip4j cannot use the Commons-only offset correction.
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val central = stub.size + data.getInt(bytes.size - 6)
        bytes[central + 8] = (bytes[central + 8].toInt() or 1).toByte()
        Files.write(zip, bytes)
        val error = assertThrows(FsException::class.java) { ArchiveBudget().zip(zip.toFile()) }
        assertTrue(error.message, "encrypted ZIP directory" in error.message.orEmpty())
    }

    @Test fun absoluteNamesRejectedBeforeCommonsAppliesExtensions() {
        for ((kind, payload) in listOf(
            TarConstants.LF_PAX_EXTENDED_HEADER_LC to "14 path=/file\n",
            TarConstants.LF_GNUTYPE_LONGNAME to "/file\u0000",
        )) {
            TarArchiveOutputStream(Files.newOutputStream(tar)).use { stream ->
                stream.putArchiveEntry(TarArchiveEntry("extension", kind).apply { size = payload.length.toLong() })
                stream.write(payload.toByteArray())
                stream.closeArchiveEntry()
                stream.putArchiveEntry(TarArchiveEntry("file"))
                stream.closeArchiveEntry()
            }
            rejectBeforeWriting(tar, "Absolute TAR")
        }
    }

    @Test fun selectionCannotMergeAliasesFromDifferentParents() {
        TarFixtures.write(tar) {
            it.file("a/Docs/one", byteArrayOf(1))
            it.file("b/docs/two", byteArrayOf(2))
        }
        val spec = ExtractJob.spec(tar.loc(), listOf("a/Docs", "b/docs"), out.loc(), "new", null)
        val error = assertThrows(FsException::class.java) { runBlocking { ExtractJob.run(spec, FakeJobContext()) } }
        assertTrue(error.message, "Ambiguous" in error.message.orEmpty())
        assertTrue(out.toFile().list()!!.isEmpty())
    }

    @Test fun zip64CoordinatesMustDescribeOneDirectory() {
        ZipArchiveOutputStream(zip.toFile()).use { stream ->
            stream.setUseZip64(Zip64Mode.Always)
            stream.putArchiveEntry(ZipArchiveEntry("file"))
            stream.write(1)
            stream.closeArchiveEntry()
        }
        ArchiveBudget().zip(zip.toFile())
        val bytes = Files.readAllBytes(zip)
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val end = bytes.size - 22
        val zip64 = end - 20 - 56
        assertEquals(0x06064b50, data.getInt(zip64))
        // Even when the legacy record agrees, a gap cannot be explained away as a stub.
        val different = data.getLong(zip64 + 48) - 1
        data.putLong(zip64 + 48, different).putInt(end + 16, different.toInt())
        Files.write(zip, bytes)
        rejectBeforeWriting(zip, "ZIP directory")
    }

    @Test fun mobileMetadataCeilingsAreIndependentOfPayloadLimits() {
        val budget = ArchiveBudget(indexBytes = Long.MAX_VALUE)
        for (n in listOf((8L shl 20) + 1, 1L shl 32)) {
            assertThrows(FsException::class.java) { budget.header(n) }
        }
        repeat((ArchiveBudget.INDEX_BYTES shr 20).toInt()) { budget.header(1L shl 20) }
        assertThrows(FsException::class.java) { budget.metadata(1) }
    }

    @Test fun compressedInputChecksDeadlineAndCapsWorkWithinOneDecoderCall() {
        var now = 0L
        val budget = ArchiveBudget(nanoTime = { now })
        val raw = budget.compressed(ByteArray((8 shl 20) + 1).inputStream())
        assertThrows(FsException::class.java) {
            budget.decode {
                raw.skip(8L shl 20)
                raw.read()
                fail("Decoder read beyond input work limit")
            }
        }
        assertThrows(FsException::class.java) {
            budget.decode {
                now = 301_000_000_000L
                raw.read()
                fail("Decoder read after deadline")
            }
        }
    }

    @Test fun replayGetsOneScanButCannotResetDecoderTime() {
        val work = ArchiveBudget.Work()
        var time = 0L
        fun attempt() = ArchiveBudget(maxBytes = 8, work = work, nanoTime = { time })
        val first = attempt()
        first.stream(ByteArray(6).inputStream()).readBytes()
        first.decode { time += 200_000_000_000L }
        val retry = attempt()
        assertEquals(8, retry.stream(ByteArray(8).inputStream()).readBytes().size)
        assertThrows(FsException::class.java) { retry.stream(byteArrayOf(1).inputStream()).read() }
        assertThrows(FsException::class.java) { retry.decode { time += 101_000_000_000L } }
    }

    @Test fun xzPaddingBoundAppliesToProbeAndReader() {
        val path = root.resolve("padding.tar.xz")
        XZCompressorOutputStream(Files.newOutputStream(path), 0).close()
        Files.newOutputStream(path, java.nio.file.StandardOpenOption.APPEND).use { it.write(ByteArray(8 shl 20)) }
        val probe = assertThrows(FsException::class.java) { ArchiveFormat.detect(path.toFile(), "padding.tar.xz") }
        val read = assertThrows(FsException::class.java) {
            ArchiveReader.open(path.toFile(), ArchiveFormat.TAR_XZ, path.loc(), null).use { it.members(1) }
        }
        for (error in listOf(probe, read)) assertTrue(error.message, "compressed input work" in error.message.orEmpty())
    }

    @Test fun webDavStageReadRequiresTheApprovedRevision() {
        val conn = Connection("test", Protocol.WEBDAV, "Test", "storage.invalid", 443)
        val expected = "\"approved\""
        var statTag = expected
        var responseTag: String? = expected
        val gets = mutableListOf<String?>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val reply = Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1).message("OK")
            if (request.method == "PROPFIND") {
                val xml = """<multistatus xmlns="DAV:"><response><href>/file</href><propstat><prop>
                    <resourcetype/><getetag>$statTag</getetag><getcontentlength>3</getcontentlength>
                    </prop><status>HTTP/1.1 200 OK</status></propstat></response></multistatus>"""
                reply.code(207).body(xml.toResponseBody())
            } else {
                gets.add(request.header("If-Match"))
                responseTag?.let { reply.header("ETag", it) }
                reply.code(200).body("one".toResponseBody())
            }
            reply.build()
        }.build()
        WebDavSession(conn, client, "https://storage.invalid/".toHttpUrl(), HttpAuth("", "", conn.host, 443)).use { fs ->
            fun read() = fs.openInput("/file", 0, expected, 3L, null).use { String(it.readBytes()) }
            assertEquals("one", read())
            responseTag = "\"other\""
            assertThrows(FsException::class.java) { read() }
            responseTag = null
            assertThrows(FsException::class.java) { read() }
            statTag = "\"changed\""
            assertThrows(FsException::class.java) { read() }
            assertEquals(List(3) { expected }, gets)
        }
    }

    @Test fun hardLinkProofIncludesDigestAndRejectsInPlaceChangesAtConflict() = runBlocking {
        TarArchiveOutputStream(Files.newOutputStream(tar)).use { stream ->
            TarFixtures.Builder(stream).file("source", byteArrayOf(1))
            for (name in listOf("first", "second")) {
                stream.putArchiveEntry(TarArchiveEntry(name, TarConstants.LF_LINK).apply { linkName = "source" })
                stream.closeArchiveEntry()
            }
        }
        val existing = Files.writeString(out.resolve("second"), "keep")
        val ctx = FakeJobContext(onConflict = { _, _ ->
            val source = out.resolve("source")
            val time = Files.getLastModifiedTime(source)
            Files.write(source, byteArrayOf(2))
            Files.setLastModifiedTime(source, time)
            ConflictDecision(ConflictChoice.REPLACE)
        })
        ExtractJob.run(ExtractJob.spec(tar.loc(), null, out.loc(), null, null), ctx)
        val receipts = ctx.state.getJSONObject("receipts")
        assertEquals(receipts.getJSONObject("0").getString("sha256"), receipts.getJSONObject("1").getString("sha256"))
        assertTrue(ctx.results.any { it.name == "second" && it.outcome == ItemOutcome.FAILED })
        assertEquals("keep", Files.readString(existing))
    }

    @Test fun linkTargetCannotBecomeAnotherLinkEvenAcrossRestart() = runBlocking {
        TarFixtures.write(tar) {
            it.file("target", byteArrayOf(1))
            it.file("other", byteArrayOf(2))
            it.symlink("first", "target")
            it.symlink("target", "other")
        }
        val spec = ExtractJob.spec(tar.loc(), null, out.loc(), null, null)
        var snapshot: String? = null
        val job = FakeJobContext()
        ExtractJob.run(spec, object : JobContext by job {
            override fun saveState(vararg paths: List<String>) = saveState()
            override fun saveState() {
                if (state.optInt("next") == 3 && !state.has("pending")) snapshot = state.toString()
            }
        })
        assertTrue(Files.isSymbolicLink(out.resolve("first")))
        assertFalse(Files.isSymbolicLink(out.resolve("target")))
        val resumed = FakeJobContext(recovered = true, state = JSONObject(snapshot!!))
        ExtractJob.run(spec, resumed)
        assertFalse(Files.isSymbolicLink(out.resolve("target")))
        assertTrue(resumed.results.any { it.name == "target" && it.outcome == ItemOutcome.FAILED })
    }

    @Test fun hardLinkReadbacksShareOneBoundAcrossPublicationAndRecovery() = runBlocking {
        val payload = ByteArray(64 * 1024) { 42 }
        TarArchiveOutputStream(Files.newOutputStream(tar)).use { stream ->
            TarFixtures.Builder(stream).file("source", payload)
            repeat(20) { i ->
                stream.putArchiveEntry(TarArchiveEntry("link$i", TarConstants.LF_LINK).apply { linkName = "source" })
                stream.closeArchiveEntry()
            }
        }
        var reads = 0
        FileSystems.register(object : FileSystem by JavaIoFileSystem {
            override fun handles(location: Location) = location == out.loc()
            override fun openInput(location: Location, offset: Long) =
                JavaIoFileSystem.openInput(location, offset).also { reads++ }
        })
        val spec = ExtractJob.spec(tar.loc(), null, out.loc(), null, null, maxBytes = payload.size.toLong())
        val ctx = FakeJobContext()
        ExtractJob.run(spec, ctx)
        assertEquals(4, reads)
        assertTrue(Files.isSameFile(out.resolve("source"), out.resolve("link0")))
        assertEquals(setOf("source", "link0"), out.toFile().list()!!.toSet())
        assertTrue(ctx.results.any { it.name == "link1" && it.outcome == ItemOutcome.FAILED })
        var journal = ctx.state
        repeat(2) {
            val resumed = FakeJobContext(recovered = true, state = JSONObject(journal.toString()))
            ExtractJob.run(spec, resumed)
            journal = resumed.state
        }
        assertEquals(8, reads)
        val exhausted = FakeJobContext(recovered = true, state = JSONObject(journal.toString()))
        val failure = runCatching { ExtractJob.run(spec, exhausted) }.exceptionOrNull()
        assertEquals(FsError.INVALID, (failure as FsException).error)
        assertEquals(8, reads)
    }

    @Test fun aTarWithAVeryDeepPathOrLinkTargetIsRefused() {
        val deep = "a/".repeat(65) + "b"
        for (build in listOf<(TarFixtures.Builder) -> Unit>({ it.file(deep, byteArrayOf(1)) }, { it.symlink("link", deep) })) {
            val path = TestEnv.init().resolve("deep.tar").also { TarFixtures.write(it, build) }
            val failure = runCatching { ArchiveFileSystem.list(archiveRootOf(path.loc())) }.exceptionOrNull()
            assertTrue("$failure", "path length or depth" in failure?.message.orEmpty())
        }
    }

    @Test fun aSpecialFileInAnArchiveHasNoContent() {
        val path = TestEnv.init().resolve("pipe.tar").also { tar -> TarFixtures.write(tar) { it.fifo("pipe"); it.symlink("link", "pipe") } }
        for (name in listOf("pipe", "link")) {
            val failure = runCatching { ArchiveFileSystem.openInput(Location.Archive(path.loc(), name)).close() }.exceptionOrNull()
            assertEquals("pipe is a special file and has no content", failure?.message)
        }
    }

    @Test fun anArchiveThatChangesWhileAMemberIsReadIsNoticedAtTheEnd() {
        val path = TestEnv.init().resolve("file.tar").also { tar -> TarFixtures.write(tar) { it.file("file", "text".toByteArray()) } }
        val input = ArchiveFileSystem.openInput(Location.Archive(path.loc(), "file"))
        assertEquals("text", input.readBytes().decodeToString())
        Files.write(path, byteArrayOf(0), java.nio.file.StandardOpenOption.APPEND)
        val failure = runCatching { input.close() }.exceptionOrNull()
        assertEquals("$failure", FsError.INVALID, (failure as? FsException)?.error)
    }
}
