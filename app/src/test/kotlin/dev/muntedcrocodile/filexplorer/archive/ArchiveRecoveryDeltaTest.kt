// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.Transfer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ArchiveRecoveryDeltaTest {
    private val root = TestEnv.init()
    private val out = Files.createDirectory(root.resolve("out"))
    private val archive = root.resolve("source.tar")

    @Test fun failedLinkCreationAndFinalCheckRemoveOwnedStages() {
        for (early in listOf(true, false)) {
            val ctx = FakeJobContext()
            val publication = ArchivePublication(ArchiveDestination(out.loc(), ctx), ctx)
            var created = false
            val failure = assertThrows(FsException::class.java) {
                publication.link("", "link", null, 0, verify = {
                    if (created) throw FsException(FsError.IO, "Final check failed")
                }, validateStage = { it.type == EntryType.SYMLINK && it.linkTarget == "target" }) { dir, temp ->
                    JavaIoFileSystem.createSymlink(dir, temp, "target")
                    created = true
                    if (early) throw FsException(FsError.IO, "Lost acknowledgement")
                }
            }
            assertEquals(FsError.IO, failure.error)
            assertTrue(created)
            assertTrue(out.toFile().list()!!.isEmpty())
            assertNull(publication.pending)
        }
    }

    @Test fun failedLinkCheckNamesSubstitutedStageWithoutDeletingIt() {
        val ctx = FakeJobContext()
        val publication = ArchivePublication(ArchiveDestination(out.loc(), ctx), ctx)
        var stage: Path? = null
        assertThrows(FsException::class.java) {
            publication.link("", "link", null, 0, verify = {
                stage?.let {
                    Files.move(it, root.resolve("held"))
                    Files.createSymbolicLink(it, Path.of("other"))
                    throw FsException(FsError.IO, "Final check failed")
                }
            }, validateStage = { it.linkTarget == "target" }) { dir, temp ->
                JavaIoFileSystem.createSymlink(dir, temp, "target")
                stage = out.resolve(temp)
            }
        }
        val temp = publication.pending!!.getString("temp")
        assertEquals("other", Files.readSymbolicLink(out.resolve(temp)).toString())
        assertTrue(ctx.results.any { it.name == temp && it.outcome == ItemOutcome.FAILED })
        assertFalse(Files.exists(out.resolve("link"), LinkOption.NOFOLLOW_LINKS))
    }

    @Test fun refusedLinkReplacementCleansStageAndKeepsApprovedFile() {
        val target = Files.writeString(out.resolve("link"), "original")
        val ctx = FakeJobContext()
        val publication = ArchivePublication(ArchiveDestination(out.loc(), ctx), ctx)
        var checks = 0
        assertThrows(FsException::class.java) {
            publication.link("", "link", JavaIoFileSystem.stat(target.loc()), 0, verify = {
                if (++checks == 2) throw FsException(FsError.IO, "Target disappeared")
            }, validateStage = { it.linkTarget == "target" }) { dir, temp ->
                JavaIoFileSystem.createSymlink(dir, temp, "target")
            }
        }
        assertEquals("original", Files.readString(target))
        assertEquals(listOf("link"), out.toFile().list()!!.toList())
        assertNull(publication.pending)
    }

    private fun changeBytesOnly(file: Path) {
        val before = JavaIoFileSystem.stat(file.loc())
        val stamp = Files.getLastModifiedTime(file)
        val bytes = Files.readAllBytes(file)
        bytes[0] = bytes[0].inc()
        Files.write(file, bytes)
        Files.setLastModifiedTime(file, stamp)
        assertTrue(before.receipt().matches(JavaIoFileSystem.stat(file.loc())))
    }

    @Test fun recoveredExtractionRejectsSameMetadataDifferentBytes() = runBlocking {
        TarFixtures.write(archive) { it.file("file", "content".toByteArray()) }
        val spec = ExtractJob.spec(archive.loc(), null, out.loc(), null, null)
        val first = FakeJobContext()
        ExtractJob.run(spec, first)
        changeBytesOnly(out.resolve("file"))
        val resumed = FakeJobContext(recovered = true, state = JSONObject(first.state.toString()))
        val failure = runCatching { ExtractJob.run(spec, resumed) }.exceptionOrNull()
        assertEquals(FsError.EXISTS, (failure as FsException).error)
        assertTrue(resumed.results.none { it.outcome == ItemOutcome.DONE })
    }

    @Test fun recoveredCreationRejectsSameMetadataDifferentBytes() = runBlocking {
        val file = Files.writeString(root.resolve("file"), "data")
        val spec = CreateJob.spec(listOf(file.loc()), out.loc(), "saved.zip", ArchiveFormat.ZIP, null)
        val first = FakeJobContext()
        CreateJob.run(spec, first)
        changeBytesOnly(out.resolve("saved.zip"))
        val resumed = FakeJobContext(recovered = true, state = JSONObject(first.state.toString()))
        val failure = runCatching { CreateJob.run(spec, resumed) }.exceptionOrNull()
        assertEquals(FsError.EXISTS, (failure as FsException).error)
        assertTrue(resumed.results.isEmpty())
    }

    @Test fun recoveredExclusiveLocalCopyUsesNewInodeAndStageDigest() = runBlocking {
        TarFixtures.write(archive) { it.file("file", "content".toByteArray()) }
        val first = FakeJobContext()
        FileSystems.register(object : FileSystem by JavaIoFileSystem {
            override fun handles(location: Location) = location == out.loc()
            override fun capabilities(location: Location) = JavaIoFileSystem.capabilities(location).copy(publishByCopy = true)
            override fun publishNoReplace(staged: Location, newName: String, onCreated: (Entry) -> Unit): Location {
                val dest = createFile(out.loc(), newName)
                onCreated(stat(dest))
                val intent = first.state.getJSONObject("pending")
                assertTrue(intent.getJSONObject("created").identifies(stat(dest)))
                assertNotEquals(stat(staged).inode, stat(dest).inode)
                openInput(staged).use { input -> openOutput(dest).use { input.copyTo(it) } }
                delete(staged)
                throw FsException(FsError.IO, "Lost publication acknowledgement")
            }
        })
        val spec = ExtractJob.spec(archive.loc(), null, out.loc(), null, null)
        val failure = runCatching { ExtractJob.run(spec, first) }.exceptionOrNull()
        assertEquals(FsError.IO, (failure as FsException).error)
        val resumed = FakeJobContext(recovered = true, state = JSONObject(first.state.toString()))
        ExtractJob.run(spec, resumed)
        assertEquals(ItemOutcome.DONE, resumed.results.single().outcome)
        assertEquals("content", Files.readString(out.resolve("file")))
        assertTrue(resumed.conflicts.isEmpty())
    }

    @Test fun remoteMoveRequiresPinnedReceiptAndDigest() {
        val file = Files.writeString(out.resolve("file"), "content")
        val remote = Location.Remote("server", file.toString())
        var tag = "\"published\""
        val fs = object : FileSystem by JavaIoFileSystem {
            override fun handles(location: Location) = location == out.loc()
            override fun stat(location: Location) = if (location == remote) {
                JavaIoFileSystem.stat(file.loc()).copy(location = remote, inode = null, device = null, etag = tag)
            } else JavaIoFileSystem.stat(location)
            override fun openInput(location: Location, offset: Long) = JavaIoFileSystem.openInput(file.loc(), offset)
        }
        FileSystems.register(fs)
        val ctx = FakeJobContext()
        val publication = ArchivePublication(ArchiveDestination(out.loc(), ctx), ctx)
        ctx.state.put("pending", JSONObject().put("destination", remote.toJson()).put("name", "file"))
        val sealed = JSONObject().put("length", 7)
            .put("sha256", Transfer.hex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))))
        assertFalse(publication.proves(sealed, fs.stat(remote), moved = true))
        ctx.state.getJSONObject("pending").put("created", fs.stat(remote).receipt())
        assertTrue(publication.proves(sealed, fs.stat(remote), moved = true))
        tag = "\"changed\""
        assertFalse(publication.proves(sealed, fs.stat(remote), moved = true))
        tag = "\"published\""
        changeBytesOnly(file)
        assertFalse(publication.proves(sealed, fs.stat(remote), moved = true))
    }

    @Test fun malformedPaxFailsBeforeSparseMapParsing() {
        val sparse = "22 GNU.sparse.major=1\n"
        for (bad in listOf("invalid\n", "0 a=b\n", "+7 a=b\n", "999 a=b\n", "6 a=b!", "6 a-b\n", "5 =b\n", "6 a=b\n\n")) {
            val payload = (bad + sparse).toByteArray()
            TarArchiveOutputStream(Files.newOutputStream(archive)).use {
                it.putArchiveEntry(TarArchiveEntry("PaxHeaders/file", TarConstants.LF_PAX_EXTENDED_HEADER_LC)
                    .apply { size = payload.size.toLong() })
                it.write(payload)
                it.closeArchiveEntry()
                it.putArchiveEntry(TarArchiveEntry("file"))
                it.closeArchiveEntry()
            }
            ArchiveFileSystem.invalidate(archive.loc())
            val error = assertThrows(FsException::class.java) { ArchiveFileSystem.info(archive.loc()) }
            assertEquals(FsError.INVALID, error.error)
            assertTrue(error.message, error.message.orEmpty().contains("Malformed PAX"))
        }
    }

    @Test fun extractionWithPasswordDoesNotReopenSevenZForHeaderProbe() {
        val file = root.resolve("headers.7z")
        SevenZOutputFile(file.toFile()).use {
            it.putArchiveEntry(SevenZArchiveEntry().apply { name = "file" })
            it.write(1)
            it.closeArchiveEntry()
        }
        fun checks(password: CharArray?): Int {
            var count = 0
            val bound = ArchiveStaging.resolve(file.loc()).use { it.generation }
            val resolved = ArchiveStaging.Resolved(file.toFile(), bound.source, bound, { count++ }) {}
            resolved.use { ArchiveFileSystem.index(file.loc(), password, ArchiveBudget(), it) }
            return count
        }
        val baseline = checks(null)
        assertTrue(baseline > 0)
        assertEquals(baseline, checks("password".toCharArray()))
    }
}
