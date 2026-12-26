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
        override fun stat(path: String): RemoteStat {
            val old = files.getValue(path) == "old"
            val entry = RemoteStat(path, path.substringAfterLast('/'), EntryType.FILE,
                size = files.getValue(path).length.toLong(), modified = if (old) 1L else 2L,
                inode = if (protocol != Protocol.SMB) null else if (old) 11L else 22L)
            if (path != "/published") return entry
            events += "stat"
            return when (failAt) {
                "lost" -> throw FsException(FsError.DISCONNECTED, "connection closed")
                "wrong" -> entry.copy(path = "/other")
                "changed" -> entry.copy(size = 99)
                else -> entry
            }
        }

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
            if (protocol == Protocol.SFTP) sftpRenameExclusive(to, { to in files }, ::move) else move()
        }

        override fun deleteBackup(path: String, expected: Entry) {
            events += "cleanup"
            assertEquals("/saved", path)
            assertEquals("saved", expected.name)
            assertEquals(3L, expected.size)
            assertEquals(1L, expected.modified)
            assertEquals(if (protocol == Protocol.SMB) 11L else null, expected.inode)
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

    @Test fun creationReceiptUsesThePinnedSessionAndFailsClosedOnAmbiguity() {
        val pool = SessionPool({ error("must use the pinned session") }, noCredentials)
        try {
            val fs = RemoteFileSystem(pool)
            val stage = Location.Remote("sftp", "/stage")
            val target = stage.copy(path = "/published")
            for (case in listOf("lost", "wrong", "changed", "ok")) {
                val session = FakeSession(Protocol.SFTP, case)
                val publisher = fs.sessionPublisher(stage, session)
                val result = runCatching {
                    publisher.publish(stage, "published") { receipt ->
                        session.events += "receipt"
                        assertEquals(target, receipt.location)
                        assertEquals(3L, receipt.size)
                    }
                }
                assertEquals("new", session.files["/published"])
                assertFalse("/stage" in session.files)
                if (case == "ok") {
                    assertEquals(target, result.getOrThrow())
                    assertEquals(listOf("publish", "stat", "receipt"), session.events)
                } else {
                    val error = result.exceptionOrNull() as FsException
                    assertEquals(FsError.IO, error.error)
                    assertTrue(listOf("Ambiguous", "stage", "published").all { it in error.message!! })
                    assertEquals(listOf("publish", "stat"), session.events)
                }
            }
        } finally {
            pool.shutdown()
        }
    }

    @Test fun sftpAndSmbKeepRecoverableVersionsAcrossEveryPublicationBoundary() {
        val pool = SessionPool({ error("must use the pinned session") }, noCredentials)
        try {
            val fs = RemoteFileSystem(pool)
            for (protocol in listOf(Protocol.SFTP, Protocol.SMB)) {
                fun at(name: String) = Location.Remote(protocol.name, "/$name")
                val original = Entry(at("target"), "target", EntryType.FILE, size = 3, modified = 1,
                    inode = if (protocol == Protocol.SMB) 11L else null)
                val stage = Entry(at("stage"), "stage", EntryType.FILE, size = 3, modified = 2,
                    inode = if (protocol == Protocol.SMB) 22L else null)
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

    @Test fun everyCheckBeforePublicationKnowsTheStage() {
        val pool = SessionPool({ error("must use the pinned session") }, noCredentials)
        try {
            val checked = mutableListOf<String>()
            val files = FakeSession(Protocol.SFTP, "ok")
            val session = object : ProtocolSession by files {
                override fun checkPublish(path: String, expected: Entry, staged: String) { checked += "$path $staged" }
            }
            val stage = Location.Remote("sftp", "/stage")
            val original = Entry(stage.copy(path = "/target"), "target", EntryType.FILE, size = 3, modified = 1)
            RemoteFileSystem(pool).sessionPublisher(stage, session).replace(stage, original, "saved")
            assertEquals(setOf("/target /stage", "/stage /stage", "/saved /stage"), checked.toSet())
        } finally {
            pool.shutdown()
        }
    }

    @Test fun anUnreachableServerNeverCountsAsRefusingOccupiedNames() {
        val pool = SessionPool({ null }, noCredentials)
        try {
            assertTrue(RemoteFileSystem(pool).capabilities(Location.Remote("gone", "/")).mayOverwrite)
        } finally {
            pool.shutdown()
        }
    }

    @Test fun recordedVersionCleanupFallsBackToValidatorOnlyOverrides() {
        // Sessions written against the (path, etag) form keep their own checks when
        // publication passes the recorded backup entry.
        val calls = mutableListOf<String>()
        val legacy = object : ProtocolSession {
            override val alive = true
            override fun capabilities() = sftpCapabilities(true, false)
            override fun stat(path: String) = error("unexpected stat")
            override fun openInput(path: String, offset: Long) = error("unexpected read")
            override fun rename(from: String, to: String) = error("unexpected rename")
            override fun deleteBackup(path: String, etag: String?) { calls += "$path $etag" }
            override fun delete(path: String) = error("unexpected ordinary delete")
            override fun openOutput(path: String, append: Boolean) = error("unexpected write")
            override fun list(path: String) = error("unexpected listing")
            override fun mkdir(path: String) = error("unexpected mkdir")
            override fun createFile(path: String) = error("unexpected create")
            override fun close() {}
        }
        legacy.deleteBackup("/saved", Entry(Location.Remote("dav", "/saved"), "saved", EntryType.FILE, etag = "\"v1\""))
        legacy.deleteBackup("/other", null)
        assertEquals(listOf("/saved \"v1\"", "/other null"), calls)
    }
}
