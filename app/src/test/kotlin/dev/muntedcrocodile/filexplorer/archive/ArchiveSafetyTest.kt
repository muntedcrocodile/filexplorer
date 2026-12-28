// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.PublicationVerifier
import dev.muntedcrocodile.filexplorer.fs.SiblingPublisher
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

class ArchiveSafetyTest {
    private val root = TestEnv.init()
    private val out = Files.createDirectory(root.resolve("out"))
    private val tar = root.resolve("input.tar")
    private val spec = ExtractJob.spec(tar.loc(), null, out.loc(), null, null)

    private fun extract(ctx: JobContext) = runBlocking { ExtractJob.run(spec, ctx) }
    private fun resume(ctx: JobContext) = FakeJobContext(recovered = true, state = JSONObject(ctx.state.toString()))
    private fun archive() = TarFixtures.write(tar) { it.file("file", "new".toByteArray()) }

    @Test fun unprovenFilePromptsAndChangedApprovalIsRefused() {
        archive()
        val file = Files.writeString(out.resolve("file"), "old")
        val ctx = FakeJobContext(recovered = true, onConflict = { _, _ ->
            Files.writeString(file, "changed while deciding")
            ConflictDecision(ConflictChoice.REPLACE)
        })
        assertThrows(FsException::class.java) { extract(ctx) }
        assertEquals(listOf("file"), ctx.conflicts)
        assertEquals("changed while deciding", Files.readString(file))
    }

    @Test fun publicationRefusesRacingNewName() = runBlocking {
        val ctx = FakeJobContext()
        val publication = ArchivePublication(ArchiveDestination(out.loc(), ctx), ctx)
        val failure = runCatching {
            publication.file("", "a", null, 0) {
                it.write(123)
                Files.writeString(out.resolve("a"), "other")
            }
        }.exceptionOrNull()
        assertEquals(FsError.EXISTS, (failure as FsException).error)
        assertEquals("other", Files.readString(out.resolve("a")))
    }

    @Test fun failurePublishingAfterBackupRestoresOriginal() {
        archive()
        val output = Files.writeString(out.resolve("file"), "keep")
        val ctx = FakeJobContext()
        FileSystems.register(object : FileSystem by JavaIoFileSystem {
            override fun handles(location: Location) = location == out.loc()
            override fun replaceRecoverably(
                staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
                verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?,
        beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
            ): Location {
                assertEquals(backupName, ctx.state.getJSONObject("pending").getString("backup"))
                return SiblingPublisher(capabilities(staged), ::stat,
                    move = { entry, name -> rename(entry.location, name) }, remove = { delete(it.location) })
                    .replace(staged, expected, backupName, expectedStage, verifyOriginal, verifyPublished, beforeRollback, onCommitted)
            }
            override fun rename(location: Location, newName: String): Location {
                if (location.name.startsWith(".fxpart-")) throw FsException(FsError.IO, "publish refused")
                return JavaIoFileSystem.rename(location, newName)
            }
        })
        assertEquals(FsError.IO, assertThrows(FsException::class.java) { extract(ctx) }.error)
        assertEquals("keep", Files.readString(output))
        assertFalse(out.toFile().list()!!.any { it.startsWith(".fx-backup-") })
    }

    @Test fun failedCommitSaveKeepsReplacementBackup() {
        archive()
        Files.writeString(out.resolve("file"), "original")
        val base = FakeJobContext()
        // JobQueue's saveState throws when the journal commit fails.
        val ctx = object : JobContext by base {
            override fun saveState(vararg paths: List<String>) = saveState()
            override fun saveState() {
                if (state.optJSONObject("pending")?.has("published") == true) {
                    throw java.util.concurrent.CancellationException("Job checkpoint failed")
                }
            }
        }
        assertThrows(FsException::class.java) { extract(ctx) }
        val backup = ctx.state.getJSONObject("pending").getString("backup")
        assertEquals("original", Files.readString(out.resolve(backup)))
        assertEquals("new", Files.readString(out.resolve("file")))
    }

    @Test fun extractedKeepBothMoveRecoveredWithoutAnotherConflict() {
        archive()
        Files.writeString(out.resolve("file"), "original")
        val first = FakeJobContext(onConflict = { _, _ -> ConflictDecision(ConflictChoice.KEEP_BOTH) })
        var snapshot: JSONObject? = null
        extract(object : JobContext by first {
            override fun saveState(vararg paths: List<String>) = saveState()
            override fun saveState() {
                val pending = state.optJSONObject("pending") ?: return
                if (pending.has("sealed") && !pending.has("published")) snapshot = JSONObject(state.toString())
            }
        })
        val again = FakeJobContext(recovered = true, state = snapshot!!)
        extract(again)
        assertTrue(again.conflicts.isEmpty())
        assertEquals(2, out.toFile().list()!!.size)
        assertEquals("new", Files.readString(out.resolve("file (1)")))
        assertEquals("original", Files.readString(out.resolve("file")))
    }

    @Test fun selectedLaterMemberStillChargesSkippedPayload() {
        TarFixtures.write(tar) { it.file("skip", ByteArray(8192)); it.file("selected", byteArrayOf(1)) }
        val gzip = root.resolve("skip.tgz")
        GZIPOutputStream(Files.newOutputStream(gzip)).use { Files.copy(tar, it) }
        val selected = ExtractJob.spec(gzip.loc(), listOf("selected"), out.loc(), null, null, maxBytes = 1024)
        assertEquals(FsError.INVALID, assertThrows(FsException::class.java) {
            runBlocking { ExtractJob.run(selected, FakeJobContext()) }
        }.error)
        assertFalse(Files.exists(out.resolve("selected")))
    }

    @Test fun changedContainerAndChangedOutputStopResume() {
        archive()
        val ctx = FakeJobContext()
        extract(ctx)
        extract(resume(ctx))
        val missing = resume(ctx)
        missing.state.getJSONObject("receipts").remove("0")
        assertEquals(FsError.EXISTS, assertThrows(FsException::class.java) { extract(missing) }.error)
        Files.move(out.resolve("file"), root.resolve("published"))
        Files.writeString(out.resolve("file"), "new")
        assertEquals(FsError.EXISTS, assertThrows(FsException::class.java) { extract(resume(ctx)) }.error)
        Files.move(tar, root.resolve("original"))
        archive()
        assertTrue(assertThrows(FsException::class.java) { extract(resume(ctx)) }.message!!.contains("Archive changed"))
    }

    @Test fun existingAndSwappedDirectoriesAndCancelledSegments() {
        val outside = Files.createDirectory(root.resolve("outside"))
        Files.createSymbolicLink(out.resolve("escape"), outside)
        Files.writeString(out.resolve("file"), "old")
        TarFixtures.write(tar) {
            it.file("escape/file", "bad".toByteArray())
            it.symlink("link", "escape/../file")
            it.symlink("link2", "escape")
        }
        val ctx = FakeJobContext()
        extract(ctx)
        assertEquals(setOf("escape/file", "link", "link2"),
            ctx.results.filter { it.outcome == ItemOutcome.FAILED }.map { it.name }.toSet())
        assertTrue(outside.toFile().list()!!.isEmpty())
        assertFalse(Files.isSymbolicLink(out.resolve("link")))

        val sub = Files.createDirectory(out.resolve("sub"))
        Files.writeString(sub.resolve("a"), "first")
        TarFixtures.write(tar) { it.file("sub/a", "second".toByteArray()) }
        val swap = FakeJobContext(onConflict = { _, _ ->
            Files.move(sub, out.resolve("moved"))
            Files.createSymbolicLink(sub, outside)
            ConflictDecision(ConflictChoice.REPLACE)
        })
        assertThrows(FsException::class.java) { extract(swap) }
        assertTrue(outside.toFile().list()!!.isEmpty())
        assertEquals("first", Files.readString(out.resolve("moved/a")))
        val linkedRoot = ExtractJob.spec(tar.loc(), null, sub.loc(), null, null)
        assertThrows(FsException::class.java) { runBlocking { ExtractJob.run(linkedRoot, FakeJobContext()) } }
    }

    @Test fun hardLinksUseOnlyAnUnchangedPublishedFile() {
        TarArchiveOutputStream(Files.newOutputStream(tar)).use { stream ->
            stream.putArchiveEntry(TarArchiveEntry("source").apply { size = 1 })
            stream.write(1)
            stream.closeArchiveEntry()
            for (name in listOf("ok", "occupied")) {
                stream.putArchiveEntry(TarArchiveEntry(name, TarConstants.LF_LINK).apply { linkName = "source" })
                stream.closeArchiveEntry()
            }
        }
        val original = Files.writeString(out.resolve("occupied"), "keep")
        val ctx = FakeJobContext(onConflict = { _, _ ->
            Files.move(out.resolve("source"), root.resolve("moved"))
            Files.write(out.resolve("source"), byteArrayOf(2))
            ConflictDecision(ConflictChoice.REPLACE)
        })
        extract(ctx)
        assertTrue(Files.isSameFile(root.resolve("moved"), out.resolve("ok")))
        assertEquals("keep", Files.readString(original))
        assertTrue(ctx.results.any { it.name == "occupied" && it.outcome == ItemOutcome.FAILED })
    }

    @Test fun lostPasswordCleansOnlyVerifiedPartialStage() {
        archive()
        for (create in listOf(true, false)) {
            val ctx = FakeJobContext(recovered = true)
            ArchiveDestination(out.loc(), ctx)
            val ref = "expired"
            val stage = Files.writeString(out.resolve(".fxpart-interrupted"), "partial")
            val owner = JavaIoFileSystem.stat(stage.loc())
            ctx.state.put("pending", JSONObject().put("parent", "").put("name", "a").put("temp", owner.name)
                .put("owner", owner.receipt()))
            val createSpec = CreateJob.spec(listOf(tar.loc()), out.loc(), "a.zip", ArchiveFormat.ZIP, ref)
            fun recover() = runBlocking {
                if (create) CreateJob.run(createSpec, ctx) else ExtractJob.run(spec.put("passwordRef", ref), ctx)
            }
            Files.move(stage, root.resolve("held"))
            Files.writeString(stage, "foreign")
            assertEquals(FsError.EXISTS, assertThrows(FsException::class.java) { recover() }.error)
            assertEquals("foreign", Files.readString(stage))
            Files.delete(stage)
            Files.move(root.resolve("held"), stage)
            if (create) {
                assertEquals(FsError.AUTH, assertThrows(FsException::class.java) { recover() }.error)
            } else runBlocking {
                withTimeout(5000) { ExtractJob.run(spec.put("passwordRef", ref), ctx) }
                assertFalse(Files.exists(stage))
                assertEquals("new", Files.readString(out.resolve("file")))
            }
            assertFalse(Files.exists(stage))
        }
    }

    @Test fun createdKeepBothMoveRecoveredBeforeReceiptExactlyOnce() {
        archive()
        Files.writeString(out.resolve("a.zip"), "original")
        val spec = CreateJob.spec(listOf(tar.loc()), out.loc(), "a.zip", ArchiveFormat.ZIP, null)
        val first = FakeJobContext(onConflict = { _, _ -> ConflictDecision(ConflictChoice.KEEP_BOTH) })
        var sealed: JSONObject? = null
        val interrupted = object : JobContext by first {
            override fun saveState(vararg paths: List<String>) = saveState()
            override fun saveState() {
                val intent = state.optJSONObject("pending") ?: return
                if (intent.has("sealed") && !intent.has("published")) sealed = JSONObject(state.toString())
            }
        }
        runBlocking { CreateJob.run(spec, interrupted) }
        val again = FakeJobContext(recovered = true, state = sealed!!)
        repeat(2) { runBlocking { CreateJob.run(spec, again) } }
        assertEquals(out.resolve("a (1).zip").toString(), again.results.single().name)
        assertEquals("original", Files.readString(out.resolve("a.zip")))
        assertEquals(2, out.toFile().list()!!.size)
        assertTrue(again.conflicts.isEmpty())
    }

    @Test fun metadataSkippedDataRatioAndRawEntryBudgets() {
        fun blocked(block: () -> Unit) = assertEquals(FsError.INVALID, assertThrows(FsException::class.java) { block() }.error)
        blocked { ArchiveBudget(maxBytes = 8).stream(ByteArray(9).inputStream()).skip(9) }
        blocked { ArchiveBudget(indexBytes = 512).member(RawMember(0, "x".repeat(500), EntryType.FILE, 1, 1)) }
        blocked { ArchiveBudget().path("x/".repeat(65)) }
        TarFixtures.write(tar) { it.file("../unsafe", byteArrayOf()); it.file("./", byteArrayOf()) }
        blocked { runBlocking { ExtractJob.run(spec.put("maxEntries", 1), FakeJobContext()) } }
        TarFixtures.write(tar) { it.file("bomb", ByteArray(4 shl 20)); it.file("selected", byteArrayOf(1)) }
        val gzip = root.resolve("bomb.tgz")
        GZIPOutputStream(Files.newOutputStream(gzip)).use { Files.copy(tar, it) }
        blocked { ArchiveFileSystem.info(gzip.loc()) }
        blocked {
            ArchiveReader.open(tar.toFile(), ArchiveFormat.TAR, tar.loc(), null, ArchiveBudget(maxBytes = 1024))
                .use { it.members(10) }
        }
    }

    @Test fun budgetRejectsZipBeforeRetention() {
        val zip = root.resolve("entries.zip")
        java.util.zip.ZipOutputStream(Files.newOutputStream(zip)).use { output ->
            repeat(3) {
                output.putNextEntry(java.util.zip.ZipEntry("entry" + it))
                output.closeEntry()
            }
        }
        for (budget in listOf(ArchiveBudget(maxEntries = 2), ArchiveBudget(indexBytes = 2048))) {
            assertEquals(FsError.INVALID, assertThrows(FsException::class.java) {
                ArchiveReader.open(zip.toFile(), ArchiveFormat.ZIP, zip.loc(), null, budget).close()
            }.error)
        }
    }

    @Test fun detectionBoundsGzipHeaderBeforeIndexing() {
        val gzip = root.resolve("header.tgz")
        Files.newOutputStream(gzip).use { out ->
            out.write(byteArrayOf(31, -117, 8, 8, 0, 0, 0, 0, 0, 0))
            out.write(ByteArray((1 shl 20) + 1) { 65 })
        }
        assertEquals(FsError.INVALID, assertThrows(FsException::class.java) {
            ArchiveFormat.detect(gzip.toFile(), "header.tgz")
        }.error)
    }
}
