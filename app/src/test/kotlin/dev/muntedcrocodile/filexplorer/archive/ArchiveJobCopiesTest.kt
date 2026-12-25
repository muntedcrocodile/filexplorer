// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ForegroundSession
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.JobForeground
import dev.muntedcrocodile.filexplorer.jobs.JobJournal
import dev.muntedcrocodile.filexplorer.jobs.JobKind
import dev.muntedcrocodile.filexplorer.jobs.JobQueue
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Which staged copies Clear and eviction may take while jobs still need them. */
class ArchiveJobCopiesTest {
    private val root = TestEnv.init()

    private fun zip(name: String, vararg members: Pair<String, ByteArray>): Path = root.resolve(name).also { file ->
        ZipOutputStream(Files.newOutputStream(file)).use { zip ->
            for ((member, bytes) in members) {
                zip.putNextEntry(ZipEntry(member))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    /** Has an inode, so every reader shares one copy. */
    private fun shared(file: Path) = Location.Remote("conn", file.toString())

    /** Like SFTP or SMB: each tab and job gets a copy of its own. */
    private fun weak(file: Path): Location.Remote {
        val remote = Location.Remote(UUID.randomUUID().toString(), file.toString())
        FileSystems.register(object : FileSystem by FakeProviderFileSystem {
            override fun handles(location: Location) = location == remote
            override fun stat(location: Location) = FakeProviderFileSystem.stat(location).copy(inode = null, device = null)
        })
        return remote
    }

    private fun restart() = ArchiveStaging.init(root.resolve("staging").toFile())

    /** Interrupts an extraction after its first member, clears, and expects Resume to finish it. */
    private fun clearWhilePaused(source: Path, remote: Location.Remote) = runBlocking {
        withTimeout(30000) {
            val stalled = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val kind = object : JobKind {
                override val kind = ExtractJob.kind
                override suspend fun run(spec: JSONObject, ctx: JobContext) {
                    if (stopped.isCompleted) return ExtractJob.run(spec, ctx)
                    try {
                        ExtractJob.run(spec, object : JobContext by ctx {
                            override suspend fun checkpoint() {
                                ctx.checkpoint()
                                if (ctx.state.optInt("next") > 0) {
                                    stalled.complete(Unit)
                                    awaitCancellation()
                                }
                            }
                        })
                    } finally {
                        stopped.complete(Unit)
                    }
                }
            }
            val starts = Channel<ForegroundSession>(Channel.UNLIMITED)
            val foreground = object : JobForeground {
                override fun start(session: ForegroundSession) { starts.trySend(session) }
                override fun stop(session: ForegroundSession) = Unit
            }
            val owner = Executors.newSingleThreadExecutor()
            try {
                val journal = Files.createDirectory(root.resolve("jobs")).toFile()
                val queue = JobQueue({ JobJournal(journal) }, mapOf(kind.kind to kind), foreground,
                    { error("No Android context") }, owner) { true }
                queue.start()
                ArchiveStaging.resumableJobs = {
                    queue.jobs.value.filterNot { it.status.finished }.mapTo(HashSet()) { it.id }
                }
                suspend fun await(id: String, status: JobStatus) =
                    queue.jobs.first { all -> all.any { it.id == id && it.status == status } }

                val spec = ExtractJob.spec(remote, null, root.loc(), "out", null, copyRequest = ArchiveStaging.needed(remote))
                val id = queue.submit(kind.kind, "Extract", spec)
                val session = starts.receive()
                session.promoted()
                stalled.await()
                session.unavailable("Timed out")
                await(id, JobStatus.PAUSED)
                stopped.await()

                ArchiveStaging.clear()
                assertEquals("kept for the paused job", Files.size(source), ArchiveStaging.usedBytes())
                restart()
                ArchiveStaging.clear()
                assertEquals("kept after a restart", Files.size(source), ArchiveStaging.usedBytes())

                queue.resume(id)
                starts.receive().promoted()
                val ended = queue.jobs.first { all -> all.any { it.id == id && it.status.finished } }.single { it.id == id }
                assertEquals(ended.error, JobStatus.COMPLETED, ended.status)
                assertEquals("one", Files.readString(root.resolve("out/first")))
                assertEquals("two", Files.readString(root.resolve("out/second")))

                ArchiveStaging.clear()
                assertEquals("removed once the job ended", 0L, ArchiveStaging.usedBytes())
            } finally {
                owner.shutdown()
                assertTrue(owner.awaitTermination(30, TimeUnit.SECONDS))
            }
        }
    }

    @Test fun pausedJobKeepsItsOwnCopyAcrossClearAndResumes() {
        val source = zip("a.zip", "first" to "one".toByteArray(), "second" to "two".toByteArray())
        clearWhilePaused(source, weak(source))
    }

    @Test fun pausedJobKeepsASharedCopyAcrossClearAndResumes() {
        val source = zip("a.zip", "first" to "one".toByteArray(), "second" to "two".toByteArray())
        clearWhilePaused(source, shared(source))
    }

    @Test fun clearRemovesTabCopiesAndCopiesOfEndedOrMissingJobs() = runBlocking {
        val source = zip("a.zip", "file" to "text".toByteArray())
        val size = Files.size(source)
        val remote = weak(source)
        for (id in listOf("paused", "ended")) {
            ArchivePasswords.withJob(id) { ArchiveStaging.stage(ArchiveStaging.needed(remote)!!) }
        }
        ArchivePasswords.withTab("tab") { ArchiveStaging.stage(ArchiveStaging.needed(remote)!!) }
        ArchiveStaging.stage(ArchiveStaging.needed(shared(source))!!)
        assertEquals(4 * size, ArchiveStaging.usedBytes())

        // Until the journal is read, any job could still resume.
        ArchiveStaging.resumableJobs = { null }
        ArchiveStaging.clear()
        assertEquals(2 * size, ArchiveStaging.usedBytes())

        ArchiveStaging.resumableJobs = { setOf("paused") }
        ArchiveStaging.clear()
        assertEquals(size, ArchiveStaging.usedBytes())
        ArchivePasswords.withJob("paused") { ArchiveStaging.resolve(remote).close() }

        ArchiveStaging.resumableJobs = { emptySet() }
        ArchiveStaging.clear()
        assertEquals(0L, ArchiveStaging.usedBytes())
        assertTrue(root.resolve("staging").toFile().list()!!.isEmpty())
    }

    @Test fun nestedExtractionKeepsEveryCopyInItsChain() = runBlocking {
        val inner = Files.readAllBytes(zip("inner.zip", "note" to "inner".toByteArray()))
        val source = shared(zip("outer.zip", "inner.zip" to inner))
        val archive = Location.Archive(Location.Archive(source, "inner.zip"), "")
        val outerCopy = ArchiveStaging.needed(archive)!!
        ArchiveStaging.stage(outerCopy)
        ArchiveStaging.stage(ArchiveStaging.needed(archive)!!)
        val used = ArchiveStaging.usedBytes()
        // Submitted but not yet run, for example behind other jobs.
        ArchiveStaging.claim(archive.container, "queued")
        restart()
        ArchiveStaging.resumableJobs = { setOf("queued") }
        ArchiveStaging.clear()
        assertEquals(used, ArchiveStaging.usedBytes())
        val spec = ExtractJob.spec(archive, null, root.loc(), "out", null)
        ExtractJob.run(spec, FakeJobContext(id = "queued"))
        assertEquals("inner", Files.readString(root.resolve("out/note")))
        ArchiveStaging.resumableJobs = { emptySet() }
        ArchiveStaging.clear()
        assertEquals(0L, ArchiveStaging.usedBytes())
    }

    @Test fun evictionTakesOtherCopiesButNotAResumableJobs() = runBlocking {
        val first = weak(Files.write(root.resolve("first"), ByteArray(1024)))
        val second = weak(Files.write(root.resolve("second"), ByteArray(1024)))
        val third = weak(Files.write(root.resolve("third"), ByteArray(1024)))
        val previous = ArchiveStaging.budgetBytes
        try {
            ArchiveStaging.budgetBytes = 2048
            ArchiveStaging.resumableJobs = { setOf("paused") }
            // The job's copy is the oldest, so it would go first.
            ArchivePasswords.withJob("paused") { ArchiveStaging.stage(ArchiveStaging.needed(first)!!) }
                .setLastModified(1000)
            ArchivePasswords.withTab("tab") {
                ArchiveStaging.stage(ArchiveStaging.needed(second)!!)
                ArchiveStaging.stage(ArchiveStaging.needed(third)!!)
                assertThrows(FsException::class.java) { ArchiveStaging.resolve(second).close() }
                ArchiveStaging.resolve(third).close()
            }
            ArchivePasswords.withJob("paused") { ArchiveStaging.resolve(first).close() }

            ArchiveStaging.budgetBytes = 1024
            val refused = runCatching {
                ArchivePasswords.withTab("tab") { ArchiveStaging.stage(ArchiveStaging.needed(second)!!) }
            }.exceptionOrNull() as FsException
            assertTrue(refused.userMessage, refused.userMessage.contains("Unfinished extractions keep their copies"))
            ArchivePasswords.withJob("paused") { ArchiveStaging.resolve(first).close() }

            ArchiveStaging.resumableJobs = { emptySet() }
            ArchivePasswords.withTab("tab") { ArchiveStaging.stage(ArchiveStaging.needed(second)!!) }
            assertEquals(1024L, ArchiveStaging.usedBytes())
        } finally {
            ArchiveStaging.budgetBytes = previous
        }
    }

    @Test fun clearDoesNotAbortACopyAJobIsMaking() = runBlocking {
        val remote = weak(Files.write(root.resolve("source"), ByteArray(1024)))
        ArchiveStaging.resumableJobs = { setOf("running") }
        ArchivePasswords.withJob("running") {
            ArchiveStaging.stage(ArchiveStaging.needed(remote)!!) { _, _ -> ArchiveStaging.clear() }
            ArchiveStaging.resolve(remote).close()
        }
        assertEquals(1024L, ArchiveStaging.usedBytes())
    }
}
