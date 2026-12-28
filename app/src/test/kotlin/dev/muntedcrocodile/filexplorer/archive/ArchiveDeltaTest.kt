// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.PublicationVerifier
import dev.muntedcrocodile.filexplorer.fs.SiblingPublisher
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.remote.RemoteStat
import dev.muntedcrocodile.filexplorer.remote.requireStage
import dev.muntedcrocodile.filexplorer.remote.RemoteFileSystem
import dev.muntedcrocodile.filexplorer.remote.requireSmbStage
import com.hierynomus.msdtyp.FileTime
import com.hierynomus.msfscc.fileinformation.FileAccessInformation
import com.hierynomus.msfscc.fileinformation.FileAlignmentInformation
import com.hierynomus.msfscc.fileinformation.FileAllInformation
import com.hierynomus.msfscc.fileinformation.FileBasicInformation
import com.hierynomus.msfscc.fileinformation.FileEaInformation
import com.hierynomus.msfscc.fileinformation.FileInternalInformation
import com.hierynomus.msfscc.fileinformation.FileModeInformation
import com.hierynomus.msfscc.fileinformation.FilePositionInformation
import com.hierynomus.msfscc.fileinformation.FileStandardInformation
import java.io.FilterOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ArchiveDeltaTest {
    private val root = TestEnv.init()
    private val out = Files.createDirectory(root.resolve("out"))
    private val archive = root.resolve("test.zip")

    private fun zip(descriptor: Boolean = true) {
        val data = "substitute".toByteArray()
        ZipOutputStream(Files.newOutputStream(archive)).use { zip ->
            zip.setLevel(Deflater.NO_COMPRESSION) // Stored DEFLATE block, so a bit flip still decodes.
            zip.putNextEntry(ZipEntry("file").apply {
                method = ZipEntry.DEFLATED
                if (!descriptor) {
                    size = data.size.toLong()
                    compressedSize = size + 5
                    crc = CRC32().apply { update(data) }.value
                }
            })
            zip.write(data)
            zip.closeEntry()
        }
    }

    @Test fun corruptedDeflateWithAndWithoutDescriptorKeepsOriginal() = runBlocking {
        val target = Files.writeString(out.resolve("file"), "original")
        for (descriptor in listOf(false, true)) {
            zip(descriptor)
            val bytes = Files.readAllBytes(archive)
            assertEquals(descriptor, bytes[6].toInt() and 8 != 0)
            val payload = String(bytes, Charsets.ISO_8859_1).indexOf("substitute")
            assertTrue(payload > 0)
            bytes[payload] = 0
            Files.write(archive, bytes)
            val job = FakeJobContext()
            ExtractJob.run(ExtractJob.spec(archive.loc(), null, out.loc(), null, null), job)
            assertTrue(job.results.any { it.outcome == ItemOutcome.FAILED && it.message.orEmpty().contains("CRC") })
            assertEquals("original", Files.readString(target))
            assertEquals(listOf("file"), out.toFile().list()!!.toList())
        }
    }

    private suspend fun encrypted() {
        val file = Files.writeString(root.resolve("file"), "value")
        CreateJob.run(CreateJob.spec(listOf(file.loc()), root.loc(), "test.zip", ArchiveFormat.ZIP,
            ArchivePasswords.remember("pw".toCharArray())), FakeJobContext())
    }

    @Test fun recoveredLastEncryptedMoveFinishesWithoutPromptAndStillChecksProof() = runBlocking {
        encrypted()
        val spec = ExtractJob.spec(archive.loc(), null, out.loc(), null, ArchivePasswords.remember("pw".toCharArray()))
        var snapshot: String? = null
        val job = FakeJobContext()
        ExtractJob.run(spec, object : JobContext by job {
            override fun saveState(vararg paths: List<String>) = saveState()
            override fun saveState() {
                if (state.optJSONObject("pending")?.has("published") == true) snapshot = state.toString()
            }
        })
        val resumed = FakeJobContext(recovered = true, state = JSONObject(snapshot!!))
        withTimeout(5000) { ExtractJob.run(spec, resumed) }
        assertTrue(ArchivePasswords.prompts.value.isEmpty())
        assertEquals(1, resumed.state.getInt("next"))
        assertFalse(resumed.state.has("pending"))
        assertEquals(ItemOutcome.DONE, resumed.results.single().outcome)
        Files.writeString(out.resolve("file"), "different")
        val failed = runCatching { withTimeout(5000) { ExtractJob.run(spec, resumed) } }.exceptionOrNull()
        assertEquals(FsError.EXISTS, (failed as FsException).error)
    }

    @Test fun partialPasswordRetryRestoresBytesAndEntryCount() = runBlocking {
        encrypted()
        var first = true
        FileSystems.register(object : FileSystem by JavaIoFileSystem {
            override fun handles(location: Location) = location == out.loc()
            override fun openOutput(location: Location) = object : FilterOutputStream(JavaIoFileSystem.openOutput(location)) {
                override fun close() {
                    super.close()
                    if (first) {
                        first = false
                        throw ArchiveErrors.needPassword(archive.loc(), true)
                    }
                }
            }
        })
        val ctx = FakeJobContext(recovered = true)
        val spec = ExtractJob.spec(archive.loc(), null, out.loc(), null, ArchivePasswords.remember("pw".toCharArray()),
            maxBytes = 5, maxEntries = 1)
        val job = async { ExtractJob.run(spec, ctx) }
        val prompt = withTimeout(5000) { ArchivePasswords.prompts.first { it.isNotEmpty() }.single() }
        assertTrue(prompt.wrong)
        assertFalse(ctx.state.has("pending"))
        prompt.submit("pw".toCharArray())
        withTimeout(5000) { job.await() }
        assertEquals(1, ctx.state.getInt("entries"))
        assertEquals(5L, ctx.state.getLong("bytes"))
        assertEquals("value", Files.readString(out.resolve("file")))
    }

    @Test fun handleMustStillMatchCreatedEmptyStage() {
        val sftp = RemoteStat("/stage", "stage", EntryType.FILE, 0, 2000, mode = 420, uid = 1, gid = 2)
        sftp.copy(accessed = 5000).requireStage(sftp)
        for (change in listOf(sftp.copy(modified = 3000), sftp.copy(uid = 3), sftp.copy(size = 1),
            sftp.copy(type = EntryType.SYMLINK))) {
            assertThrows(FsException::class.java) { change.requireStage(sftp) }
        }
        val smb = RemoteStat("/stage", "stage", EntryType.FILE, 0, 2000, changed = 3000, links = 1,
            inode = 7, smbWriteTime = 20_000_001, smbChangeTime = 30_000_001)
        smb.requireStage(smb)
        assertThrows(FsException::class.java) { smb.copy(changed = 4000).requireStage(smb) }
        assertThrows(FsException::class.java) { smb.copy(links = 2).requireStage(smb) }
        // Sub-millisecond FILETIME changes and a different file index are distinct stages.
        assertThrows(FsException::class.java) { smb.copy(smbWriteTime = 20_000_002).requireStage(smb) }
        assertThrows(FsException::class.java) { smb.copy(inode = 8).requireStage(smb) }
    }

    @Test fun remoteStageIdentityCarriesSmbIndexAndFiletimes() {
        val entry = Entry(Location.Remote("smb", "/stage"), "stage", EntryType.FILE, size = 0, modified = 2000,
            changed = 3000, links = 1, inode = 7, smbWriteTime = 20_000_001, smbChangeTime = 30_000_001)
        val observed = RemoteStat("/stage", "stage", EntryType.FILE, 0, 2000, changed = 3000, links = 1,
            inode = 7, smbWriteTime = 20_000_001, smbChangeTime = 30_000_001)
        observed.requireStage(RemoteFileSystem.stageIdentity("/stage", entry))
    }

    /** The SMB handle-side check: the stage recorded from stat must match what the opened handle reports,
     * and a different file index or a FILETIME change within the same millisecond must still be refused. */
    @Test fun smbHandleMatchesStageIdentityAndRefusesIndexOrFiletimeChange() {
        val write = FileTime.ofEpochMillis(2000)
        val change = FileTime.ofEpochMillis(3000)
        val entry = Entry(Location.Remote("smb", "/stage"), "stage", EntryType.FILE, size = 0, modified = 2000,
            changed = 3000, links = 1, inode = 7, smbWriteTime = write.windowsTimeStamp,
            smbChangeTime = change.windowsTimeStamp)
        val stage = RemoteFileSystem.stageIdentity("/stage", entry)
        requireSmbStage("/stage", smbInfo(7, write, change), stage)
        val nudged = { t: FileTime -> FileTime(t.windowsTimeStamp + 1) }
        for (moved in listOf(smbInfo(8, write, change), smbInfo(7, nudged(write), change),
                smbInfo(7, write, nudged(change)))) {
            assertThrows(FsException::class.java) { requireSmbStage("/stage", moved, stage) }
        }
    }

    private fun smbInfo(index: Long, write: FileTime, change: FileTime): FileAllInformation {
        fun <T> make(type: Class<T>, vararg args: Pair<Class<*>, Any?>): T =
            type.getDeclaredConstructor(*args.map { it.first }.toTypedArray()).apply { isAccessible = true }
                .newInstance(*args.map { it.second }.toTypedArray())
        val basic = FileBasicInformation(write, write, write, change, 0x80L)
        val standard = make(FileStandardInformation::class.java, Long::class.java to 0L, Long::class.java to 0L,
            Long::class.java to 1L, Boolean::class.java to false, Boolean::class.java to false)
        val internal = make(FileInternalInformation::class.java, Long::class.java to index)
        return make(FileAllInformation::class.java, FileBasicInformation::class.java to basic,
            FileStandardInformation::class.java to standard, FileInternalInformation::class.java to internal,
            FileEaInformation::class.java to null, FileAccessInformation::class.java to null,
            FilePositionInformation::class.java to null, FileModeInformation::class.java to null,
            FileAlignmentInformation::class.java to null, String::class.java to "stage")
    }

    @Test fun recoveredMixedZipNeedsOnlyRemainingPlainMember() = runBlocking {
        val pw = "pw".toCharArray()
        net.lingala.zip4j.io.outputstream.ZipOutputStream(Files.newOutputStream(archive), pw).use { zip ->
            for (name in listOf("secret", "plain")) {
                zip.putNextEntry(net.lingala.zip4j.model.ZipParameters().apply {
                    fileNameInZip = name
                    isEncryptFiles = name == "secret"
                    if (isEncryptFiles) encryptionMethod = net.lingala.zip4j.model.enums.EncryptionMethod.AES
                })
                zip.write(name.toByteArray())
                zip.closeEntry()
            }
        }
        val spec = ExtractJob.spec(archive.loc(), null, out.loc(), null, ArchivePasswords.remember(pw))
        var snapshot: String? = null
        ExtractJob.run(spec, object : JobContext by FakeJobContext() {
            override fun saveState(vararg paths: List<String>) = saveState()
            override fun saveState() {
                if (state.optInt("next") == 1 && !state.has("pending")) snapshot = state.toString()
            }
        })
        Files.delete(out.resolve("plain"))
        val job = FakeJobContext(recovered = true, state = JSONObject(snapshot!!))
        withTimeout(5000) { ExtractJob.run(spec, job) }
        assertEquals("plain", Files.readString(out.resolve("plain")))
        assertEquals("secret", Files.readString(out.resolve("secret")))
        assertTrue(job.conflicts.isEmpty())
    }

    @Test fun probeTimeChargedButSourceRevalidationExcluded() {
        zip()
        var nanos = 0L
        val slowProbe = ArchiveBudget(nanoTime = { nanos.also { nanos += 301_000_000_000L } })
        val error = assertThrows(FsException::class.java) {
            ArchiveFileSystem.open(archive.loc(), null, slowProbe).close()
        }
        assertTrue(error.message.orEmpty().contains("decoder time"))
        val seven = root.resolve("probe.7z")
        SevenZOutputFile(seven.toFile()).use {
            it.putArchiveEntry(SevenZArchiveEntry().apply { name = "file" })
            it.write(1)
            it.closeArchiveEntry()
        }
        var checks = 0
        val local = ArchiveBudget(nanoTime = { nanos }).apply {
            beforeOpen = { checks++; nanos += 301_000_000_000L }
        }
        ArchiveReader.open(seven.toFile(), ArchiveFormat.SEVEN_Z, seven.loc(), null, local).use {
            assertEquals(1, it.members(10).members.size)
        }
        assertTrue(checks >= 2)
    }

    @Test fun failedConditionalStageDeletionReportsArtifactWithoutPrompt() = runBlocking {
        val dir = Location.Remote(UUID.randomUUID().toString(), "/")
        val stage = ".fxpart-" + UUID.randomUUID()
        val file = Files.writeString(out.resolve(stage), "partial")
        FileSystems.register(object : FileSystem by JavaIoFileSystem {
            override fun handles(location: Location) = location == dir
            override fun parent(location: Location): Location? = null
            override fun child(dir: Location, name: String): Location = (dir as Location.Remote).copy(path = "/" + name)
            override fun stat(location: Location) = JavaIoFileSystem.stat((if (location == dir) out else file).loc())
                .copy(location = location, name = location.name, inode = null, device = null)
            override fun delete(location: Location) = throw FsException(FsError.UNSUPPORTED, "WebDAV deletion requires a strong ETag")
        })
        val job = FakeJobContext(recovered = true)
        ArchiveDestination(dir, job)
        job.state.put("pending", JSONObject().put("parent", "").put("temp", stage).put("name", "file")
            .put("directory", dir.toJson()))
        val error = runCatching {
            ExtractJob.run(ExtractJob.spec(archive.loc(), null, dir, null, "expired"), job)
        }.exceptionOrNull()
        assertEquals(FsError.UNSUPPORTED, (error as FsException).error)
        assertTrue(job.results.any { it.name == stage && it.message.orEmpty().contains("ETag") })
        assertEquals("partial", Files.readString(file))
        assertTrue(job.state.has("pending"))
    }

    @Test fun noReplaceRechecksBytesBeforeCommitting() = runBlocking {
        zip()
        FileSystems.register(object : FileSystem by JavaIoFileSystem {
            override fun handles(location: Location) = location == out.loc()
            override fun publishNoReplace(staged: Location, newName: String): Location {
                val target = JavaIoFileSystem.publishNoReplace(staged, newName)
                val file = out.resolve(newName)
                val stamp = Files.getLastModifiedTime(file)
                Files.writeString(file, "corruption")
                Files.setLastModifiedTime(file, stamp)
                return target
            }
        })
        val ctx = FakeJobContext()
        val failure = runCatching { ExtractJob.run(ExtractJob.spec(archive.loc(), null, out.loc(), null, null), ctx) }
            .exceptionOrNull()
        assertTrue(failure.toString(), failure?.message.orEmpty().contains("Published bytes"))
        assertFalse(ctx.state.getJSONObject("pending").has("published"))
        assertTrue(ctx.results.none { it.outcome == ItemOutcome.DONE })
    }

    @Test fun replacementUsesPublishingReaderAndCheckpointsBeforeDeletingBackup() = runBlocking {
        zip()
        for (corrupt in listOf(false, true)) {
            val dir = Files.createDirectory(root.resolve("replace-" + corrupt))
            val target = Files.writeString(dir.resolve("file"), "original")
            val ctx = FakeJobContext()
            val events = ArrayList<String>()
            FileSystems.register(object : FileSystem by JavaIoFileSystem {
                override fun handles(location: Location) = location == dir.loc()
                override fun openInput(location: Location, offset: Long) = error("Reopened outside the publisher")
                override fun replaceRecoverably(
                    staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
                    verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?,
        beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
                ): Location {
                    assertEquals(stat(staged), expectedStage)
                    val publisher = SiblingPublisher(capabilities(staged), ::stat,
                        move = { e, name -> rename(e.location, name) },
                        open = {
                            assertEquals(target.loc(), it)
                            assertTrue(Files.exists(dir.resolve(backupName)))
                            events.add("read")
                            if (corrupt) "corruption".byteInputStream() else Files.newInputStream(target)
                        },
                        remove = {
                            val proof = ctx.state.getJSONObject("pending").getJSONObject("published")
                            assertTrue(proof.has("sha256"))
                            assertEquals(target.loc(), proof.location())
                            events.add("delete")
                            delete(it.location)
                        })
                    return publisher.replace(staged, expected, backupName, expectedStage,
                        verifyOriginal, verifyPublished, beforeRollback, onCommitted)
                }
            })
            val result = runCatching { ExtractJob.run(ExtractJob.spec(archive.loc(), null, dir.loc(), null, null), ctx) }
            if (corrupt) {
                assertEquals(FsError.IO, (result.exceptionOrNull() as FsException).error)
                val intent = ctx.state.getJSONObject("pending")
                assertFalse(intent.has("published"))
                assertEquals("original", Files.readString(dir.resolve(intent.getString("backup"))))
                assertEquals(listOf("read"), events)
            } else {
                result.getOrThrow()
                assertEquals("substitute", Files.readString(target))
                assertEquals(listOf("read", "delete"), events)
            }
        }
    }

    @Test fun sparsePaxRejectedBeforeReadingMap() {
        val tar = root.resolve("sparse.tar")
        val fields = listOf("GNU.sparse.major=1", "GNU.sparse.minor=0", "GNU.sparse.realsize=5000")
            .joinToString("") { (it.length + 4).toString() + " " + it + "\n" }.toByteArray()
        TarArchiveOutputStream(Files.newOutputStream(tar)).use {
            it.putArchiveEntry(TarArchiveEntry("PaxHeaders/file", TarConstants.LF_PAX_EXTENDED_HEADER_LC)
                .apply { size = fields.size.toLong() })
            it.write(fields)
            it.closeArchiveEntry()
            it.putArchiveEntry(TarArchiveEntry("file"))
            it.closeArchiveEntry()
        }
        val failure = assertThrows(FsException::class.java) { ArchiveFileSystem.info(tar.loc()) }
        assertEquals(FsError.UNSUPPORTED, failure.error)
        assertTrue(failure.message.orEmpty().contains("PAX sparse"))
    }

    private fun reject7z(next: ByteArray, packed: Int, limit: String) {
        val file = root.resolve("bounded.7z").toFile()
        val start = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
            .put(byteArrayOf(55, 122, -68, -81, 39, 28, 0, 4)).putInt(0)
            .putLong(packed.toLong()).putLong(next.size.toLong()).putInt(CRC32().apply { update(next) }.value.toInt())
        start.putInt(8, CRC32().apply { update(start.array(), 12, 20) }.value.toInt())
        file.writeBytes(start.array() + ByteArray(packed) + next)
        val error = assertThrows(FsException::class.java) { SevenZPreflight(ArchiveBudget()).inspect(file, null) }
        assertTrue(error.message, error.message.orEmpty().contains(limit))
    }

    @Test fun combinedLzmaDictionariesCountAgainstOneLimit() {
        // Two LZMA2 coders with 32 MiB dictionaries plus their decoder state.
        val methods = byteArrayOf(2, 33, 33, 1, 26, 33, 33, 1, 26, 1, 0)
        val streams = byteArrayOf(6, 0, 1, 9, 1, 0, 7, 11, 1, 0) + methods + byteArrayOf(12, 1, 1, 0, 0)
        for (prefix in listOf(byteArrayOf(1, 4), byteArrayOf(23))) {
            reject7z(prefix + streams, 1, "decoder memory")
        }
    }

    @Test fun excessiveAesWorkAndMalformedPropertiesRejectedBeforeEitherDecoder() {
        for (prefix in listOf(byteArrayOf(1, 4), byteArrayOf(23))) {
            val streams = byteArrayOf(6, 0, 1, 9, 1, 0, 7, 11, 1, 0, 1, 36, 6, -15, 7, 1, 2)
            reject7z(prefix + streams + byteArrayOf(30, 0, 12, 1, 0, 0), 1, "AES work factor")
            reject7z(prefix + streams + byteArrayOf(19, 16, 12, 1, 0, 0), 1, "layout")
        }
    }

    @Test fun unrelatedPackedBytesCannotHideAnOverExpandedFolderOrHeader() {
        val expanded = byteArrayOf(-1, 0, 0, 32, 0, 0, 0, 0, 0) // 2 MiB
        // Two COPY folders with 1 and 8192 packed bytes.
        val folders = byteArrayOf(1, 4, 6, 0, 2, 9, 1, -96, 0, 0, 7, 11, 2, 0, 1, 1, 0, 1, 1, 0, 12)
        reject7z(folders + expanded + byteArrayOf(1, 0, 0, 0), 8193, "compression ratio")
        val encoded = byteArrayOf(23, 6, 0, 1, 9, 1, 0, 7, 11, 1, 0, 1, 1, 0, 12)
        reject7z(encoded + expanded + byteArrayOf(0, 0), 8193, "compression ratio")
    }

    private inner class Documents : FileSystem by JavaIoFileSystem {
        val dir = Location.Document(UUID.randomUUID().toString(), "root")
        var interrupt = false
        var corrupt = false
        fun doc(name: String) = dir.copy(documentId = name)
        private fun local(loc: Location) = (if (loc == dir) out else out.resolve(loc.name)).loc()
        override fun handles(location: Location) = location == dir
        override fun capabilities(location: Location) = Capabilities(write = true, publishNoReplace = true)
        override fun child(dir: Location, name: String): Location = doc(name)
        override fun stat(location: Location) = JavaIoFileSystem.stat(local(location)).copy(
            location = location, inode = null, device = null, synthetic = setOf("deletable"))
        override fun list(dir: Location) = Listing(out.toFile().list()!!.map { stat(doc(it)) })
        override fun createFile(dir: Location, name: String): Location {
            Files.createFile(out.resolve(name))
            return doc(name)
        }
        override fun openInput(location: Location, offset: Long) = JavaIoFileSystem.openInput(local(location), offset)
        override fun openOutput(location: Location): OutputStream {
            if (interrupt && location.name == "file") throw FsException(FsError.IO, "Interrupted")
            val stream = JavaIoFileSystem.openOutput(local(location))
            if (!corrupt || location.name == "file") return stream
            return object : FilterOutputStream(stream) {
                override fun write(b: ByteArray, off: Int, len: Int) { out.write(ByteArray(len)) }
            }
        }
        override fun delete(location: Location) = JavaIoFileSystem.delete(local(location))
    }

    @Test fun interruptedSafCopyHasBothIdsAndRetainsBothNames() = runBlocking {
        zip()
        val fs = Documents().also { it.interrupt = true }
        FileSystems.register(fs)
        val ctx = FakeJobContext()
        val spec = ExtractJob.spec(archive.loc(), null, fs.dir, null, null)
        assertTrue(runCatching { ExtractJob.run(spec, ctx) }.exceptionOrNull() is FsException)
        val intent = ctx.state.getJSONObject("pending")
        val stage = intent.getString("temp")
        assertEquals(fs.doc(stage), Location.fromJson(intent.getJSONObject("stageUrl")))
        assertEquals(fs.doc("file"), Location.fromJson(intent.getJSONObject("destination")))
        assertEquals("substitute", Files.readString(out.resolve(stage)))
        assertEquals(0L, Files.size(out.resolve("file")))
        val resumed = FakeJobContext(recovered = true, state = JSONObject(ctx.state.toString()))
        val failure = runCatching { ExtractJob.run(spec, resumed) }.exceptionOrNull()
        assertEquals(FsError.EXISTS, (failure as FsException).error)
        assertTrue(resumed.results.any { it.name == stage && it.outcome == ItemOutcome.FAILED })
        assertTrue(Files.exists(out.resolve(stage)))
    }

    @Test fun safReadbackOfCorruptedStageDoesNotProveDecoderOutput() = runBlocking {
        zip()
        val fs = Documents().also { it.corrupt = true }
        FileSystems.register(fs)
        val ctx = FakeJobContext()
        val failure = runCatching {
            ExtractJob.run(ExtractJob.spec(archive.loc(), null, fs.dir, null, null), ctx)
        }.exceptionOrNull()
        assertTrue(failure.toString(), failure?.message.orEmpty().contains("Published bytes"))
        val temp = ctx.state.getJSONObject("pending").getString("temp")
        assertTrue(Files.exists(out.resolve(temp)))
        assertTrue(ctx.results.any { it.name == temp && it.outcome == ItemOutcome.FAILED })
    }

    @Test fun renamedSafDestinationRetainsBothArtifactsAndNeverRepublishes() = runBlocking {
        zip()
        val fs = Documents().also { it.interrupt = true }
        FileSystems.register(fs)
        val ctx = FakeJobContext()
        val spec = ExtractJob.spec(archive.loc(), null, fs.dir, null, null)
        assertTrue(runCatching { ExtractJob.run(spec, ctx) }.isFailure)
        val pending = ctx.state.getJSONObject("pending")
        val stage = pending.getString("temp")
        Files.move(out.resolve("file"), out.resolve("renamed"))
        pending.put("destination", fs.doc("renamed").toJson())
        fs.interrupt = false
        val resumed = FakeJobContext(recovered = true, state = JSONObject(ctx.state.toString()))
        val failure = runCatching { ExtractJob.run(spec, resumed) }.exceptionOrNull()
        assertEquals(FsError.EXISTS, (failure as FsException).error)
        assertTrue(failure.message.orEmpty().contains("renamed"))
        assertTrue(resumed.results.any { it.name == stage && it.outcome == ItemOutcome.FAILED })
        assertEquals(setOf("renamed", stage), out.toFile().list()!!.toSet())
    }

    @Test fun unjournalledProviderRenameReportsActualLeftover() = runBlocking {
        val fs = Documents()
        FileSystems.register(fs)
        val ctx = FakeJobContext(recovered = true)
        ArchiveDestination(fs.dir, ctx)
        val requested = ".fxpart-" + UUID.randomUUID()
        val renamed = requested + " (1)"
        Files.writeString(out.resolve(renamed), "partial")
        ctx.state.put("pending", JSONObject().put("parent", "").put("temp", requested).put("name", "file")
            .put("directory", fs.dir.toJson()))
        val error = runCatching {
            ExtractJob.run(ExtractJob.spec(archive.loc(), null, fs.dir, null, "expired"), ctx)
        }.exceptionOrNull()
        assertEquals(FsError.EXISTS, (error as FsException).error)
        assertTrue(ctx.results.any { it.name == renamed && it.outcome == ItemOutcome.FAILED })
        assertEquals("partial", Files.readString(out.resolve(renamed)))
    }
}
