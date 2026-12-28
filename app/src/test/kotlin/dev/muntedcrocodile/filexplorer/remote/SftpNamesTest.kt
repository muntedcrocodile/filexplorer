// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.runBlocking
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.Response.StatusCode
import net.schmizz.sshj.sftp.SFTPException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The servers below behave as OpenSSH 9.2, SFTPGo 2.6.6 and rclone 1.71.2 did when tried by hand. */
class SftpNamesTest {
    private class Node(val text: String, val type: FileMode.Type = FileMode.Type.REGULAR, val time: Long = 1)

    private enum class Links { WORK, FAIL, UNSUPPORTED, ABSENT }

    private class Server(
        val links: Links, val renameReplaces: Boolean, val createReplaces: Boolean = false,
        graceMillis: Long = 60_000,
        /** What the server answers when the name is taken. */
        val taken: StatusCode = StatusCode.FAILURE,
        /** link() makes a second name for what a symbolic link points to, not for the link. */
        val linkFollows: Boolean = false,
        val linkReplaces: Boolean = false,
    ) : SftpRequests {
        val files = sortedMapOf<String, Node>()
        val calls = mutableListOf<String>()
        /** Names that LSTAT wrongly reports as free, as a server answering from a cache does. */
        val hidden = mutableSetOf<String>()
        /** Runs just before the named request, for example another program taking the name. */
        val before = mutableMapOf<String, () -> Unit>()
        /** Runs before every request, with its name and how many of that name have been sent. */
        var onRequest: (String, Int) -> Unit = { _, _ -> }
        @Volatile var connected = true
        val closed = CountDownLatch(1)
        val cancel = SftpCancel(graceMillis) { connected = false; closed.countDown() }

        private fun call(name: String) {
            calls += name
            onRequest(name, calls.count { it == name })
            before.remove(name)?.invoke()
            if (!connected) throw SFTPException("Connection reset")
        }
        private fun refuse(code: StatusCode = StatusCode.FAILURE): Nothing = throw SFTPException(code, "Failure")

        override fun lstat(path: String): FileAttributes? {
            call("lstat")
            val node = files[path]?.takeUnless { path in hidden } ?: return null
            return FileAttributes.Builder().withType(node.type).withPermissions(420).withSize(node.text.length.toLong())
                .withAtimeMtime(node.time, node.time).withUIDGID(1000, 1000).build()
        }
        override fun create(path: String) {
            call("create")
            if (path in files && !createReplaces) refuse(taken)
            files[path] = Node("", time = 9)
        }
        override fun rename(from: String, to: String) {
            call("rename")
            val node = files[from] ?: refuse(StatusCode.NO_SUCH_FILE)
            if (to in files && (!renameReplaces || node.type == FileMode.Type.DIRECTORY)) refuse(taken)
            files[to] = files.remove(from)!!
        }
        override fun link(existing: String, path: String) {
            call("link")
            if (links == Links.UNSUPPORTED) refuse(StatusCode.OP_UNSUPPORTED)
            if (links != Links.WORK) refuse()
            if (path in files && !linkReplaces) refuse(taken)
            val node = files.getValue(existing)
            files[path] = if (linkFollows && node.type == FileMode.Type.SYMLINK) files.getValue(node.text) else node
        }
        override fun remove(path: String) {
            call("remove")
            if (files.remove(path) == null) refuse(StatusCode.NO_SUCH_FILE)
        }

        val names = SftpNames(this, linksOffered = links != Links.ABSENT, cancel)
        fun texts() = files.mapValues { it.value.text }
    }

    private fun openSsh() = Server(Links.WORK, renameReplaces = false)
    private fun openSshWithoutLinks() = Server(Links.FAIL, renameReplaces = false)
    private fun sftpGo() = Server(Links.ABSENT, renameReplaces = true)
    private fun rclone() = Server(Links.UNSUPPORTED, renameReplaces = true, createReplaces = true)
    /** Offers links that work, but its RENAME replaces. */
    private fun linkingButReplacing() = Server(Links.WORK, renameReplaces = true)
    private fun safe() = listOf(openSsh(), openSshWithoutLinks(), sftpGo(), linkingButReplacing())

    private fun all() = safe() + rclone()

    private fun lost() = SFTPException("Connection reset")
    private fun fails(error: FsError, block: () -> Unit) =
        assertThrows(FsException::class.java) { block() }.also { assertEquals(it.message, error, it.error) }

    /** What the user is told while [block] goes on. */
    private fun told(block: () -> Unit): String {
        val notes = mutableListOf<String>()
        runBlocking { RemoteNotes.to({ notes += it }) { block() } }
        return notes.joinToString()
    }

    private val conn = Connection("sftp", Protocol.SFTP, "label", "127.0.0.1")
    private fun at(path: String) = Location.Remote(conn.id, path, conn.address, conn.fingerprint)

    /** Runs [block] on the pool that every operation uses, with one connection to [server]. */
    private fun <T> connected(server: Server, block: (RemoteFileSystem) -> T): T {
        val session = object : ProtocolSession {
            override val alive get() = server.connected
            override fun capabilities() = sftpCapabilities(true, true)
            override fun createFile(path: String) = server.names.createFile(path)
            override fun checkPublish(path: String, expected: Entry, staged: String) = server.names.requirePublishable(path, staged)
            override fun publishNoReplace(from: String, to: String, etag: String?) = server.names.publish(from, to)
            override fun stat(path: String): RemoteStat {
                val node = server.files[path] ?: throw FsException(FsError.NOT_FOUND, path)
                return RemoteStat(path, RemotePaths.name(path), EntryType.FILE, size = node.text.length.toLong(), modified = node.time)
            }
            override fun checkRestore(path: String) = server.names.checkRestore(path)
            override fun abort() = server.cancel.abort()
            override fun close() {}
            override fun list(path: String) = error("unexpected listing")
            override fun openInput(path: String, offset: Long) = error("unexpected read")
            override fun openOutput(path: String, append: Boolean) = error("unexpected write")
            override fun mkdir(path: String) = error("unexpected mkdir")
            override fun delete(path: String) = error("unexpected delete")
            override fun rename(from: String, to: String) = error("unexpected rename")
        }
        val credentials = object : RemoteCredentials {
            override fun password(c: Connection, retry: Boolean) = error("unexpected sign-in")
            override fun privateKey(c: Connection, retry: Boolean) = error("unexpected sign-in")
            override fun passphrase(c: Connection, retry: Boolean) = error("unexpected sign-in")
            override fun rejected(c: Connection, password: Boolean, privateKey: Boolean, passphrase: Boolean) = error("rejected")
            override fun trustNewHostKey(c: Connection, key: TrustedHostKey) = error("unexpected sign-in")
        }
        val pool = SessionPool({ conn }, credentials, opener = { session })
        try { return block(RemoteFileSystem(pool)) } finally { pool.shutdown() }
    }

    /** Also with working links, because the new file's own RENAME could still arrive. */
    @Test fun anOriginalIsNotRestoredWhereARenameReplaces() {
        for (server in listOf(sftpGo(), linkingButReplacing(), rclone())) {
            server.files["/d/.fx-backup-1"] = Node("old")
            connected(server) { fs ->
                fails(FsError.UNSUPPORTED) { fs.restoreBackupExclusive(fs.stat(at("/d/.fx-backup-1")), "target") }
            }
            assertEquals(mapOf("/d/.fx-backup-1" to "old"), server.texts())
        }
    }

    /** The app died while it replaced a file, on an account that may not delete. */
    @Test fun anOriginalIsRestoredAfterARestartEvenIfTestFilesRemain() {
        for (server in listOf(openSsh(), openSshWithoutLinks())) {
            server.files["/d/.fx-backup-1"] = Node("old")
            server.files["/d/.fx-stage-1"] = Node("new", time = 5)
            server.onRequest = { name, _ -> if (name == "remove") throw SFTPException(StatusCode.PERMISSION_DENIED, "no") }
            val note = told {
                connected(server) { fs -> fs.restoreBackupExclusive(fs.stat(at("/d/.fx-backup-1")), "target") }
            }
            assertEquals("old", server.texts()["/d/target"])
            assertFalse("/d/.fx-backup-1" in server.files)
            val left = server.files.keys - setOf("/d/target", "/d/.fx-stage-1")
            assertTrue("$left in $note", left.isNotEmpty() && left.all { it in note })
        }
    }

    @Test fun publishingInstallsTheFileAndLeavesNothingElse() {
        for (server in safe()) {
            server.files["/d/stage"] = Node("new")
            server.names.requirePublishable("/d/target", "/d/stage")
            server.names.publish("/d/stage", "/d/target")
            assertEquals(mapOf("/d/target" to "new"), server.texts())
        }
    }

    @Test fun publishingNeverReplacesAFileTheServerHid() {
        for (server in safe()) {
            server.files["/d/stage"] = Node("new")
            server.files["/d/target"] = Node("theirs")
            server.hidden += "/d/target"
            assertThrows(Exception::class.java) { server.names.publish("/d/stage", "/d/target") }
            assertEquals(mapOf("/d/stage" to "new", "/d/target" to "theirs"), server.texts())
        }
    }

    @Test fun publishingNeverReplacesAFileThatArrivesAfterTheLastLook() {
        for (server in safe()) {
            server.names.requirePublishable("/d/target", null) // The one-time check creates names of its own.
            server.files["/d/stage"] = Node("new")
            val arrive = { server.files["/d/target"] = Node("theirs") }
            when (server.links) {
                Links.WORK -> server.before["link"] = arrive
                Links.ABSENT -> server.before["create"] = arrive
                else -> server.before["rename"] = arrive
            }
            fails(FsError.EXISTS) { server.names.publish("/d/stage", "/d/target") }
            assertEquals(mapOf("/d/stage" to "new", "/d/target" to "theirs"), server.texts())
        }
    }

    @Test fun aServerThatCannotClaimANameIsRefusedBeforeAnythingIsReplaced() {
        val server = rclone()
        server.files["/d/stage"] = Node("new")
        server.files["/d/target"] = Node("theirs")
        server.hidden += "/d/target"
        val before = server.texts()
        fails(FsError.UNSUPPORTED) { server.names.createFile("/d/target") }
        fails(FsError.UNSUPPORTED) { server.names.publish("/d/stage", "/d/target") }
        fails(FsError.UNSUPPORTED) { server.names.rename("/d/stage", "/d/target") }
        assertEquals(before, server.texts())
    }

    @Test fun aSymbolicLinkIsNeverPublishedByHardLink() {
        for (follows in listOf(true, false)) {
            val server = Server(Links.WORK, renameReplaces = false, linkFollows = follows)
            server.files["/d/a.txt"] = Node("contents")
            server.files["/d/stage"] = Node("/d/a.txt", FileMode.Type.SYMLINK)
            server.names.requirePublishable("/d/link", "/d/stage")
            server.names.publish("/d/stage", "/d/link")
            assertEquals(mapOf("/d/a.txt" to "contents", "/d/link" to "/d/a.txt"), server.texts())
            assertEquals(FileMode.Type.SYMLINK, server.files.getValue("/d/link").type)
            assertFalse("Only a link guarantees the name", server.names.guaranteed)
        }
    }

    @Test fun aHardLinkIsNotTrustedWhereItReplacesFiles() {
        for (renameReplaces in listOf(true, false)) {
            val server = Server(Links.WORK, renameReplaces, linkReplaces = true)
            server.files["/d/stage"] = Node("new")
            server.files["/d/target"] = Node("theirs")
            server.hidden += "/d/target"
            assertThrows(Exception::class.java) { server.names.publish("/d/stage", "/d/target") }
            assertEquals(mapOf("/d/stage" to "new", "/d/target" to "theirs"), server.texts())

            server.names.publish("/d/stage", "/d/free")
            assertEquals(mapOf("/d/free" to "new", "/d/target" to "theirs"), server.texts())
            assertFalse(server.names.guaranteed)
        }
    }

    /** An account that may create and rename, but not overwrite. */
    @Test fun aTakenNameMayBeRefusedForLackOfPermission() {
        for (reason in listOf(StatusCode.PERMISSION_DENIED, StatusCode.WRITE_PROTECT, StatusCode.FILE_ALREADY_EXISTS))
            for (links in Links.entries) {
                fun server() = Server(links, renameReplaces = false, taken = reason)
                server().run {
                    names.createFile("/d/new")
                    assertEquals("$reason $links", mapOf("/d/new" to ""), texts())
                }
                server().run {
                    files["/d/mine"] = Node("mine")
                    names.rename("/d/mine", "/d/name")
                    assertEquals("$reason $links", mapOf("/d/name" to "mine"), texts())
                }
                server().run {
                    files["/d/stage"] = Node("new")
                    names.requirePublishable("/d/target", "/d/stage")
                    names.publish("/d/stage", "/d/target")
                    assertEquals("$reason $links", mapOf("/d/target" to "new"), texts())
                }
                server().run {
                    files["/d/stage"] = Node("new")
                    files["/d/target"] = Node("theirs")
                    assertThrows(Exception::class.java) { names.publish("/d/stage", "/d/target") }
                    assertThrows(Exception::class.java) { names.createFile("/d/target") }
                    assertEquals("$reason $links", mapOf("/d/stage" to "new", "/d/target" to "theirs"), texts())
                }
            }
    }

    /** The files stay, but the user's own operation is done and only the message names them. */
    @Test fun anAccountThatMayNotDeleteCanStillCreateAndRename() {
        for (i in safe().indices) {
            fun server() = safe()[i].apply {
                onRequest = { name, _ -> if (name == "remove") throw SFTPException(StatusCode.PERMISSION_DENIED, "no") }
            }
            server().run {
                val note = told { names.createFile("/d/new") }
                assertEquals("", texts()["/d/new"])
                val left = files.keys - "/d/new"
                assertTrue("$left in $note", left.isNotEmpty() && left.all { it in note })
                assertEquals("Told once", "", told { names.createFile("/d/other") })
                assertEquals("", texts()["/d/other"])
            }
            server().run {
                files["/d/mine"] = Node("mine")
                val note = told { names.rename("/d/mine", "/d/name") }
                assertEquals("mine", texts()["/d/name"])
                assertFalse("/d/mine" in files)
                val left = files.keys - "/d/name"
                assertTrue("$left in $note", left.isNotEmpty() && left.all { it in note })
            }
            server().run {
                val note = told { names.checkNewFile("/d/target") }
                assertTrue(note, files.isNotEmpty() && files.keys.all { it in note })
                assertEquals("Told once", "", told { names.checkNewFile("/d/target") })
                // A link would need the stage's own name removed afterwards.
                val left = texts()
                files["/d/stage"] = Node("new")
                names.publish("/d/stage", "/d/target")
                assertEquals(left + ("/d/target" to "new"), texts())
            }
            server().run {
                files["/d/stage"] = Node("new")
                val note = told { names.requirePublishable("/d/target", "/d/stage") }
                val left = files.keys - "/d/stage"
                assertTrue("$left in $note", left.isNotEmpty() && left.all { it in note })
            }
        }
    }

    @Test fun onlyAWorkingLinkGuaranteesTheName() {
        for ((server, expected) in listOf(openSsh() to true, linkingButReplacing() to true,
            openSshWithoutLinks() to false, sftpGo() to false)) {
            server.files["/d/stage"] = Node("new")
            server.names.publish("/d/stage", "/d/target")
            assertEquals("${server.links}", expected, server.names.guaranteed)
        }
    }

    @Test fun aLostReplyToTheLinkIsNeverFollowedByARename() {
        val server = openSsh()
        server.files["/d/stage"] = Node("new")
        server.names.requirePublishable("/d/target", "/d/stage")
        server.calls.clear()
        val failure = lost()
        server.before["link"] = { server.files["/d/target"] = server.files.getValue("/d/stage"); throw failure }
        assertSame(failure, assertThrows(SFTPException::class.java) { server.names.publish("/d/stage", "/d/target") })
        assertFalse("rename" in server.calls)
        assertEquals(mapOf("/d/stage" to "new", "/d/target" to "new"), server.texts())
    }

    @Test fun aLostRemovalKeepsBothNamesAndReportsThem() {
        val server = openSsh()
        server.files["/d/stage"] = Node("new")
        server.names.requirePublishable("/d/target", "/d/stage")
        server.before["remove"] = { throw lost() }
        val error = assertThrows(FsException::class.java) { server.names.publish("/d/stage", "/d/target") }
        assertTrue(error.message, "/d/target" in error.message!! && "/d/stage" in error.message!!)
        assertEquals(mapOf("/d/stage" to "new", "/d/target" to "new"), server.texts())
        assertFalse(server.names.guaranteed)
    }

    @Test fun theStageStaysIfTheServerLinkedSomethingElse() {
        val server = openSsh()
        server.files["/d/stage"] = Node("new")
        server.names.requirePublishable("/d/target", "/d/stage")
        server.before["link"] = {
            server.before["lstat"] = { server.files["/d/target"] = Node("something else", time = 5) }
        }
        fails(FsError.IO) { server.names.publish("/d/stage", "/d/target") }
        assertEquals("new", server.texts()["/d/stage"])
    }

    @Test fun renamingNeverReplacesAFileTheServerHid() {
        for (server in safe()) {
            server.files["/d/mine"] = Node("mine")
            server.files["/d/name"] = Node("theirs")
            server.hidden += "/d/name"
            assertThrows(Exception::class.java) { server.names.rename("/d/mine", "/d/name") }
            assertEquals(mapOf("/d/mine" to "mine", "/d/name" to "theirs"), server.texts())
        }
    }

    @Test fun aRefusedRenameLeavesNoPlaceholder() {
        val server = sftpGo()
        server.files["/d/mine"] = Node("mine")
        server.names.requirePublishable("/d/name", null)
        server.before["rename"] = { throw SFTPException(StatusCode.PERMISSION_DENIED, "denied") }
        assertThrows(Exception::class.java) { server.names.rename("/d/mine", "/d/name") }
        assertEquals(mapOf("/d/mine" to "mine"), server.texts())
    }

    @Test fun aPlaceholderSomeoneFilledIsKept() {
        val server = sftpGo()
        server.files["/d/mine"] = Node("mine")
        server.names.requirePublishable("/d/name", null)
        server.before["rename"] = {
            server.files["/d/name"] = Node("theirs")
            throw SFTPException(StatusCode.PERMISSION_DENIED, "denied")
        }
        assertThrows(Exception::class.java) { server.names.rename("/d/mine", "/d/name") }
        assertEquals(mapOf("/d/mine" to "mine", "/d/name" to "theirs"), server.texts())
    }

    @Test fun foldersStillRenameOnEveryServer() {
        for (server in safe() + rclone()) {
            server.files["/d/old"] = Node("", FileMode.Type.DIRECTORY)
            server.names.rename("/d/old", "/d/new")
            assertEquals(setOf("/d/new"), server.files.keys)
        }
    }

    @Test fun theOriginalMovesAsideInOneRequest() {
        for (server in safe()) {
            server.files["/d/original"] = Node("old")
            server.names.setAside("/d/original", "/d/.fx-backup-1")
            assertEquals(mapOf("/d/.fx-backup-1" to "old"), server.texts())
            assertFalse("link" in server.calls || "create" in server.calls)
        }
    }

    @Test fun aFolderIsCheckedOncePerConnectionAndLeftClean() {
        for (server in safe()) {
            fun creates() = server.calls.count { it == "create" }
            server.names.requirePublishable("/d/one", null)
            assertEquals(emptyMap<String, String>(), server.texts())
            val once = creates()
            assertTrue("$once", once > 0)
            server.names.requirePublishable("/d/two", null)
            assertEquals(once, creates())
            // Another folder can be on other storage.
            server.names.requirePublishable("/e/one", null)
            assertEquals(2 * once, creates())
        }
    }

    @Test fun aJobChecksAFolderOnceForAllItsConnections() {
        val server = openSsh()
        fun creates() = server.calls.count { it == "create" }
        fun connection(profile: Any) = SftpNames(server, linksOffered = true, server.cancel, profile)
        val profile = Any()
        runBlocking {
            SftpChecks.forJob {
                connection(profile).requirePublishable("/d/one", null)
                val once = creates()
                connection(profile).requirePublishable("/d/two", null)
                assertEquals("A new connection of the same job", once, creates())
                connection(Any()).requirePublishable("/d/two", null)
                assertEquals("Another server, or an edited connection", 2 * once, creates())
            }
            val before = creates()
            SftpChecks.forJob { connection(profile).requirePublishable("/d/one", null) }
            assertTrue("The next job checks again", creates() > before)
        }
    }

    @Test fun aLostReplyDuringTheCheckDecidesNothing() {
        val server = sftpGo()
        server.before["rename"] = { throw lost() }
        assertThrows(SFTPException::class.java) { server.names.requirePublishable("/d/target", null) }
        server.files.clear()
        server.files["/d/stage"] = Node("new")
        server.files["/d/target"] = Node("theirs")
        server.hidden += "/d/target"
        assertThrows(Exception::class.java) { server.names.publish("/d/stage", "/d/target") }
        assertEquals("theirs", server.texts()["/d/target"])
    }

    /** Fails if [names] of files the server still has are missing from the error. */
    private fun assertNamed(error: Throwable?, names: Set<String>) =
        assertTrue("$names in $error", names.all { it in error?.message.orEmpty() })

    @Test fun aCheckThatFailsForAnotherReasonGivesThatErrorAndDecidesNothing() {
        val reasons = listOf(StatusCode.PERMISSION_DENIED, StatusCode.NO_SPACE_ON_FILESYSTEM, StatusCode.QUOTA_EXCEEDED,
            StatusCode.OP_UNSUPPORTED, StatusCode.FAILURE, StatusCode.CONNECITON_LOST)
        for (i in all().indices) for (reason in reasons) for ((request, last) in listOf("create" to 4, "rename" to 1)) {
            for (first in 1..last) {
                val server = all()[i]
                val label = "${server.links} $reason from $request $first"
                // From then on every such request fails, as on a disk that has just become full.
                server.onRequest = { name, nth -> if (name == request && nth >= first) throw SFTPException(reason, "no") }
                val error = runCatching { server.names.requirePublishable("/d/target", null) }.exceptionOrNull()
                // rclone is found out by its second create, so nothing later is sent.
                if (server.createReplaces && (request == "rename" || first > 2)) {
                    assertEquals(label, FsError.UNSUPPORTED, (error as FsException).error)
                    continue
                }
                assertEquals(label, reason, (error as? SFTPException)?.statusCode)
                assertEquals(label, emptyMap<String, String>(), server.texts())

                server.onRequest = { _, _ -> }
                val again = runCatching { server.names.requirePublishable("/d/target", null) }.exceptionOrNull()
                assertEquals(label, if (server.createReplaces) FsError.UNSUPPORTED else null, (again as FsException?)?.error)
                assertEquals(label, emptyMap<String, String>(), server.texts())
            }
        }
    }

    @Test fun aRefusalSaysWhatIsTrueWhereItAppears() {
        val server = rclone()
        server.files["/d/stage"] = Node("new")
        val reason = "can't protect existing files from being overwritten"
        for (attempt in listOf<() -> Unit>({ server.names.createFile("/d/target") },
            { server.names.requirePublishable("/d/target", null) }, { server.names.rename("/d/stage", "/d/target") })) {
            val error = fails(FsError.UNSUPPORTED, attempt)
            assertTrue(error.message, reason in error.message!! && "No file was changed" in error.message!!)
        }
        // Here the app has already made a stage, or moved the original to a backup.
        for (attempt in listOf<() -> Unit>({ server.names.requirePublishable("/d/target", "/d/stage") },
            { server.names.publish("/d/stage", "/d/target") })) {
            val error = fails(FsError.UNSUPPORTED, attempt)
            assertTrue(error.message, reason in error.message!! && "/d/stage" in error.message!!)
            assertFalse(error.message, "No file was changed" in error.message!!)
        }
        assertEquals(mapOf("/d/stage" to "new"), server.texts())
    }

    @Test fun cancelDuringTheCheckLeavesNoTestFile() {
        for (i in all().indices) for (at in 1..40) {
            val server = all()[i]
            server.onRequest = { _, _ -> if (server.calls.size == at) server.cancel.abort() }
            runCatching { server.names.requirePublishable("/d/target", null) }
            assertEquals("${server.links} request $at of ${server.calls}", emptyMap<String, String>(), server.texts())
            if (server.calls.size < at) break
            assertFalse("Cancel still closes the connection", server.connected)
        }
    }

    @Test fun cancelDuringARenameLeavesNoEmptyFile() {
        for (at in 1..40) {
            val server = sftpGo()
            server.names.requirePublishable("/d/name", null)
            server.files["/d/mine"] = Node("mine")
            server.calls.clear()
            server.onRequest = { _, _ -> if (server.calls.size == at) server.cancel.abort() }
            runCatching { server.names.rename("/d/mine", "/d/name") }
            assertTrue("request $at: ${server.texts()}",
                server.texts() == mapOf("/d/mine" to "mine") || server.texts() == mapOf("/d/name" to "mine"))
            if (server.calls.size < at) break
        }
    }

    @Test fun aRefusalStillNamesATestFileThatCannotBeRemoved() {
        val server = rclone()
        server.onRequest = { name, _ -> if (name == "remove") throw SFTPException(StatusCode.PERMISSION_DENIED, "no") }
        for (attempt in listOf<() -> Unit>({ server.names.createFile("/d/target") }, { server.names.checkNewFile("/d/target") })) {
            val left = server.texts()
            val note = told { fails(FsError.UNSUPPORTED, attempt) }
            if (left.isEmpty()) assertTrue(note, server.files.keys.all { it in note })
            else assertEquals("The result holds, and another check would leave more files", left, server.texts())
        }
        assertEquals(1, server.files.size)
    }

    @Test fun aConnectionLostDuringTheCheckNamesWhatMayRemain() {
        for (i in all().indices) for (at in 1..40) {
            val server = all()[i]
            server.onRequest = { _, _ -> if (server.calls.size == at) server.connected = false }
            var error: Throwable? = null
            val note = told { error = runCatching { server.names.requirePublishable("/d/target", null) }.exceptionOrNull() }
            if (server.calls.size < at) break
            val message = "$note ${error?.message}"
            assertTrue("${server.links} request $at: ${server.files.keys} in $message", server.files.keys.all { it in message })
        }
    }

    @Test fun aLostReplyToTheRenameNamesThePlaceholder() {
        for (request in listOf("create", "lstat", "rename")) {
            val server = sftpGo()
            server.names.requirePublishable("/d/name", null)
            server.files["/d/mine"] = Node("mine")
            server.calls.clear()
            server.onRequest = { name, nth ->
                if (name == request && (name != "lstat" || nth == 3)) {
                    if (name == "create") server.files["/d/name"] = Node("")
                    server.connected = false
                }
            }
            val error = runCatching { server.names.rename("/d/mine", "/d/name") }.exceptionOrNull()
            assertEquals(request, mapOf("/d/mine" to "mine", "/d/name" to ""), server.texts())
            assertNamed(error, server.files.keys)
        }
    }

    /** The server stops answering and the user cancels, through the same pool that runs every operation. */
    @Test fun aCancelTheServerNeverAnswersEndsSoonAndStillNamesTheFile() {
        val server = Server(Links.WORK, renameReplaces = false, graceMillis = 50)
        val user = RemoteCancellation()
        server.onRequest = { _, _ ->
            if (server.calls.size == 2) {
                user.cancel()
                assertTrue("Cancel must not wait for the server", server.closed.await(5, TimeUnit.SECONDS))
            }
        }
        val error = connected(server) { fs ->
            runCatching { user.run { fs.createFile(at("/d"), "target") } }.exceptionOrNull()
        }
        assertEquals(1, server.files.size)
        assertNamed(error, server.files.keys)
    }
}
