// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class ArchiveStagingTest {
    @Test fun concurrentCopiesShareOneGenerationAndValidateConsent() = runBlocking {
        val root = TestEnv.init()
        val source = Files.write(root.resolve("source"), ByteArray(1024))
        val remote = Location.Remote("conn", source.toString())
        val request = ArchiveStaging.needed(remote)!!
        val copies = List(4) { async(Dispatchers.IO) { ArchiveStaging.stage(request) } }.awaitAll()
        assertEquals(1, copies.distinct().size)
        assertEquals(1024L, ArchiveStaging.usedBytes())
        ArchiveStaging.init(root.resolve("staging").toFile())
        assertNull(ArchiveStaging.needed(remote))
        Files.write(source, ByteArray(2048))
        assertTrue(runCatching { ArchiveStaging.stage(request) }.exceptionOrNull() is FsException)
        val next = ArchiveStaging.stage(ArchiveStaging.needed(remote)!!)
        assertNotEquals(copies.first(), next)
        ArchiveStaging.clear()
        assertEquals(0L, ArchiveStaging.usedBytes())
    }

    @Test fun quotaAndClearDuringCopy() = runBlocking {
        val root = TestEnv.init()
        val source = Files.write(root.resolve("source"), ByteArray(1024))
        val request = ArchiveStaging.needed(Location.Remote("conn", source.toString()))!!
        val previous = ArchiveStaging.budgetBytes
        try {
            ArchiveStaging.budgetBytes = 1023
            assertTrue(runCatching { ArchiveStaging.stage(request) }.exceptionOrNull() is FsException)
            assertTrue(runCatching { ArchiveStaging.spool(ByteArray(1024).inputStream()) {} }.exceptionOrNull() is FsException)
            ArchiveStaging.budgetBytes = 2048
            assertTrue(runCatching { ArchiveStaging.stage(request) { _, _ -> ArchiveStaging.clear() } }.exceptionOrNull() is FsException)
            val first = ArchiveStaging.spool(ByteArray(1024).inputStream()) {}
            val second = ArchiveStaging.spool(ByteArray(1024).inputStream()) {}
            assertNotEquals(first, second)
            assertTrue(runCatching { ArchiveStaging.stage(request) }.exceptionOrNull() is FsException)
            ArchiveStaging.discard(first)
            ArchiveStaging.discard(second)
            assertEquals(0L, ArchiveStaging.usedBytes())
            assertTrue(root.resolve("staging").toFile().list()!!.isEmpty())
        } finally {
            ArchiveStaging.budgetBytes = previous
        }
    }

    /** Each piece costs a look at the whole cache. A decoder returns about 512 bytes at a time. */
    @Test fun smallPiecesAreCollectedAndCancelStopsBetweenThem() = runBlocking {
        TestEnv.init()
        val content = ByteArray(1 shl 20).also { java.util.Random(1).nextBytes(it) }
        var reads = 0
        var afterRead = {}
        fun pieces() = object : java.io.FilterInputStream(content.inputStream()) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                reads++
                return super.read(b, off, minOf(len, 512)).also { afterRead() }
            }
        }
        var checks = 0
        val file = ArchiveStaging.spool(pieces()) { checks++ }
        org.junit.Assert.assertArrayEquals(content, file.readBytes())
        ArchiveStaging.discard(file)
        assertTrue("$checks checks for $reads reads", reads > 2000 && checks < 200)
        reads = 0
        val job = launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) { ArchiveStaging.spool(pieces()) {} }
        afterRead = { if (reads == 3) job.cancel() }
        job.join()
        assertEquals(3, reads)
        assertEquals(0L, ArchiveStaging.usedBytes())
    }

    @Test fun restagingAnUnchangedOuterCopyKeepsNestedCopies() = runBlocking {
        val root = TestEnv.init()
        val nested = root.resolve("inner.tar")
        TarFixtures.write(nested) { it.file("note.txt", "inner".toByteArray()) }
        val zip = root.resolve("outer.zip")
        java.util.zip.ZipOutputStream(Files.newOutputStream(zip)).use {
            it.putNextEntry(java.util.zip.ZipEntry("inner.tar"))
            it.write(Files.readAllBytes(nested))
            it.closeEntry()
        }
        val outer = Location.Remote("conn", zip.toString())
        val inner = Location.Archive(outer, "inner.tar")
        val member = Location.Archive(inner, "note.txt")
        ArchiveStaging.stage(ArchiveStaging.needed(outer)!!)
        ArchiveStaging.stage(ArchiveStaging.needed(member)!!)
        assertNull(ArchiveStaging.needed(member))
        // Drop only the outer copy, as eviction would, then copy the same bytes again.
        val staging = root.resolve("staging").toFile()
        staging.listFiles()!!.single {
            org.json.JSONObject(java.io.File(it, "meta").readText()).getJSONObject("container").toString() == outer.toJson().toString()
        }.deleteRecursively()
        ArchiveStaging.init(staging)
        ArchiveStaging.stage(ArchiveStaging.needed(outer)!!)
        assertNull(ArchiveStaging.needed(member))
        assertEquals("inner", ArchiveFileSystem.openInput(member).use { String(it.readBytes()) })
        ArchiveStaging.clear()
    }

    @Test fun jobConsentDoesNotAuthorizeAnotherContainer() = runBlocking {
        val root = TestEnv.init()
        val first = Location.Remote("conn", Files.write(root.resolve("first"), ByteArray(1)).toString())
        val second = Location.Remote("conn", Files.write(root.resolve("second"), ByteArray(1)).toString())
        val spec = ExtractJob.spec(second, null, root.loc(), null, null, copyRequest = ArchiveStaging.needed(first))
        val error = runCatching { ExtractJob.run(spec, FakeJobContext()) }.exceptionOrNull()!!
        assertEquals(second, ArchiveErrors.stagingNeeded(error)?.container)
        assertEquals(0L, ArchiveStaging.usedBytes())
    }

    /** Like SFTP or SMB: no inode, device or strong validator, so copies belong to their owner. */
    private fun weakRemote(file: java.nio.file.Path): Location.Remote {
        val remote = Location.Remote(java.util.UUID.randomUUID().toString(), file.toString())
        FileSystems.register(object : FileSystem by FakeProviderFileSystem {
            override fun handles(location: Location) = location == remote
            override fun stat(location: Location) = FakeProviderFileSystem.stat(location).copy(inode = null, device = null)
        })
        return remote
    }

    private fun outerZip(root: java.nio.file.Path): java.nio.file.Path {
        val nested = root.resolve("inner.tar")
        TarFixtures.write(nested) { it.file("note.txt", "inner".toByteArray()) }
        val zip = root.resolve("outer.zip")
        java.util.zip.ZipOutputStream(Files.newOutputStream(zip)).use {
            it.putNextEntry(java.util.zip.ZipEntry("inner.tar"))
            it.write(Files.readAllBytes(nested))
            it.closeEntry()
        }
        return zip
    }

    @Test fun nestedArchiveOnWeakStorageExtractsWithEachApprovedCopy() = runBlocking {
        val root = TestEnv.init()
        val outer = weakRemote(outerZip(root))
        val inner = Location.Archive(outer, "inner.tar")
        val archive = Location.Archive(inner, "")
        // The extract dialog approves and makes the outer copy in the tab, then names the inner one.
        val (outerCopy, innerCopy) = ArchivePasswords.withTab("extract-tab") {
            val first = ArchiveStaging.needed(archive)!!
            assertEquals(outer, first.container)
            ArchiveStaging.stage(first)
            val second = ArchiveStaging.needed(archive)!!
            assertEquals(inner, second.container)
            first to second
        }
        val staged = ArchiveStaging.usedBytes()

        // One consent cannot cover the chain: the job pauses for approval without copying.
        val single = ExtractJob.spec(archive, null, root.loc(), "single", null, copyRequest = innerCopy)
        val paused = runCatching { ExtractJob.run(single, FakeJobContext(id = "single-consent")) }.exceptionOrNull()!!
        assertTrue(generateSequence(paused) { it.cause }.any { it is dev.muntedcrocodile.filexplorer.jobs.ConfirmableCheckpoint })
        assertEquals(outer, ArchiveErrors.stagingNeeded(paused)?.container)
        assertEquals(staged, ArchiveStaging.usedBytes())

        val spec = ExtractJob.spec(archive, null, root.loc(), "out", null, copyRequest = innerCopy, copyRequests = listOf(outerCopy))
        val ctx = FakeJobContext(id = "chain-consent")
        ExtractJob.run(spec, ctx)
        assertEquals("inner", Files.readString(root.resolve("out/note.txt")))
        val used = ctx.state.getJSONObject("copiesUsed")
        assertTrue(used.has(outer.toJson().toString()) && used.has(inner.toJson().toString()))
        ArchiveStaging.clear()
        ArchivePasswords.closeTab("extract-tab")
    }

    @Test fun singleConsentRecordFromBeforeNestedConsentsStillResumes() = runBlocking {
        val root = TestEnv.init()
        val remote = weakRemote(root.resolve("outer.zip").also {
            java.util.zip.ZipOutputStream(Files.newOutputStream(it)).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("note.txt"))
                zip.write("weak".toByteArray())
                zip.closeEntry()
            }
        })
        val spec = ExtractJob.spec(remote, null, root.loc(), "out", null, copyRequest = ArchiveStaging.needed(remote))
        assertFalse(spec.has("copyConsents"))
        val state = org.json.JSONObject()
        ExtractJob.run(spec, FakeJobContext(id = "legacy-job", state = state))
        assertEquals("weak", Files.readString(root.resolve("out/note.txt")))
        // Rewrite the state as a record saved before per-container use tracking.
        val used = state.remove("copiesUsed") as org.json.JSONObject
        state.put("copyUsed", used.getString(remote.toJson().toString()))
        val resumed = FakeJobContext(id = "legacy-job", recovered = true, state = state)
        ExtractJob.run(spec, resumed)
        assertEquals(1, resumed.results.size)
        ArchiveStaging.clear()
    }
}
