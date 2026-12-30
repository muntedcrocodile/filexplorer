// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.Transfer
import dev.muntedcrocodile.filexplorer.remote.ProtocolSession
import dev.muntedcrocodile.filexplorer.remote.RemoteStat
import java.io.ByteArrayInputStream
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ArchiveConsistencyTest {
    private val root = TestEnv.init()
    private val out = Files.createDirectory(root.resolve("out"))
    private val source = root.resolve("source.zip")

    private fun zip(value: String = "new") {
        val bytes = value.toByteArray()
        ZipOutputStream(Files.newOutputStream(source)).use {
            it.putNextEntry(ZipEntry("file").apply {
                method = ZipEntry.STORED
                size = bytes.size.toLong()
                crc = CRC32().apply { update(bytes) }.value
            })
            it.write(bytes)
            it.closeEntry()
        }
    }

    @Test fun badCrcDoesNotReplaceOriginal() = runBlocking {
        zip()
        val data = Files.readAllBytes(source)
        data[34] = 0
        Files.write(source, data)
        val old = Files.writeString(out.resolve("file"), "keep")
        val ctx = FakeJobContext()
        ExtractJob.run(ExtractJob.spec(source.loc(), null, out.loc(), null, null), ctx)
        assertEquals("keep", Files.readString(old))
        assertTrue(ctx.results.any { it.outcome == ItemOutcome.FAILED && it.message.orEmpty().contains("CRC") })
        assertEquals(1, out.toFile().list()!!.size)
    }

    @Test fun cleanupBetweenCreateAndOwnershipCheckpoint() {
        val ctx = FakeJobContext()
        val dest = ArchiveDestination(out.loc(), ctx)
        val temp = ".fxpart-" + UUID.randomUUID()
        ctx.state.put("pending", JSONObject().put("temp", temp).put("parent", "").put("name", "dest")
            .put("directory", out.loc().toJson()))
        val stage = Files.writeString(out.resolve(temp), "interrupted")
        assertNull(ArchivePublication(dest, ctx).recover())
        assertFalse(Files.exists(stage))
    }

    @Test fun ownerIsolationAndScopeRestoration() = runBlocking {
        val loc = source.loc()
        ArchivePasswords.withTab("A") {
            ArchivePasswords.set(loc, "first".toCharArray())
            ArchivePasswords.withTab("B") {
                assertNull(ArchivePasswords.get(loc))
                ArchivePasswords.set(loc, "second".toCharArray())
            }
            assertEquals("first", String(ArchivePasswords.get(loc)!!))
            ArchivePasswords.closeTab("A")
            assertNull(ArchivePasswords.get(loc))
        }
        assertNull(ArchivePasswords.get(loc))
        ArchivePasswords.withTab("B") {
            assertEquals("second", String(ArchivePasswords.get(loc)!!))
            ArchivePasswords.closeTab("B")
        }
    }

    @Test fun plainLinkToLockedLinkRequestsPasswordForContainer() {
        val password = "secret".toCharArray()
        net.lingala.zip4j.io.outputstream.ZipOutputStream(Files.newOutputStream(source), password).use { zip ->
            fun link(name: String, target: String, encrypted: Boolean) {
                zip.putNextEntry(net.lingala.zip4j.model.ZipParameters().apply {
                    fileNameInZip = name
                    isEncryptFiles = encrypted
                    if (encrypted) encryptionMethod = net.lingala.zip4j.model.enums.EncryptionMethod.AES
                })
                zip.write(target.toByteArray())
                zip.closeEntry().apply {
                    externalFileAttributes = byteArrayOf(0, 0, -1, 0xa1.toByte())
                    versionMadeBy = (3 shl 8) or 51
                }
            }
            link("first", "second", false)
            link("second", "file", true)
        }
        val failure = assertThrows(FsException::class.java) {
            ArchiveFileSystem.openInput(Location.Archive(source.loc(), "first")).close()
        }
        assertEquals(source.loc(), ArchiveErrors.passwordNeeded(failure)?.container)
    }

    @Test fun encryptedMoveIsReceiptedBeforeWaitingAndResumesSameJob() = runBlocking {
        val file = Files.writeString(root.resolve("file"), "value")
        val second = Files.writeString(root.resolve("second"), "more")
        val pw = "password".toCharArray()
        CreateJob.run(CreateJob.spec(listOf(file.loc(), second.loc()), root.loc(), source.fileName.toString(),
            ArchiveFormat.ZIP, ArchivePasswords.remember(pw)), FakeJobContext())
        val ref = ArchivePasswords.remember(pw)
        val spec = ExtractJob.spec(source.loc(), null, out.loc(), null, ref)
        val first = FakeJobContext()
        var snapshot: JSONObject? = null
        ExtractJob.run(spec, object : JobContext by first {
            override fun saveState(vararg paths: List<String>) = saveState()
            override fun saveState() {
                if (snapshot == null && state.optJSONObject("pending")?.has("published") == true) snapshot = JSONObject(state.toString())
            }
        })
        Files.delete(out.resolve("second"))
        // Process death loses the in-memory reference.
        ArchivePasswords.forgetRef(ref)
        val again = FakeJobContext(recovered = true, state = snapshot!!)
        val job = async { ExtractJob.run(spec, again) }
        val prompt = withTimeout(5000) { ArchivePasswords.prompts.first { it.isNotEmpty() }.single() }
        assertEquals(1, again.state.getInt("next"))
        assertTrue(again.state.getJSONObject("receipts").getJSONObject("0").has("sha256"))
        assertFalse(again.state.has("pending"))
        prompt.submit(pw)
        job.await()
        assertTrue(again.conflicts.isEmpty())
        assertTrue(pw.all { it.code == 0 })
        assertEquals("value", Files.readString(out.resolve("file")))
        assertEquals("more", Files.readString(out.resolve("second")))
    }

    @Test fun cacheClearRetiresOnlyAfterLastReader() = runBlocking {
        zip()
        val remote = Location.Remote("fixture", source.toString())
        val generation = ArchiveStaging.stage(ArchiveStaging.needed(remote)!!)
        val member = Location.Archive(remote, "file")
        val first = ArchiveFileSystem.openInput(member)
        val second = ArchiveFileSystem.openInput(member)
        ArchiveStaging.clear()
        first.close()
        assertTrue(generation.isFile)
        assertEquals(generation.length(), ArchiveStaging.usedBytes())
        assertEquals("new", second.use { String(it.readBytes()) })
        assertFalse(generation.exists())
        assertEquals(0L, ArchiveStaging.usedBytes())
    }

    @Test fun weakProviderGetsNewConsentAndContentFingerprint() = runBlocking {
        zip()
        val remote = Location.Remote(UUID.randomUUID().toString(), source.toString())
        FileSystems.register(object : FileSystem by FakeProviderFileSystem {
            override fun handles(location: Location) = location == remote
            override fun stat(location: Location) = FakeProviderFileSystem.stat(location)
                .copy(inode = null, device = null, modified = 123000L)
        })
        ArchivePasswords.withTab("weak") {
            val first = ArchiveStaging.needed(remote)!!
            ArchiveStaging.stage(first)
            assertTrue(runCatching { ArchiveStaging.stage(first) }.exceptionOrNull() is FsException)
            val version = ArchiveStaging.resolve(remote).use { it.version }
            zip("two")
            val next = ArchiveStaging.needed(remote)!!
            assertNotEquals(first.consent(), next.consent())
            ArchiveStaging.stage(next)
            assertNotEquals(version, ArchiveStaging.resolve(remote).use { it.version })
            assertEquals("two", ArchiveFileSystem.openInput(Location.Archive(remote, "file")).use { String(it.readBytes()) })
            ArchiveStaging.clear()
            assertTrue(runCatching { ArchiveStaging.stage(first) }.exceptionOrNull() is FsException)
        }
    }

    @Test fun restartRejectsSameSizeChangeToConsentedGeneration() = runBlocking {
        zip()
        val remote = Location.Remote("fixture", source.toString())
        val generation = ArchiveStaging.stage(ArchiveStaging.needed(remote)!!)
        val bytes = generation.readBytes()
        bytes[34] = 0
        generation.writeBytes(bytes)
        ArchiveStaging.init(root.resolve("staging").toFile())
        assertThrows(FsException::class.java) { ArchiveStaging.resolve(remote).close() }
        assertFalse(generation.exists())
        assertNotNull(ArchiveStaging.needed(remote))
    }

    @Test fun interruptedWeakCopyRetainsLeaseAcrossPasswordWait() = runBlocking {
        val file = Files.writeString(root.resolve("file"), "new")
        CreateJob.run(CreateJob.spec(listOf(file.loc()), root.loc(), source.fileName.toString(),
            ArchiveFormat.ZIP, ArchivePasswords.remember("pw".toCharArray())), FakeJobContext())
        val remote = Location.Remote(UUID.randomUUID().toString(), source.toString())
        FileSystems.register(object : FileSystem by FakeProviderFileSystem {
            override fun handles(location: Location) = location == remote
            override fun stat(location: Location) = FakeProviderFileSystem.stat(location)
                .copy(inode = null, device = null, modified = null)
        })
        val ctx = FakeJobContext(recovered = true)
        val spec = ExtractJob.spec(remote, null, out.loc(), null, "expired", copyRequest = ArchiveStaging.needed(remote))
        val job = async { ExtractJob.run(spec, ctx) }
        val prompt = withTimeout(5000) { ArchivePasswords.prompts.first { it.isNotEmpty() }.single() }
        val sha = Transfer.hex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(source)))
        assertTrue(ctx.state.getString("copyUsed").endsWith(sha))
        ArchiveStaging.clear()
        assertEquals(Files.size(source), ArchiveStaging.usedBytes())
        zip("two")
        prompt.submit("pw".toCharArray())
        job.await()
        assertEquals("new", Files.readString(out.resolve("file")))
        assertEquals(0L, ArchiveStaging.usedBytes())
    }

    @Test fun decoderTimerIgnoresTimeBetweenReads() {
        var clock = 0L
        val budget = ArchiveBudget(nanoTime = { clock })
        val stream = budget.stream(ByteArrayInputStream(byteArrayOf(1, 2)))
        assertEquals(1, stream.read())
        clock += 600_000_000_000L
        assertEquals(2, stream.read())
        assertThrows(FsException::class.java) { budget.decode { clock += 301_000_000_000L } }
    }

    @Test fun sevenZPreflightRejectsEntryCountAndOversizedHeader() {
        val f = root.resolve("test.7z").toFile()
        SevenZOutputFile(f).use { out ->
            repeat(3) {
                out.putArchiveEntry(SevenZArchiveEntry().apply { name = "entry" + it })
                out.write(1)
                out.closeArchiveEntry()
            }
        }
        assertThrows(FsException::class.java) { SevenZPreflight(ArchiveBudget(maxEntries = 2)).inspect(f, null) }
        val bytes = f.readBytes()
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putLong(20, Long.MAX_VALUE)
            .putInt(8, CRC32().apply { update(bytes, 12, 20) }.value.toInt())
        f.writeBytes(bytes)
        val error = assertThrows(FsException::class.java) { SevenZPreflight(ArchiveBudget()).inspect(f, null) }
        assertTrue(error.message.orEmpty().contains("index memory"))
    }

    @Test fun encodedSevenZHeaderAndSolidPrefixAreBothMetered() {
        // One COPY folder containing two 3-byte substreams, with a COPY encoded header.
        val directory = byteArrayOf(
            1, 4, 6, 0, 1, 9, 6, 0, 7, 11, 1, 0, 1, 1, 0, 12, 6, 0,
            8, 13, 2, 9, 3, 0, 0, 5, 2, 17, 9, 0, 97, 0, 0, 0, 98, 0, 0, 0, 0, 0,
        )
        val size = directory.size.toByte()
        val encoded = byteArrayOf(23, 6, 6, 1, 9, size, 0, 7, 11, 1, 0, 1, 1, 0, 12, size, 0, 0)
        val start = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
            .put(byteArrayOf(55, 122, -68, -81, 39, 28, 0, 4)).putInt(0)
            .putLong(6L + size).putLong(encoded.size.toLong()).putInt(CRC32().apply { update(encoded) }.value.toInt())
        start.putInt(8, CRC32().apply { update(start.array(), 12, 20) }.value.toInt())
        val file = Files.write(root.resolve("solid.7z"), start.array() + "onetwo".toByteArray() + directory + encoded)
        val limited = ArchiveBudget(indexBytes = 300)
        assertThrows(FsException::class.java) { SevenZPreflight(limited).inspect(file.toFile(), null) }
        val budget = ArchiveBudget(maxBytes = 6)
        ArchiveReader.open(file.toFile(), ArchiveFormat.SEVEN_Z, file.loc(), null, budget).use { reader ->
            val member = reader.members(2).members.last()
            assertEquals("b", member.rawName)
            assertEquals("two", reader.open(member).use { String(it.readBytes()) })
        }
        assertThrows(FsException::class.java) { budget.stream(ByteArrayInputStream(byteArrayOf(1))).read() }
    }

    @Test fun remoteRewalkRejectsSwappedAncestorOnNextMutation() {
        val dest = ArchiveDestination(out.loc(), FakeJobContext())
        val seen = mutableListOf<String>()
        var swapped = false
        val session = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ProtocolSession::class.java)) { _, method, args ->
            check(method.name == "stat")
            val path = args.single() as String
            seen.add(path)
            RemoteStat(path, path, if (swapped && path == "/a") EntryType.SYMLINK else EntryType.DIRECTORY)
        } as ProtocolSession
        val folder = Location.Remote("test", "/a/b")
        dest.rewalk(session, folder)
        swapped = true
        assertThrows(FsException::class.java) { dest.rewalk(session, folder) }
        assertEquals(listOf("/", "/a", "/a/b", "/", "/a"), seen)
    }

    @Test fun rejectsGnuSparseBeforeReadingExtensionBlocks() {
        val tar = root.resolve("sparse.tar")
        TarArchiveOutputStream(Files.newOutputStream(tar)).use {
            it.putArchiveEntry(TarArchiveEntry("sparse", TarConstants.LF_GNUTYPE_SPARSE))
            it.closeArchiveEntry()
        }
        val error = assertThrows(FsException::class.java) { ArchiveFileSystem.info(tar.loc()) }
        assertTrue(error.message.orEmpty().contains("GNU sparse"))
    }

    @Test fun weakReceiptNeedsMatchingBytesAndDocumentId() {
        val tree = UUID.randomUUID().toString()
        val dir = Location.Document(tree, "root")
        val target = Location.Document(tree, "file")
        val remote = Location.Remote(tree, "/file")
        val temp = ".fxpart-" + UUID.randomUUID()
        val stage = Files.writeString(out.resolve(temp), "old")
        val file = Files.writeString(out.resolve("file"), "old")
        val provider = object : FileSystem by JavaIoFileSystem {
            override fun handles(location: Location) = location == dir
            private fun local(loc: Location) = (if (loc == dir) out else out.resolve(loc.name)).loc()
            override fun child(dir: Location, name: String): Location = Location.Document(tree, name)
            override fun stat(location: Location) = JavaIoFileSystem.stat(local(location))
                .copy(location = location, device = null, inode = null)
            override fun openInput(location: Location, offset: Long) = JavaIoFileSystem.openInput(local(location), offset)
            override fun delete(location: Location) = JavaIoFileSystem.delete(local(location))
        }
        FileSystems.register(provider)
        val ctx = FakeJobContext()
        val publication = ArchivePublication(ArchiveDestination(dir, ctx), ctx)
        fun proof(loc: Location) = provider.stat(loc).receipt().put("length", 3)
            .put("sha256", Transfer.hex(MessageDigest.getInstance("SHA-256").digest("old".toByteArray())))
        val saved = proof(remote)
        assertTrue(publication.proves(saved, provider.stat(remote)))
        ctx.state.put("pending", JSONObject().put("parent", "").put("temp", temp).put("name", "file")
            .put("destination", target.toJson()).put("sealed", proof(provider.child(dir, temp))))
        Files.writeString(file, "new")
        assertFalse(publication.proves(saved, provider.stat(remote)))
        assertEquals(FsError.EXISTS, assertThrows(FsException::class.java) { publication.recover() }.error)
        assertTrue(Files.exists(stage))
        Files.writeString(file, "old")
        assertFalse(publication.proves(proof(target), provider.stat(target).copy(location = target.copy(documentId = "other"))))
        assertEquals(target, publication.recover()!!.location)
        assertFalse(Files.exists(stage))
    }
}
