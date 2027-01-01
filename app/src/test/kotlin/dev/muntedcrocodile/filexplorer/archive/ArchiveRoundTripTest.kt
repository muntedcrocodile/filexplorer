// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import kotlin.random.Random

class ArchiveRoundTripTest {
    private lateinit var root: Path
    private lateinit var src: Path
    private val mtime = 1_609_556_645_000L // 2021-01-02T03:04:05Z
    private val big = Random(42).nextBytes(200_000)

    @Before fun setUp() {
        root = TestEnv.init()
        src = Files.createDirectories(root.resolve("src"))
        Files.writeString(src.resolve("a.txt"), "hello")
        Files.setPosixFilePermissions(src.resolve("a.txt"), PosixFilePermissions.fromString("rw-r-----"))
        Files.setLastModifiedTime(src.resolve("a.txt"), FileTime.fromMillis(mtime))
        Files.createDirectories(src.resolve("sub/deep"))
        Files.write(src.resolve("sub/b.bin"), big)
        Files.writeString(src.resolve("sub/deep/c.txt"), "deep")
        Files.createDirectories(src.resolve("empty"))
        Files.createSymbolicLink(src.resolve("link"), Paths.get("a.txt"))
        Files.createSymbolicLink(src.resolve("sub/uplink"), Paths.get("../a.txt"))
    }

    private fun create(format: ArchiveFormat, name: String, password: String? = null): Location.Local = runBlocking {
        val out = Files.createDirectories(root.resolve("out"))
        val ref = password?.let { ArchivePasswords.remember(it.toCharArray()) }
        val ctx = FakeJobContext()
        val spec = CreateJob.spec(listOf(src.loc()), out.loc(), name, format, ref)
        try { CreateJob.run(spec, ctx) } finally { CreateJob.onTerminal(spec) }
        assertTrue(ctx.results.toString(), ctx.results.any { it.outcome == ItemOutcome.DONE })
        assertFalse("temporary file left behind", Files.list(out).anyMatch { it.fileName.toString().startsWith(".fxpart") })
        out.resolve(name).loc()
    }

    private fun extract(
        archive: Location, dest: Path, members: List<String>? = null, newDir: String? = "x", password: String? = null,
        maxBytes: Long = ExtractJob.DEFAULT_MAX_BYTES, maxEntries: Int = ExtractJob.DEFAULT_MAX_ENTRIES,
        ctx: FakeJobContext = FakeJobContext(),
    ): FakeJobContext = runBlocking {
        Files.createDirectories(dest)
        val ref = password?.let { ArchivePasswords.remember(it.toCharArray()) }
        val spec = ExtractJob.spec(archiveRootOf(archive), members, dest.loc(), newDir, ref, maxBytes, maxEntries)
        try { ExtractJob.run(spec, ctx) } finally { ExtractJob.onTerminal(spec) }
        ctx
    }

    /** Files, a folder and a link, each selected by itself and once more inside a folder. */
    private fun punctuatedNames(format: ArchiveFormat, password: String? = null) = runBlocking {
        val files = listOf("back\\slash.txt", "\\first", "last\\", "C:\\x y.txt", "a:b.txt", " spaces  in it ", "it's \"quoted\".txt", "Ärger ß.txt", "😀.txt")
        val top = Files.createDirectories(root.resolve("names"))
        for (dir in listOf(top, Files.createDirectories(top.resolve("fol\\der")))) {
            for (name in files) Files.writeString(dir.resolve(name), "text of $name")
            for (name in listOf("nothing in it", "nothing\\")) Files.createFile(dir.resolve(name))
            for (name in listOf("empty\\one", "folder\\")) Files.createDirectory(dir.resolve(name))
            for (name in listOf("li\\nk", "link\\")) Files.createSymbolicLink(dir.resolve(name), Paths.get("back\\slash.txt"))
        }
        fun tree(dir: Path) = Files.walk(dir).use { all ->
            all.filter { it != dir }.toList().associate { path ->
                dir.relativize(path).toString() to when {
                    Files.isSymbolicLink(path) -> "link to ${Files.readSymbolicLink(path)}"
                    Files.isDirectory(path) -> "folder"
                    else -> Files.readString(path)
                }
            }
        }
        val everything = tree(top)
        assertEquals(2 * (files.size + 6) + 1, everything.size)
        val refused = if (password == null) emptySet()
            else everything.filter { (name, what) -> name.endsWith("\\") && what != "folder" }.keys
        assertEquals(if (password == null) 0 else 6, refused.size)
        val want = everything - refused

        val out = Files.createDirectories(root.resolve("out"))
        val sources = Files.list(top).use { all -> all.sorted().toList().map { it.loc() } }   // a link comes after its target
        val spec = CreateJob.spec(sources, out.loc(), "names", format, password?.let { ArchivePasswords.remember(it.toCharArray()) })
        val ctx = FakeJobContext()
        try { CreateJob.run(spec, ctx) } finally { CreateJob.onTerminal(spec) }
        if (password != null) checkEncrypted(out.resolve("names"), want.filterValues { it != "folder" }.keys)
        val (done, failed) = ctx.results.partition { it.outcome == ItemOutcome.DONE }
        assertEquals(refused.sorted(), failed.map { it.name }.sorted())
        assertTrue(failed.toString(), failed.all { it.outcome == ItemOutcome.FAILED && "name ends with a backslash" in it.message.orEmpty() })
        assertTrue(done.toString(), done.single().message.orEmpty().startsWith("${want.size} items"))

        val archive = Files.move(out.resolve("names"), out.resolve("names." + format.name.lowercase().replace('_', '.'))).loc()
        fun listed(dir: Location, prefix: String): List<String> = ArchiveFileSystem.list(dir).entries.flatMap {
            listOf(prefix + it.name) + if (it.isDirectory) listed(it.location, "$prefix${it.name}/") else emptyList()
        }
        assertEquals(want.keys.sorted(), listed(archiveRootOf(archive), "").sorted())
        val dest = root.resolve("dest")
        val extracted = extract(archive, dest, password = password)
        assertEquals(emptyList<ItemResult>(), extracted.results.filter { it.outcome != ItemOutcome.DONE })
        assertEquals(want, tree(dest.resolve("x")))
    }

    /** Every file and link in it is encrypted, they are exactly [names], and folders hold no data. */
    private fun checkEncrypted(archive: Path, names: Set<String>) {
        @Suppress("DEPRECATION")
        org.apache.commons.compress.archivers.zip.ZipFile(archive.toFile()).use { zip ->
            val (folders, items) = zip.entries.toList().partition { it.name.endsWith("/") }
            for (item in items) {
                assertTrue("${item.name} is not encrypted", item.generalPurposeBit.usesEncryption())
                assertEquals(item.name, 99, item.method) // AES
            }
            assertEquals(names, items.map { it.name }.toSet())
            assertTrue(folders.all { it.size == 0L && it.compressedSize == 0L })
        }
        assertFalse("text of" in String(Files.readAllBytes(archive), Charsets.ISO_8859_1))
    }

    @Test fun onlyAnAesEntryIsAccepted() {
        fun header(encrypted: Boolean, method: net.lingala.zip4j.model.enums.EncryptionMethod) =
            net.lingala.zip4j.model.FileHeader().apply { isEncrypted = encrypted; encryptionMethod = method }
        val aes = header(true, net.lingala.zip4j.model.enums.EncryptionMethod.AES)
        assertEquals(aes, CreateJob.requireEncrypted(aes, "a.txt"))
        for (other in listOf(null, header(false, net.lingala.zip4j.model.enums.EncryptionMethod.NONE),
            header(true, net.lingala.zip4j.model.enums.EncryptionMethod.ZIP_STANDARD))) {
            assertEquals(FsError.IO, assertThrows(FsException::class.java) { CreateJob.requireEncrypted(other, "a.txt") }.error)
        }
    }

    @Test fun zipKeepsPunctuationInNames() = punctuatedNames(ArchiveFormat.ZIP)
    @Test fun encryptedZipKeepsPunctuationInNames() = punctuatedNames(ArchiveFormat.ZIP, "secret")
    @Test fun tarKeepsPunctuationInNames() = punctuatedNames(ArchiveFormat.TAR)
    @Test fun tarGzKeepsPunctuationInNames() = punctuatedNames(ArchiveFormat.TAR_GZ)
    @Test fun tarXzKeepsPunctuationInNames() = punctuatedNames(ArchiveFormat.TAR_XZ)

    private fun checkListing(container: Location, links: Boolean = true, timeSlack: Long = 0) {
        val rootLoc = archiveRootOf(container)
        assertNull(ArchiveFileSystem.parent(rootLoc))
        assertEquals(listOf("src"), ArchiveFileSystem.list(rootLoc).entries.map { it.name })
        val srcDir = Location.Archive(container, "src")
        val names = ArchiveFileSystem.list(srcDir).entries.map { it.name }.toSet()
        assertEquals(if (links) setOf("a.txt", "sub", "empty", "link") else setOf("a.txt", "sub", "empty"), names)
        val a = ArchiveFileSystem.stat(Location.Archive(container, "src/a.txt"))
        assertEquals(EntryType.FILE, a.type)
        assertEquals(5L, a.size)
        assertTrue("mtime ${a.modified}", kotlin.math.abs(a.modified!! - mtime) <= timeSlack)
        assertEquals("hello", ArchiveFileSystem.openInput(Location.Archive(container, "src/a.txt")).use { String(it.readBytes()) })
        assertArrayEquals(big, ArchiveFileSystem.openInput(Location.Archive(container, "src/sub/b.bin")).use { it.readBytes() })
        assertEquals(Location.Archive(container, "src/sub"), ArchiveFileSystem.parent(Location.Archive(container, "src/sub/b.bin")))
        if (links) {
            val link = ArchiveFileSystem.stat(Location.Archive(container, "src/link"))
            assertEquals(EntryType.SYMLINK, link.type)
            assertEquals("a.txt", link.linkTarget)
            assertEquals(EntryType.FILE, link.targetType)
            assertEquals("hello", ArchiveFileSystem.openInput(link.location).use { String(it.readBytes()) })
        }
        try {
            ArchiveFileSystem.createDirectory(srcDir, "new")
            fail("archives must be read-only")
        } catch (e: FsException) {
            assertEquals(FsError.UNSUPPORTED, e.error)
        }
    }

    private fun checkExtracted(dest: Path, mode: Boolean = true, timeSlack: Long = 0) {
        val x = dest.resolve("x/src")
        assertEquals("hello", Files.readString(x.resolve("a.txt")))
        assertTrue(kotlin.math.abs(Files.getLastModifiedTime(x.resolve("a.txt")).toMillis() - mtime) <= timeSlack)
        if (mode) assertEquals("rw-r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(x.resolve("a.txt"))))
        assertArrayEquals(big, Files.readAllBytes(x.resolve("sub/b.bin")))
        assertEquals("deep", Files.readString(x.resolve("sub/deep/c.txt")))
        assertTrue(Files.isDirectory(x.resolve("empty")))
        assertEquals("a.txt", Files.readSymbolicLink(x.resolve("link")).toString())
        assertEquals("../a.txt", Files.readSymbolicLink(x.resolve("sub/uplink")).toString())
        assertFalse(Files.list(x.resolve("sub")).anyMatch { it.fileName.toString().startsWith(".fxpart") })
    }

    @Test fun zipRoundTrip() = roundTrip(ArchiveFormat.ZIP, "t.zip")
    @Test fun tarRoundTrip() = roundTrip(ArchiveFormat.TAR, "t.tar")
    @Test fun tarGzRoundTrip() = roundTrip(ArchiveFormat.TAR_GZ, "t.tar.gz")
    @Test fun tarXzRoundTrip() = roundTrip(ArchiveFormat.TAR_XZ, "t.tar.xz")

    private fun roundTrip(format: ArchiveFormat, name: String) {
        val archive = create(format, name)
        assertEquals(format, ArchiveFormat.detect(Paths.get(archive.path).toFile(), "renamed.bin"))
        checkListing(archive)
        val info = ArchiveFileSystem.info(archive)
        assertEquals(format, info.format)
        assertFalse(info.encrypted)
        val ctx = extract(archive, root.resolve("dest"))
        assertTrue(ctx.results.toString(), ctx.results.all { it.outcome == ItemOutcome.DONE })
        checkExtracted(root.resolve("dest"))
    }

    @Test fun selectedMembersLandRelativeToTheirParent() {
        val archive = create(ArchiveFormat.TAR_GZ, "s.tgz")
        val dest = root.resolve("sel")
        extract(archive, dest, members = listOf("src/sub"), newDir = null)
        assertArrayEquals(big, Files.readAllBytes(dest.resolve("sub/b.bin")))
        assertFalse(Files.exists(dest.resolve("a.txt")))
        assertFalse(Files.exists(dest.resolve("src")))
    }

    @Test fun conflictsKeepBothAndRecoverySkipsFinishedMembers() {
        val archive = create(ArchiveFormat.ZIP, "c.zip")
        val dest = root.resolve("conf")
        extract(archive, dest, newDir = null)
        val keepBoth = FakeJobContext(onConflict = { _, _ -> ConflictDecision(ConflictChoice.KEEP_BOTH, applyToAll = true) })
        extract(archive, dest, newDir = null, ctx = keepBoth)
        assertTrue(keepBoth.conflicts.contains("a.txt"))
        assertEquals("hello", Files.readString(dest.resolve("src/a (1).txt")))

        // A restarted job re-reads members after its last saved position without asking again.
        val first = FakeJobContext()
        val dest2 = root.resolve("recover")
        extract(archive, dest2, ctx = first)
        first.state.put("next", 0)
        val again = FakeJobContext(recovered = true, state = first.state, onConflict = { _, _ -> fail("asked"); throw IllegalStateException() })
        extract(archive, dest2, ctx = again)
        assertTrue(again.conflicts.isEmpty())
        checkExtracted(dest2)
    }

    @Test fun encryptedZipRoundTrip() = runBlocking {
        ArchivePasswords.withTab("test") {
            val archive = create(ArchiveFormat.ZIP, "e.zip", password = "s3cret")
            // Names are visible without the password.
            assertTrue(ArchiveFileSystem.info(archive).encrypted)
            assertEquals(listOf("src"), ArchiveFileSystem.list(archiveRootOf(archive)).entries.map { it.name })
            val a = Location.Archive(archive, "src/a.txt")
            val missing = runCatching { ArchiveFileSystem.openInput(a).use { it.readBytes() } }.exceptionOrNull()
            assertEquals(FsError.AUTH, (missing as FsException).error)
            assertFalse(ArchiveErrors.passwordNeeded(missing)!!.wrongPassword)

            ArchivePasswords.set(archive, "wrong".toCharArray())
            val wrong = runCatching { ArchiveFileSystem.openInput(a).use { it.readBytes() } }.exceptionOrNull()
            assertTrue(ArchiveErrors.passwordNeeded(wrong!!)!!.wrongPassword)
            assertFalse(ArchiveFileSystem.checkPassword(archive, "wrong".toCharArray()))
            assertTrue(ArchiveFileSystem.checkPassword(archive, "s3cret".toCharArray()))

            ArchivePasswords.set(archive, "s3cret".toCharArray())
            ArchiveFileSystem.invalidate(archive)
            // Encrypted ZIP has only the 2-second DOS time.
            checkListing(archive, timeSlack = 2000)
            ArchivePasswords.forget(archive)

            // Extraction without a password fails clearly; with one it works.
            val noPw = runCatching { extract(archive, root.resolve("enc0")) }.exceptionOrNull()
            assertEquals(FsError.AUTH, (noPw as FsException).error)
            val ctx = extract(archive, root.resolve("enc"), password = "s3cret")
            assertTrue(ctx.results.toString(), ctx.results.all { it.outcome == ItemOutcome.DONE })
            checkExtracted(root.resolve("enc"), timeSlack = 2000)
            // A job whose password reference is gone (app restarted) fails with a clear message.
            val lost = runCatching {
                runBlocking { ExtractJob.run(ExtractJob.spec(archiveRootOf(archive), null, root.resolve("enc").loc(), "y", "missing-ref"), FakeJobContext()) }
            }.exceptionOrNull()
            assertTrue(lost!!.message!!.contains("restarted"))
        }
    }

    @Test fun limitsAreEnforced() {
        val archive = create(ArchiveFormat.TAR, "l.tar")
        val byCount = runCatching { extract(archive, root.resolve("lim1"), maxEntries = 3) }.exceptionOrNull()
        assertEquals(FsError.INVALID, (byCount as FsException).error)
        assertTrue(byCount.message!!.contains("items"))
        val bySize = runCatching { extract(archive, root.resolve("lim2"), maxBytes = 100_000) }.exceptionOrNull()
        assertEquals(FsError.INVALID, (bySize as FsException).error)
        assertFalse(Files.exists(root.resolve("lim2/x/src/sub/b.bin")))
    }

    @Test fun expansionBeyondDeclaredSizesIsStopped() {
        // The same name twice: the listing (and so the up-front check) sees one copy, extraction writes both.
        val tar = root.resolve("dup.tar")
        val block = ByteArray(60_000) { 7 }
        TarFixtures.write(tar) { t ->
            repeat(2) { t.file("big.bin", block) }
        }
        val ok = runCatching { extract(tar.loc(), root.resolve("dup"), maxBytes = 100_000) }.exceptionOrNull()
        assertTrue(ok is FsException && ok.error == FsError.INVALID && ok.message!!.contains("Stopped"))
        assertFalse(Files.list(root.resolve("dup/x")).anyMatch { it.fileName.toString().startsWith(".fxpart") })
    }

    @Test fun unsafeMembersAreNeverWrittenOutside() {
        val tar = root.resolve("evil.tar")
        TarFixtures.write(tar) { t ->
            t.file("../escape.txt", "x".toByteArray())
            t.file("/abs.txt", "x".toByteArray())
            t.file("ok.txt", "fine".toByteArray())
            t.dir("sub/")
            t.symlink("esc", "../../outside")
            t.symlink("abslink", "/etc/passwd")
            t.symlink("inlink", "sub")
            t.file("inlink/through.txt", "x".toByteArray())
            t.fifo("pipe")
            t.chr("tty")
        }
        val rootLoc = archiveRootOf(tar.loc())
        assertEquals(setOf("ok.txt", "sub", "esc", "abslink", "inlink", "pipe", "tty"), ArchiveFileSystem.list(rootLoc).entries.map { it.name }.toSet())
        assertNotNull(ArchiveFileSystem.list(rootLoc).note)

        val dest = root.resolve("safe")
        val ctx = extract(tar.loc(), dest)
        val x = dest.resolve("x")
        assertEquals("fine", Files.readString(x.resolve("ok.txt")))
        assertFalse(Files.exists(dest.resolve("escape.txt")))
        assertFalse(Files.exists(root.resolve("escape.txt")))
        assertFalse(Files.exists(x.resolve("abs.txt")))
        assertFalse(Files.exists(x.resolve("esc"), LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.exists(x.resolve("abslink"), LinkOption.NOFOLLOW_LINKS))
        assertTrue(Files.isSymbolicLink(x.resolve("inlink")))
        assertFalse(Files.exists(x.resolve("sub/through.txt")))
        assertFalse(Files.exists(x.resolve("pipe"), LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.exists(x.resolve("tty"), LinkOption.NOFOLLOW_LINKS))
        val leftOut = ctx.results.filter { it.outcome == ItemOutcome.FAILED }.map { it.name }.toSet()
        assertEquals(setOf("../escape.txt", "/abs.txt", "esc", "abslink", "inlink/through.txt", "pipe", "tty"), leftOut)
    }

    @Test fun nonLocalArchivesNeedConsentedCopies() = runBlocking {
        val archive = create(ArchiveFormat.ZIP, "remote.zip")
        val remote = Location.Remote("conn", archive.path)
        val request = ArchiveStaging.needed(archiveRootOf(remote))
        assertNotNull(request)
        assertEquals(Files.size(Paths.get(archive.path)), request!!.sizeBytes)
        val e = runCatching { ArchiveFileSystem.list(archiveRootOf(remote)) }.exceptionOrNull()
        assertEquals(request, ArchiveErrors.stagingNeeded(e!!))
        ArchiveStaging.stage(request)
        assertNull(ArchiveStaging.needed(archiveRootOf(remote)))
        assertEquals(listOf("src"), ArchiveFileSystem.list(archiveRootOf(remote)).entries.map { it.name })

        // Archive inside an archive: opened only explicitly, through its own copy.
        val outer = root.resolve("outer.zip")
        org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream(outer.toFile()).use { z ->
            z.putArchiveEntry(org.apache.commons.compress.archivers.zip.ZipArchiveEntry("inner/remote.zip"))
            Files.newInputStream(Paths.get(archive.path)).use { it.copyTo(z) }
            z.closeArchiveEntry()
        }
        val inner = archiveRootOf(Location.Archive(outer.loc(), "inner/remote.zip"))
        val innerRequest = ArchiveStaging.needed(inner)!!
        assertEquals(Location.Archive(outer.loc(), "inner/remote.zip"), innerRequest.container)
        ArchiveStaging.stage(innerRequest)
        assertEquals(listOf("src"), ArchiveFileSystem.list(inner).entries.map { it.name })
        assertEquals("hello", ArchiveFileSystem.openInput(Location.Archive(inner.container, "src/a.txt")).use { String(it.readBytes()) })
    }
}
