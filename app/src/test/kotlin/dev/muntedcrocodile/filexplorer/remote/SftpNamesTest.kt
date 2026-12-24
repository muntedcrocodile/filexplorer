// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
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

/** The servers below behave as OpenSSH 9.2, SFTPGo 2.6.6 and rclone 1.71.2 did when tried by hand. */
class SftpNamesTest {
    private class Node(val text: String, val type: FileMode.Type = FileMode.Type.REGULAR, val time: Long = 1)

    private enum class Links { WORK, FAIL, UNSUPPORTED, ABSENT }

    private class Server(
        val links: Links, val renameReplaces: Boolean, val createReplaces: Boolean = false,
    ) : SftpRequests {
        val files = sortedMapOf<String, Node>()
        val calls = mutableListOf<String>()
        /** Names that LSTAT wrongly reports as free, as a server answering from a cache does. */
        val hidden = mutableSetOf<String>()
        /** Runs just before the named request, for example another program taking the name. */
        val before = mutableMapOf<String, () -> Unit>()

        private fun call(name: String) {
            calls += name
            before.remove(name)?.invoke()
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
            if (path in files && !createReplaces) refuse()
            files[path] = Node("", time = 9)
        }
        override fun rename(from: String, to: String) {
            call("rename")
            val node = files[from] ?: refuse(StatusCode.NO_SUCH_FILE)
            if (to in files && (!renameReplaces || node.type == FileMode.Type.DIRECTORY)) refuse()
            files[to] = files.remove(from)!!
        }
        override fun link(existing: String, path: String) {
            call("link")
            if (links == Links.UNSUPPORTED) refuse(StatusCode.OP_UNSUPPORTED)
            if (links != Links.WORK || path in files) refuse()
            files[path] = files.getValue(existing)
        }
        override fun remove(path: String) {
            call("remove")
            if (files.remove(path) == null) refuse(StatusCode.NO_SUCH_FILE)
        }

        val names = SftpNames(this, linksOffered = links != Links.ABSENT)
        fun texts() = files.mapValues { it.value.text }
    }

    private fun openSsh() = Server(Links.WORK, renameReplaces = false)
    private fun openSshWithoutLinks() = Server(Links.FAIL, renameReplaces = false)
    private fun sftpGo() = Server(Links.ABSENT, renameReplaces = true)
    private fun rclone() = Server(Links.UNSUPPORTED, renameReplaces = true, createReplaces = true)
    /** Offers links that work, but its RENAME replaces. */
    private fun linkingButReplacing() = Server(Links.WORK, renameReplaces = true)
    private fun safe() = listOf(openSsh(), openSshWithoutLinks(), sftpGo(), linkingButReplacing())

    private fun lost() = SFTPException("Connection reset")
    private fun fails(error: FsError, block: () -> Unit) =
        assertThrows(FsException::class.java) { block() }.also { assertEquals(it.message, error, it.error) }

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
        fails(FsError.UNSUPPORTED) { server.names.requireSafe("/d/target") }
        fails(FsError.UNSUPPORTED) { server.names.publish("/d/stage", "/d/target") }
        fails(FsError.UNSUPPORTED) { server.names.rename("/d/stage", "/d/target") }
        assertEquals(before, server.texts())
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
        val failure = lost()
        server.before["link"] = { server.files["/d/target"] = server.files.getValue("/d/stage"); throw failure }
        assertSame(failure, assertThrows(SFTPException::class.java) { server.names.publish("/d/stage", "/d/target") })
        assertFalse("rename" in server.calls)
        assertEquals(mapOf("/d/stage" to "new", "/d/target" to "new"), server.texts())
    }

    @Test fun aLostRemovalKeepsBothNamesAndReportsThem() {
        val server = openSsh()
        server.files["/d/stage"] = Node("new")
        server.before["remove"] = { throw lost() }
        val error = assertThrows(FsException::class.java) { server.names.publish("/d/stage", "/d/target") }
        assertTrue(error.message, "/d/target" in error.message!! && "/d/stage" in error.message!!)
        assertEquals(mapOf("/d/stage" to "new", "/d/target" to "new"), server.texts())
        assertFalse(server.names.guaranteed)
    }

    @Test fun theStageStaysIfTheServerLinkedSomethingElse() {
        val server = openSsh()
        server.files["/d/stage"] = Node("new")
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

    @Test fun theServerIsCheckedOncePerConnectionAndLeftClean() {
        for (server in safe()) {
            server.names.requirePublishable("/d/one", null)
            assertEquals(emptyMap<String, String>(), server.texts())
            val creates = server.calls.count { it == "create" }
            assertTrue("$creates", creates > 0)
            server.names.requirePublishable("/e/two", null)
            assertEquals(creates, server.calls.count { it == "create" })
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
}
