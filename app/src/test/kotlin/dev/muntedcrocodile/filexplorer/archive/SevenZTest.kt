// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.Date

/** Builds hostile or unusual TAR fixtures. */
object TarFixtures {
    class Builder(private val out: TarArchiveOutputStream) {
        fun file(name: String, data: ByteArray, modified: Date? = null) {
            out.putArchiveEntry(TarArchiveEntry(name, true).apply {
                size = data.size.toLong(); mode = 0x81a4
                if (modified != null) modTime = modified
            })
            out.write(data)
            out.closeArchiveEntry()
        }
        fun dir(name: String) { out.putArchiveEntry(TarArchiveEntry(name, true)); out.closeArchiveEntry() }
        fun symlink(name: String, target: String) {
            out.putArchiveEntry(TarArchiveEntry(name, TarConstants.LF_SYMLINK, true).apply { linkName = target })
            out.closeArchiveEntry()
        }
        fun fifo(name: String) { out.putArchiveEntry(TarArchiveEntry(name, TarConstants.LF_FIFO, true)); out.closeArchiveEntry() }
        fun chr(name: String) { out.putArchiveEntry(TarArchiveEntry(name, TarConstants.LF_CHR, true)); out.closeArchiveEntry() }
    }

    fun write(path: Path, build: (Builder) -> Unit) {
        TarArchiveOutputStream(Files.newOutputStream(path)).use { t ->
            t.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            build(Builder(t))
            t.finish()
        }
    }
}

class SevenZTest {
    private lateinit var root: Path
    private val mtime = 1_700_000_000_000L

    @Before fun setUp() { root = TestEnv.init() }

    private fun make(name: String, password: String?): Location.Local {
        val f = root.resolve(name).toFile()
        val out = if (password == null) SevenZOutputFile(f) else SevenZOutputFile(f, password.toCharArray())
        out.use { z ->
            z.putArchiveEntry(SevenZArchiveEntry().apply { this.name = "docs"; isDirectory = true; setHasStream(false) })
            z.closeArchiveEntry()
            z.putArchiveEntry(SevenZArchiveEntry().apply { this.name = "docs/readme.txt"; lastModifiedDate = Date(mtime) })
            z.write("seven".toByteArray())
            z.closeArchiveEntry()
            z.putArchiveEntry(SevenZArchiveEntry().apply { this.name = "loose/data.bin"; lastModifiedDate = Date(mtime) })
            z.write(ByteArray(10_000) { (it % 251).toByte() })
            z.closeArchiveEntry()
        }
        return root.resolve(name).loc()
    }

    @Test fun readsPlain7z() {
        val archive = make("plain.7z", null)
        val rootLoc = archiveRootOf(archive)
        assertEquals(setOf("docs", "loose"), ArchiveFileSystem.list(rootLoc).entries.map { it.name }.toSet())
        // "loose" has no own entry: derived from its member.
        val loose = ArchiveFileSystem.stat(Location.Archive(archive, "loose"))
        assertEquals(EntryType.DIRECTORY, loose.type)
        assertTrue("derived" in loose.synthetic)
        val readme = ArchiveFileSystem.stat(Location.Archive(archive, "docs/readme.txt"))
        assertEquals(5L, readme.size)
        assertEquals(mtime, readme.modified)
        assertEquals("seven", ArchiveFileSystem.openInput(readme.location).use { String(it.readBytes()) })
        val ctx = FakeJobContext()
        runBlocking { ExtractJob.run(ExtractJob.spec(rootLoc, null, Files.createDirectories(root.resolve("o")).loc(), null, null), ctx) }
        assertTrue(ctx.results.all { it.outcome == ItemOutcome.DONE })
        assertEquals("seven", Files.readString(root.resolve("o/docs/readme.txt")))
        assertEquals(10_000L, Files.size(root.resolve("o/loose/data.bin")))
        assertEquals(mtime, Files.getLastModifiedTime(root.resolve("o/docs/readme.txt")).toMillis())
    }

    @Test fun readsEncrypted7z() = runBlocking {
        ArchivePasswords.withTab("test") {
            val archive = make("secret.7z", "pw-7z")
            val rootLoc = archiveRootOf(archive)
            val readme = Location.Archive(archive, "docs/readme.txt")
            // Depending on whether names are encrypted, the listing or the content needs the password.
            val first = runCatching {
                ArchiveFileSystem.list(rootLoc)
                ArchiveFileSystem.openInput(readme).use { it.readBytes() }
            }.exceptionOrNull()
            assertEquals(FsError.AUTH, (first as FsException).error)
            assertFalse(ArchiveErrors.passwordNeeded(first)!!.wrongPassword)

            ArchivePasswords.set(archive, "nope".toCharArray())
            ArchiveFileSystem.invalidate(archive)
            val wrong = runCatching {
                ArchiveFileSystem.list(rootLoc)
                ArchiveFileSystem.openInput(readme).use { it.readBytes() }
            }.exceptionOrNull()
            assertNotNull(wrong)
            assertTrue(wrong.toString(), ArchiveErrors.passwordNeeded(wrong!!)!!.wrongPassword)
            assertFalse(ArchiveFileSystem.checkPassword(archive, "nope".toCharArray()))
            assertTrue(ArchiveFileSystem.checkPassword(archive, "pw-7z".toCharArray()))

            ArchivePasswords.set(archive, "pw-7z".toCharArray())
            ArchiveFileSystem.invalidate(archive)
            assertEquals(setOf("docs", "loose"), ArchiveFileSystem.list(rootLoc).entries.map { it.name }.toSet())
            assertTrue(ArchiveFileSystem.info(archive).encrypted)
            assertEquals("seven", ArchiveFileSystem.openInput(readme).use { String(it.readBytes()) })
            ArchivePasswords.forget(archive)
            ArchiveFileSystem.invalidate(archive)

            val ctx = FakeJobContext()
            val ref = ArchivePasswords.remember("pw-7z".toCharArray())
            val spec = ExtractJob.spec(rootLoc, listOf("docs/readme.txt"), Files.createDirectories(root.resolve("e")).loc(), null, ref)
            try { ExtractJob.run(spec, ctx) } finally { ExtractJob.onTerminal(spec) }
            assertEquals("seven", Files.readString(root.resolve("e/readme.txt")))
        }
    }
}
