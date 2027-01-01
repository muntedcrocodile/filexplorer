// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.Base64

class ArchiveCredentialTest {
    @Test fun expiryReplacementAndBorrowerCleanup() {
        val cache = PasswordCache<String>()
        cache.put("archive", "one".toCharArray(), "tab")
        val copy = cache.borrow("archive")!!
        cache.put("archive", "two".toCharArray(), "other")
        assertEquals("one", String(copy))
        runCatching { copy.usePassword { error("read failed") } }
        assertTrue(copy.all { it.code == 0 })
        cache.release("tab")
        assertEquals("two", String(cache.borrow("archive")!!))
        cache.release("other")
        assertNull(cache.borrow("archive"))
        val expired = PasswordCache<String>(0)
        expired.put("job", "pw".toCharArray())
        assertNull(expired.borrow("job"))
    }

    @Test fun retryReadsZip4j2116AesWithNonAsciiPassword() = runBlocking {
        val path = TestEnv.init().resolve("old.zip")
        // Produced with 2.11.6 ZipOutputStream, AES and the UTF-8 password below.
        Files.write(path, Base64.getDecoder().decode(
            "UEsDBDMACQhjAAAAIQAAAAAAAAAAAAAAAAAFAAsAYS50eHQBmQcAAgBBRQMIACTLmPdB2HF71NwV3W0yi9sJBDnNVIvY8NZnpBBGj0ov4VBLBwgAAAAAIQAAAAMAAABQSwECMwMzAAkIYwAAACEAAAAAACEAAAADAAAABQALAAAAAAAAAAAApIEAAAAAYS50eHQBmQcAAgBBRQMIAFBLBQYAAAAAAQABAD4AAABfAAAAAAA="
        ))
        fun read() = ArchiveFileSystem.openInput(Location.Archive(path.loc(), "a.txt")).use { String(it.readBytes()) }
        val request = ArchiveErrors.passwordNeeded(runCatching { read() }.exceptionOrNull()!!)!!
        val password = "päss密".toCharArray()
        password.usePassword { ArchivePasswords.set(request.container, it!!, "tab") }
        assertEquals("old", ArchivePasswords.withTab("tab") { read() })
        assertTrue(password.all { it.code == 0 })
        ArchivePasswords.closeTab("tab")
        assertNotNull(ArchiveErrors.passwordNeeded(runCatching { read() }.exceptionOrNull()!!))
    }

    @Test fun legacyAndUnicodeExtraNames() = runBlocking {
        for (unicode in listOf(false, true)) {
            val root = TestEnv.init()
            val path = root.resolve("names.zip")
            val name = if (unicode) "résumé密" else "résumé"
            ZipArchiveOutputStream(path.toFile()).use {
                it.setEncoding("IBM437")
                it.setUseLanguageEncodingFlag(false)
                if (unicode) it.setCreateUnicodeExtraFields(ZipArchiveOutputStream.UnicodeExtraFieldPolicy.ALWAYS)
                it.putArchiveEntry(ZipArchiveEntry(name))
                it.write(42)
                it.closeArchiveEntry()
            }
            val member = ArchiveFileSystem.list(archiveRootOf(path.loc())).entries.single()
            assertEquals(name, member.name)
            assertEquals(42, ArchiveFileSystem.openInput(member.location).use { it.read() })
            ExtractJob.run(ExtractJob.spec(path.loc(), null, root.loc(), null, null), FakeJobContext())
            assertEquals(42, Files.readAllBytes(root.resolve(name)).single().toInt())
        }
    }

    @Test fun encryptedDuplicatesAreReadByOffset() = runBlocking {
        val root = TestEnv.init()
        val path = root.resolve("duplicates.zip")
        val pw = "päss密".toCharArray()
        net.lingala.zip4j.io.outputstream.ZipOutputStream(Files.newOutputStream(path), pw).use { out ->
            for (value in listOf(1, 2)) {
                out.putNextEntry(net.lingala.zip4j.model.ZipParameters().apply {
                    fileNameInZip = "same"
                    isEncryptFiles = true
                    encryptionMethod = net.lingala.zip4j.model.enums.EncryptionMethod.AES
                })
                out.write(byteArrayOf(value.toByte()))
                out.closeEntry()
            }
        }
        val values = ArrayList<Int>()
        ArchiveReader.open(path.toFile(), ArchiveFormat.ZIP, path.loc(), pw).use { reader ->
            reader.forEach { _, open -> values.add(open().use { it.readBytes().single().toInt() }) }
        }
        assertEquals(listOf(1, 2), values)
    }

    /** The names are listed without the password, so copying the inner archive is the first read that needs it. */
    @Test fun anArchiveInALockedZipIsCopiedWithTheTabsPassword() = runBlocking {
        val root = TestEnv.init()
        val note = Files.writeString(root.resolve("note.txt"), "inner")
        CreateJob.run(CreateJob.spec(listOf(note.loc()), root.loc(), "inner.zip", ArchiveFormat.ZIP, null), FakeJobContext())
        val ref = ArchivePasswords.remember("secret".toCharArray())
        CreateJob.run(CreateJob.spec(listOf(root.resolve("inner.zip").loc()), root.loc(), "outer.zip", ArchiveFormat.ZIP, ref), FakeJobContext())
        val outer = root.resolve("outer.zip").loc()
        val inner = archiveRootOf(Location.Archive(outer, "inner.zip"))
        suspend fun <T> inTab(block: () -> T) = ArchivePasswords.withTab("locked-tab") { block() }
        val request = inTab {
            assertEquals("inner.zip", ArchiveFileSystem.list(archiveRootOf(outer)).entries.single().name)
            ArchiveStaging.needed(inner)!!
        }
        suspend fun copy() = ArchivePasswords.withTab("locked-tab") { runCatching { ArchiveStaging.stage(request) }.exceptionOrNull() }
        val missing = ArchiveErrors.passwordNeeded(copy()!!)!!
        assertEquals(outer to false, missing.container to missing.wrongPassword)
        ArchivePasswords.set(missing.container, "wrong".toCharArray(), "locked-tab")
        assertTrue(ArchiveErrors.passwordNeeded(copy()!!)!!.wrongPassword)
        ArchivePasswords.set(missing.container, "secret".toCharArray(), "locked-tab")
        assertNull(copy())
        assertEquals("note.txt", inTab { ArchiveFileSystem.list(inner).entries.single().name })
        ArchiveStaging.clear()
        ArchivePasswords.closeTab("locked-tab")
    }

    @Test fun newEncryptedArchiveIsReadableByZip4j() = runBlocking {
        val root = TestEnv.init()
        val source = Files.writeString(root.resolve("file"), "content")
        val password = "päss密".toCharArray()
        val ref = ArchivePasswords.remember(password)
        val ctx = FakeJobContext()
        val spec = CreateJob.spec(listOf(source.loc()), root.loc(), "created.zip", ArchiveFormat.ZIP, ref)
        CreateJob.run(spec, ctx)
        CreateJob.onTerminal(spec)
        assertNull(ArchivePasswords.byRef(ref))
        assertFalse(ctx.state.toString().contains(String(password)))
        net.lingala.zip4j.ZipFile(root.resolve("created.zip").toFile(), password).use { zip ->
            val header = zip.fileHeaders.single()
            assertTrue(header.isEncrypted)
            assertEquals("content", zip.getInputStream(header).use { String(it.readBytes()) })
        }
    }

    private fun <T> afterTabExpiry(block: (advance: () -> Unit) -> T): T {
        val previous = PasswordCache.clock
        var offset = 0L
        PasswordCache.clock = { previous() + offset }
        try {
            return block { offset += 10 * 60_000L }
        } finally {
            PasswordCache.clock = previous
        }
    }

    private fun readable(zip: java.nio.file.Path, password: CharArray) =
        net.lingala.zip4j.ZipFile(zip.toFile(), password).use { z ->
            z.getInputStream(z.fileHeaders.single()).use { String(it.readBytes()) }
        }

    @Test fun queuedJobAdmittedAfterTabExpiryStillHasItsPassword() = runBlocking {
        val root = TestEnv.init()
        val source = Files.writeString(root.resolve("file"), "content")
        val ref = ArchivePasswords.remember("pw".toCharArray())
        val spec = CreateJob.spec(listOf(source.loc()), root.loc(), "late.zip", ArchiveFormat.ZIP, ref)
        afterTabExpiry { advance ->
            ArchivePasswords.set(source.loc(), "tab".toCharArray(), "expiring")
            advance()
            // The same clock expires tab entries.
            assertNull(runBlocking { ArchivePasswords.withTab("expiring") { ArchivePasswords.get(source.loc()) } })
            runBlocking { CreateJob.run(spec, FakeJobContext()) }
        }
        CreateJob.onTerminal(spec)
        assertNull(ArchivePasswords.byRef(ref))
        assertEquals("content", readable(root.resolve("late.zip"), "pw".toCharArray()))
    }

    @Test fun jobResumedAfterTabExpiryStillHasItsPassword() = runBlocking {
        val root = TestEnv.init()
        val source = Files.writeString(root.resolve("file"), "content")
        val ref = ArchivePasswords.remember("pw".toCharArray())
        val spec = CreateJob.spec(listOf(source.loc()), root.loc(), "resumed.zip", ArchiveFormat.ZIP, ref)
        val first = FakeJobContext()
        // A foreground-service timeout interrupts the worker after its password lookup.
        val interrupted = runCatching {
            CreateJob.run(spec, object : dev.muntedcrocodile.filexplorer.jobs.JobContext by first {
                override suspend fun checkpoint() = throw kotlinx.coroutines.CancellationException("Timeout")
            })
        }.exceptionOrNull()
        assertTrue(interrupted is kotlinx.coroutines.CancellationException)
        afterTabExpiry { advance ->
            advance()
            runBlocking {
                CreateJob.run(spec, FakeJobContext(recovered = true, state = org.json.JSONObject(first.state.toString())))
            }
        }
        CreateJob.onTerminal(spec)
        assertEquals("content", readable(root.resolve("resumed.zip"), "pw".toCharArray()))
    }
}
