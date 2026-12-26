// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.editor.TextCodec
import dev.muntedcrocodile.filexplorer.editor.publishCopy
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.ops.TransferJob
import dev.muntedcrocodile.filexplorer.ops.TransferTestFs
import kotlinx.coroutines.runBlocking
import net.schmizz.sshj.sftp.Response.StatusCode
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

/** ADR-0013: a server that offers fsync@openssh.com flushes a file before another copy of it is deleted. */
class SftpFlushTest {
    private val root = TestEnv.init()
    private val conn = Connection("flush-${root.fileName}", Protocol.SFTP, "label", "server.invalid", username = "me")
    private val dest = Location.Remote(conn.id, "/dest", conn.address, conn.fingerprint)
    private val source = root.resolve("name")
    private val pools = mutableListOf<SessionPool>()

    @After fun cleanup() {
        pools.forEach { it.shutdown() }
        root.toFile().deleteRecursively()
    }

    private fun connect(server: FakeSftpServer): FileSystem {
        val credentials = InteractiveCredentials(ConnectionStore(root.toFile(), root.toFile(), null))
        val pool = SessionPool({ conn }, credentials, scheduleReaper = false, opener = { SftpSession(it, server.client()) })
        pools.add(pool)
        val remote = RemoteFileSystem(pool)
        return object : FileSystem by remote {
            override fun handles(location: Location) = location is Location.Remote && location.connectionId == conn.id
        }
    }

    private fun move(server: FakeSftpServer): FakeJobContext {
        FileSystems.register(connect(server))
        FileSystems.register(object : TransferTestFs(root) {
            override fun delete(location: Location) {
                server.log.add("delete source")
                JavaIoFileSystem.delete(location)
            }
        })
        Files.writeString(source, "new content")
        val spec = JSONObject().put("sources", JSONArray().put(source.loc().toJson())).put("dest", dest.toJson())
            .put("move", true)
        val job = FakeJobContext()
        runBlocking { TransferJob.run(spec, job) }
        return job
    }

    /** Every event except those of the checks, which name only the app's own test files. */
    private fun FakeSftpServer.changes() = events().filterNot { event ->
        event.split(' ').drop(1).all { it.startsWith("/dest/.fx-probe-") }
    }

    private fun text(node: FakeSftpServer.Node?) = node?.data?.decodeToString()

    @Test fun moveFlushesTheStageBeforePublishingAndDeletingTheSource() {
        val server = FakeSftpServer()
        val job = move(server)
        assertEquals(job.results.toString(), ItemOutcome.DONE, job.results.single().outcome)
        val stage = "/dest/.fx-stage-*"
        assertEquals(listOf("open $stage", "close $stage", "open $stage", "write $stage", "fsync $stage", "close $stage",
            "rename $stage /dest/name", "delete source"), server.changes())
        assertEquals("new content", text(server.files["/dest/name"]))
        assertEquals("No stage or test file remains", setOf("/dest/name"), server.files.keys)
        assertFalse(Files.exists(source))
    }

    @Test fun replaceFlushesTheStageBeforeTheBackupIsRemoved() {
        val server = FakeSftpServer()
        server.files["/dest/name"] = FakeSftpServer.Node("old".toByteArray())
        val job = move(server)
        assertEquals(job.results.toString(), ItemOutcome.DONE, job.results.single().outcome)
        val stage = "/dest/.fx-stage-*"
        val backup = "/dest/.fx-backup-*"
        assertEquals(listOf("open $stage", "close $stage", "open $stage", "write $stage", "fsync $stage", "close $stage",
            "rename /dest/name $backup", "rename $stage /dest/name", "remove $backup", "delete source"), server.changes())
        assertEquals("new content", text(server.files["/dest/name"]))
        assertEquals(setOf("/dest/name"), server.files.keys)
    }

    @Test fun failedFlushFailsTheItemAndKeepsTheSourceAndTheOriginal() {
        for (refusal in listOf(StatusCode.FAILURE, StatusCode.NO_SPACE_ON_FILESYSTEM,
            StatusCode.QUOTA_EXCEEDED, StatusCode.NO_CONNECTION)) {
            for (old in listOf(null, "old")) {
                val server = FakeSftpServer()
                server.fsyncStatus = refusal
                if (old != null) server.files["/dest/name"] = FakeSftpServer.Node(old.toByteArray())
                val job = move(server)
                assertEquals("$refusal $old", ItemOutcome.FAILED, job.results.single().outcome)
                assertEquals("new content", Files.readString(source))
                assertEquals(old, text(server.files["/dest/name"]))
                // The handle is closed even though its flush failed. Nothing is renamed or deleted.
                assertEquals(listOf("fsync /dest/.fx-stage-*", "close /dest/.fx-stage-*"), server.events().takeLast(2))
            }
        }
    }

    @Test fun serverThatOffersTheFlushButRefusesItIsAskedOncePerSession() {
        for (refusal in listOf(StatusCode.OP_UNSUPPORTED, StatusCode.BAD_MESSAGE, StatusCode.PERMISSION_DENIED)) {
            val server = FakeSftpServer()
            server.fsyncStatus = refusal
            val job = move(server)
            assertEquals("$refusal ${job.results}", ItemOutcome.DONE, job.results.single().outcome)
            assertEquals("new content", text(server.files["/dest/name"]))
            assertFalse(Files.exists(source))
            server.log.clear()
            SftpSession(conn, server.client()).use { session ->
                assertFalse(session.capabilities().unflushedWrites)
                for (name in listOf("first", "second")) session.openOutput("/dest/$name", append = false).use { it.write(1) }
                assertTrue(session.capabilities().unflushedWrites)
            }
            assertEquals(listOf("fsync /dest/first"), server.log.filter { it.startsWith("fsync") })
        }
    }

    @Test fun moveStillCompletesOnAServerWithoutTheExtension() {
        val server = FakeSftpServer(setOf("posix-rename@openssh.com"))
        val job = move(server)
        assertEquals(job.results.toString(), ItemOutcome.DONE, job.results.single().outcome)
        assertTrue(server.log.none { it.startsWith("fsync") })
        assertFalse(Files.exists(source))
        SftpSession(conn, server.client()).use { assertTrue(it.capabilities().unflushedWrites) }
        SftpSession(conn, FakeSftpServer().client()).use { assertFalse(it.capabilities().unflushedWrites) }
    }

    @Test fun editorCopyIsFlushedBeforeItIsPublished() {
        val server = FakeSftpServer()
        val bytes = "edited".toByteArray()
        connect(server).publishCopy(dest, "saved", bytes.size.toLong(), TextCodec.sha256(bytes)) { it.write(bytes) }
        assertEquals(listOf("write /dest/.fx-edit-*", "fsync /dest/.fx-edit-*", "close /dest/.fx-edit-*",
            "rename /dest/.fx-edit-* /dest/saved"), server.changes().takeLast(4))
        assertEquals("edited", text(server.files["/dest/saved"]))
        assertEquals(setOf("/dest/saved"), server.files.keys)
    }

    @Test fun everyWritePathFlushesOnceAfterItsLastWrite() {
        val server = FakeSftpServer()
        val bytes = ByteArray(100_000) { it.toByte() }
        SftpSession(conn, server.client()).use { session ->
            fun check(path: String, write: () -> Unit) {
                server.log.clear()
                write()
                val events = server.events().filter { it.endsWith(" $path") }
                assertEquals(listOf("open $path") + List(4) { "write $path" } + listOf("fsync $path", "close $path"), events)
            }
            check("/dest/new") { session.openOutput("/dest/new", append = false).use { it.write(bytes) } }
            assertArrayEquals(bytes, server.files["/dest/new"]!!.data)
            check("/dest/new") { session.openOutput("/dest/new", append = true).use { it.write(bytes) } }
            session.createFile("/dest/stage")
            check("/dest/stage") { session.openStage(session.stat("/dest/stage")).use { it.write(bytes) } }
            check("/dest/.fx-*.tmp") { session.replaceContents("/dest/new") { it.write(bytes) } }
            assertEquals("rename /dest/.fx-*.tmp /dest/new", server.events().last())
        }
    }

    @Test fun failedFlushStillClosesTheHandleAndReportsAnError() {
        val server = FakeSftpServer()
        server.fsyncStatus = StatusCode.FAILURE
        SftpSession(conn, server.client()).use { session ->
            val output = session.openOutput("/dest/new", append = false)
            output.write(1)
            val error = assertThrows(FsException::class.java) { output.close() }
            assertEquals(FsError.IO, error.error)
            assertEquals("close /dest/new", server.log.last())
            // A failed flush leaves the original in place.
            server.files["/dest/kept"] = FakeSftpServer.Node("old".toByteArray())
            assertThrows(FsException::class.java) { session.replaceContents("/dest/kept") { it.write(1) } }
            assertEquals("old", text(server.files["/dest/kept"]))
        }
    }

    /** The copy is already published, so an attribute the server will not change is only noted. */
    @Test fun attributesTheServerRefusesAreNotedAndTheMoveCompletes() {
        val server = FakeSftpServer(setOf("posix-rename@openssh.com", "lsetstat@openssh.com"))
        server.lsetstatRefusal = { if (it != 0) StatusCode.PERMISSION_DENIED else null }
        val result = move(server).results.single()
        assertEquals(result.toString(), ItemOutcome.DONE, result.outcome)
        for (note in listOf("modification time not preserved", "mode not preserved"))
            assertTrue(result.toString(), note in result.message.orEmpty())
        assertEquals("new content", text(server.files["/dest/name"]))
        assertFalse(Files.exists(source))
    }
}
