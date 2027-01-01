// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ForegroundSession
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.JobForeground
import dev.muntedcrocodile.filexplorer.jobs.JobJournal
import dev.muntedcrocodile.filexplorer.jobs.JobQueue
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.LocalNetwork
import dev.muntedcrocodile.filexplorer.remote.LocalNetworkBlocked
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.WebDavCollections
import dev.muntedcrocodile.filexplorer.remote.WebDavSession
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Jobs that pause without the permission, resumed by the queue itself: it decides what a pause leaves in the saved state. */
class LocalNetworkPauseTest {
    private val root = TestEnv.init()
    private val conn = Connection("blocked", Protocol.WEBDAV, "label", "nas.example")
    // A worker's completion handler can post just after the test has shut its owner down.
    private val owner = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue(), ThreadPoolExecutor.DiscardPolicy())
    private val foreground = object : JobForeground {
        override fun start(session: ForegroundSession) = session.promoted()
        override fun stop(session: ForegroundSession) = Unit
    }
    private val queue = JobQueue({ JobJournal(root.resolve("jobs").toFile()) },
        listOf(DeleteJob, TransferJob).associateBy { it.kind }, foreground, { error("No Android context") }, owner) { true }
        .also { it.start() }
    @Volatile private var allowed = false

    @After fun cleanup() {
        owner.shutdownNow()
        assertTrue(owner.awaitTermination(5, TimeUnit.SECONDS))
        root.toFile().deleteRecursively()
    }

    private fun requirePermission() {
        if (!allowed) throw LocalNetwork.blocked(conn,
            FsException(FsError.DISCONNECTED, "Cannot reach it", LocalNetworkBlocked(null)))!!
    }

    private suspend fun ended(id: String, status: (JobStatus) -> Boolean): JobSnapshot =
        queue.jobs.first { list -> list.any { it.id == id && status(it.status) } }.single { it.id == id }

    /** Runs the job into the pause, allows access, and resumes it. */
    private fun pausedThenResumed(kind: String, spec: JSONObject, names: () -> String? = { null }): JobSnapshot = runBlocking {
        withTimeout(10_000) {
            val id = queue.submit(kind, "Job", spec)
            val paused = ended(id) { it == JobStatus.PAUSED || it.finished }
            assertEquals(JobStatus.PAUSED, paused.status)
            assertEquals(listOfNotNull(LocalNetwork.pausedText(conn.host), names()).joinToString(" "), paused.current)
            assertTrue(paused.results.isEmpty())
            allowed = true
            queue.resume(id)
            // A second pause has no way out here, so it ends the wait as well.
            ended(id) { it.finished || (it == JobStatus.PAUSED && queue.jobs.value.single { j -> j.id == id }.current != paused.current) }
        }
    }

    /** The server hides the folder under another name. Then the connection for the deletion itself is blocked. */
    private inner class Server(private val report: (Exception, String) -> Exception = { e, _ -> e }) : FileSystem by JavaIoFileSystem, WebDavCollections {
        val original = Location.Remote(UUID.randomUUID().toString(), "/folder")
        val folders = mutableSetOf(original.name)
        override fun handles(location: Location) = location is Location.Remote && location.connectionId == original.connectionId
        override fun isWebDav(location: Location.Remote) = handles(location)
        override fun capabilities(location: Location) = Capabilities()
        override fun stat(location: Location): Entry {
            if (location.name !in folders) throw FsException(FsError.NOT_FOUND, "missing")
            return Entry(location, location.name, EntryType.DIRECTORY, etag = "\"confirmed\"")
        }
        override fun parent(location: Location): Location? = null
        override fun list(dir: Location) = Listing(emptyList())
        override fun delete(location: Location, isolationName: String, expected: Entry) {
            folders.remove(original.name)
            folders.add(isolationName)
            try { requirePermission() } catch (e: FsException) { throw report(e, isolationName) }
        }
        override fun restoreCollection(original: Location.Remote, isolationName: String) {
            assertTrue(folders.remove(isolationName))
            folders.add(original.name)
        }
    }

    @Test fun aPausedDeleteRestoresTheHiddenFolderAfterResume() = restoredAfterResume(Server(), null)

    @Test fun aPausedDeleteThatCouldNotRestoreTheFolderNamesItAndRestoresItAfterResume() {
        var hidden = ""
        restoredAfterResume(Server { e, name ->
            hidden = name
            val listing = FsException(FsError.IO, "The listing failed").apply { addSuppressed(e) }
            FsException(FsError.IO, "Could not restore /folder. Check /$name", WebDavSession.RecoveryRequired(listing))
        }) { "Could not restore /folder. Check /$hidden." }
    }

    private fun restoredAfterResume(server: Server, names: (() -> String)?) {
        FileSystems.register(server)
        val job = pausedThenResumed(DeleteJob.kind, runBlocking { Operations.prepareDelete(listOf(server.stat(server.original))) }) { names?.invoke() }
        assertEquals(job.current, JobStatus.COMPLETED_WITH_ISSUES, job.status)
        assertEquals(setOf(server.original.name), server.folders)
        val result = job.results.single()
        assertEquals(ItemOutcome.FAILED, result.outcome)
        assertTrue(result.message, result.message!!.contains("Restored"))
    }

    @Test fun aCopyPausedBeforeItsPlanIsSavedFinishesAfterResume() {
        val source = Files.writeString(root.resolve("file"), "contents")
        val dest = Files.createDirectory(root.resolve("dest"))
        FileSystems.register(object : TransferTestFs(root) {
            override fun stat(location: Location): Entry {
                if (location == dest.loc()) requirePermission()
                return super.stat(location)
            }
        })
        val job = pausedThenResumed(TransferJob.kind, JSONObject().put("sources", JSONArray().put(source.loc().toJson()))
            .put("dest", dest.loc().toJson()).put("move", false))
        assertEquals(job.current, JobStatus.COMPLETED, job.status)
        assertEquals("contents", Files.readString(dest.resolve("file")))
    }
}
