// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import net.schmizz.sshj.sftp.Response.StatusCode
import org.junit.Assert.*
import org.junit.Test

/** ADR-0018: a change of mode, owner or time applies to the chosen entry, never to one it links to. */
class SftpAttributesTest {
    private val conn = Connection("attributes", Protocol.SFTP, "label", "server.invalid", username = "me")
    private val plain = setOf("posix-rename@openssh.com")
    private val extended = plain + "lsetstat@openssh.com"
    private val path = "/dest/name"
    private val other = "/dest/other"

    private class Change(val name: String, val apply: (SftpSession, String) -> Unit)

    private val changes = listOf(
        Change("time") { session, path -> assertTrue(session.setModified(path, 1_700_000_000_000)) },
        Change("mode") { session, path -> session.setMode(path, 384) },
        Change("owner") { session, path -> session.setOwner(path, 7, null) },
    )

    private fun server(extensions: Set<String>) = FakeSftpServer(extensions).apply {
        for (name in listOf(path, other)) files[name] = FakeSftpServer.Node("content".toByteArray()).apply { accessed = 5 }
    }

    private fun values(node: FakeSftpServer.Node) = listOf<Any>(node.mode, node.time, node.accessed, node.uid, node.gid)
    private val untouched = values(server(plain).files.getValue(path))

    private fun session(server: FakeSftpServer, block: (SftpSession) -> Unit) =
        SftpSession(conn, server.client()).use { server.requests.clear(); block(it) }

    private fun each(vararg offered: Set<String>, block: (Change, FakeSftpServer, SftpSession) -> Unit) {
        for (extensions in offered) for (change in changes) {
            val server = server(extensions)
            session(server) { block(change, server, it) }
        }
    }

    private fun changed(change: Change, before: List<Any> = untouched): List<Any> = before.toMutableList().apply {
        when (change.name) {
            "time" -> this[1] = 1_700_000_000L
            "mode" -> this[0] = 384
            else -> this[3] = 7
        }
    }

    @Test fun linkIsRefusedAndItsTargetIsUntouched() = each(plain, extended) { change, server, session ->
        server.files[path] = server.link(other)
        val error = assertThrows(change.name, FsException::class.java) { change.apply(session, path) }
        assertEquals(FsError.UNSUPPORTED, error.error)
        assertTrue(error.userMessage, "\"name\" is a link" in error.userMessage)
        assertEquals(listOf("lstat $path"), server.requests)
        assertEquals(change.name, untouched, values(server.files.getValue(other)))
    }

    @Test fun entryWithoutATypeIsRefused() = each(plain, extended) { change, server, session ->
        server.reportsType = false
        val error = assertThrows(change.name, FsException::class.java) { change.apply(session, path) }
        assertEquals(FsError.UNSUPPORTED, error.error)
        assertEquals(listOf("lstat $path"), server.requests)
        assertEquals(untouched, values(server.files.getValue(path)))
    }

    @Test fun linkSwappedInAfterTheCheckIsNotFollowed() = each(extended) { change, server, session ->
        server.afterLstat = { if (it == path) server.files[path] = server.link(other) }
        if (change.name == "mode") {
            // The server does not say why it failed. The second look finds the link.
            val error = assertThrows(FsException::class.java) { change.apply(session, path) }
            assertTrue(error.userMessage, "is a link" in error.userMessage)
        } else change.apply(session, path)
        assertEquals(change.name, untouched, values(server.files.getValue(other)))
        assertTrue(server.requests.none { it.startsWith("setstat") })
        // One swap must not make the session give up the safe request.
        server.requests.clear()
        change.apply(session, other)
        assertEquals(listOf("lstat $other", "lsetstat $other"), server.requests)
    }

    @Test fun unavailableRequestFallsBackAfterANewCheckAndIsRemembered() {
        for (refusal in listOf(StatusCode.OP_UNSUPPORTED, StatusCode.FAILURE, StatusCode.PERMISSION_DENIED))
            each(extended) { change, server, session ->
                server.lsetstatRefusal = { refusal }
                change.apply(session, path)
                assertEquals("$refusal ${change.name}", changed(change), values(server.files.getValue(path)))
                assertEquals(listOf("lstat $path", "lsetstat $path"), server.requests.take(2))
                assertEquals(listOf("lstat $path", "setstat $path"), server.requests.takeLast(2))
                server.requests.clear()
                change.apply(session, other)
                assertEquals(listOf("lstat $other", "setstat $other"), server.requests)
            }
    }

    /** Older C libraries cannot change a mode without following links, but can change times and owners. */
    @Test fun refusedModeLeavesTheOtherChangesOnTheSafeRequest() {
        val server = server(extended)
        server.lsetstatRefusal = { if (it and 4 != 0) StatusCode.FAILURE else null }
        session(server) { session ->
            session.setMode(path, 384)
            server.requests.clear()
            session.setModified(path, 1_700_000_000_000)
            session.setOwner(path, null, 7)
            assertEquals(List(2) { listOf("lstat $path", "lsetstat $path") }.flatten(), server.requests)
        }
    }

    @Test fun changeTheAccountMayNotMakeIsNotSentAgain() = each(extended) { change, server, session ->
        server.lsetstatRefusal = { if (it != 0) StatusCode.PERMISSION_DENIED else null }
        repeat(2) {
            val error = assertThrows(change.name, FsException::class.java) { change.apply(session, path) }
            assertEquals(FsError.ACCESS_DENIED, error.error)
        }
        assertTrue(server.requests.none { it.startsWith("setstat") })
        assertEquals(untouched, values(server.files.getValue(path)))
    }

    @Test fun filesAndFoldersChangeAndKeepTheirOtherValues() = each(plain, extended) { change, server, session ->
        val request = if (server.extensions == plain) "setstat" else "lsetstat"
        for (target in listOf(path, "/dest")) {
            val node = server.files[target] ?: server.folders.getValue(target)
            val before = values(node)
            server.requests.clear()
            change.apply(session, target)
            assertEquals("${change.name} $target", changed(change, before), values(node))
            assertEquals(listOf("lstat $target", "$request $target"), server.requests)
        }
    }

    @Test fun replacedFileKeepsItsModeAndALinkInPlaceOfTheNewOneIsRefused() {
        for (extensions in listOf(plain, extended)) {
            val server = server(extensions)
            server.files.getValue(path).mode = 384
            session(server) { session ->
                session.replaceContents(path) { it.write(1) }
                val original = server.files.getValue(path)
                assertEquals(384, original.mode)
                assertEquals(1, original.data.size)
                assertThrows(FsException::class.java) {
                    session.replaceContents(path) {
                        it.write(2)
                        server.files[server.files.keys.single { name -> name.endsWith(".tmp") }] = server.link(other)
                    }
                }
                assertSame(original, server.files[path])
                assertEquals(untouched, values(server.files.getValue(other)))
            }
        }
    }
}
