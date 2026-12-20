// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import kotlinx.coroutines.runBlocking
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

    @Test fun changedContainerAndChangedOutputStopResume() {
        archive()
        val ctx = FakeJobContext()
        extract(ctx)
        extract(resume(ctx))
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
        assertEquals(3, ctx.results.count { it.outcome == ItemOutcome.SKIPPED })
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
            assertEquals(FsError.AUTH, assertThrows(FsException::class.java) { recover() }.error)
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
        blocked { ArchiveBudget(indexBytes = 1024).path("x".repeat(500)) }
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
        for (budget in listOf(ArchiveBudget(maxEntries = 2), ArchiveBudget(indexBytes = 4096))) {
            assertEquals(FsError.INVALID, assertThrows(FsException::class.java) {
                ArchiveReader.open(zip.toFile(), ArchiveFormat.ZIP, zip.loc(), null, budget).close()
            }.error)
        }
    }
}
