// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import org.junit.Assert.*
import org.junit.Test

class PublicationAdapterTest {
    private class FakeSession(val protocol: Protocol, val failAt: String) : ProtocolSession {
        val files = mutableMapOf("/target" to "old", "/stage" to "new")
        val events = mutableListOf<String>()
        override val alive = true
        override fun capabilities() = if (protocol == Protocol.SFTP) sftpCapabilities(true, false) else smbCapabilities("3")
        override fun validateComponent(name: String) {
            if (protocol == Protocol.SMB) validateSmbName(name) else super.validateComponent(name)
        }
        override fun stat(path: String) = RemoteStat(path, path.substringAfterLast('/'), EntryType.FILE,
            size = files.getValue(path).length.toLong(), modified = if (files[path] == "old") 1L else 2L)

        override fun openInput(path: String, offset: Long) = files.getValue(path).byteInputStream()
        override fun rename(from: String, to: String) {
            val step = when (from) {
                "/target" -> "backup"
                "/stage" -> "publish"
                "/saved" -> "rollback"
                else -> error("Unexpected source $from")
            }
            events += step
            if (step == failAt || (step == "publish" && failAt == "rollback")) throw FsException(FsError.IO, step)
            fun move() {
                if (files.putIfAbsent(to, files.getValue(from)) != null) throw FsException(FsError.EXISTS, to)
                files.remove(from)
            }
            if (protocol == Protocol.SFTP) sftpRenameExclusive(to, { to in files }) { flags ->
                assertTrue(flags.isEmpty())
                move()
            } else move()
        }

        override fun deleteBackup(path: String, etag: String?) {
            events += "cleanup"
            assertEquals("/saved", path)
            if (failAt == "cleanup") throw FsException(FsError.IO, "cleanup")
            assertEquals("old", files.remove(path))
        }

        override fun delete(path: String) = error("unexpected ordinary delete")
        override fun openOutput(path: String, append: Boolean) = error("unexpected write")
        override fun list(path: String) = error("unexpected listing")
        override fun mkdir(path: String) = error("unexpected mkdir")
        override fun createFile(path: String) = error("unexpected create")
        override fun close() {}
    }

    private val noCredentials = object : RemoteCredentials {
        override fun password(c: Connection, retry: Boolean) = error("unexpected reconnect")
        override fun privateKey(c: Connection, retry: Boolean) = error("unexpected reconnect")
        override fun passphrase(c: Connection, retry: Boolean) = error("unexpected reconnect")
        override fun rejected(c: Connection, password: Boolean, privateKey: Boolean, passphrase: Boolean) = error("rejected")
        override fun trustNewHostKey(c: Connection, key: TrustedHostKey) = error("unexpected reconnect")
    }

    @Test fun sftpAndSmbKeepRecoverableVersionsAcrossEveryPublicationBoundary() {
        val pool = SessionPool({ error("must use the pinned session") }, noCredentials)
        try {
            val fs = RemoteFileSystem(pool)
            for (protocol in listOf(Protocol.SFTP, Protocol.SMB)) {
                fun at(name: String) = Location.Remote(protocol.name, "/$name")
                val original = Entry(at("target"), "target", EntryType.FILE, size = 3, modified = 1)
                val stage = Entry(at("stage"), "stage", EntryType.FILE, size = 3, modified = 2)
                for (step in listOf("stage", "backup", "original", "publish", "rollback", "verify", "commit", "cleanup", "ok")) {
                    val session = FakeSession(protocol, step)
                    val publisher = fs.sessionPublisher(at("stage"), session)
                    val result = runCatching {
                        publisher.replace(stage.location, original, "saved",
                            expectedStage = if (step == "stage") stage.copy(size = 4) else stage,
                            verifyOriginal = { location, open ->
                                session.events += "original"
                                assertEquals(at("saved"), location)
                                assertEquals("old", open().use { String(it.readBytes()) })
                                if (step == "original") throw FsException(FsError.IO, step)
                            },
                            verifyPublished = { location, open ->
                                session.events += "verify"
                                assertEquals(at("target"), location)
                                assertEquals("new", open().use { String(it.readBytes()) })
                                if (step == "verify") throw FsException(FsError.IO, step)
                            },
                            onCommitted = {
                                assertEquals("old", session.files["/saved"])
                                assertEquals(2L, it.modified)
                                session.events += "commit"
                                if (step == "commit") throw FsException(FsError.IO, step)
                            })
                    }
                    if (step == "ok") assertEquals(original.location, result.getOrThrow())
                    else assertTrue("$protocol $step: ${result.exceptionOrNull()}", result.exceptionOrNull() is FsException)
                    assertEquals("$protocol $step", when (step) {
                        "stage", "backup", "original", "publish" -> mapOf("/stage" to "new", "/target" to "old")
                        "rollback" -> mapOf("/stage" to "new", "/saved" to "old")
                        "ok" -> mapOf("/target" to "new")
                        else -> mapOf("/target" to "new", "/saved" to "old")
                    }, session.files)
                    val order = listOf("backup", "original", "publish", "verify", "commit", "cleanup")
                    assertEquals("$protocol $step", when (step) {
                        "stage" -> emptyList()
                        "original" -> order.take(2) + "rollback"
                        "publish", "rollback" -> order.take(3) + "rollback"
                        "ok" -> order
                        else -> order.take(order.indexOf(step) + 1)
                    }, session.events)
                }
            }
        } finally {
            pool.shutdown()
        }
    }
}
