// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.fs

import dev.muntedcrocodile.filexplorer.remote.sftpCapabilities
import dev.muntedcrocodile.filexplorer.remote.smbCapabilities
import dev.muntedcrocodile.filexplorer.remote.webDavCapabilities
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class PublicationTest {
    private val local = LocalFileSystem.localCapabilities(shared = true, writable = true)
    private val sftp = sftpCapabilities(posixRename = true, hardlink = false)
    private val smb = smbCapabilities("3.1.1")
    private val dav = webDavCapabilities()

    private val dir = Location.Local("/dir")
    private fun at(name: String) = Location.Local("/dir/$name")
    private fun file(name: String, id: Long) = Entry(at(name), name, EntryType.FILE, inode = id, device = 7)

    private class Namespace(val caps: Capabilities) {
        val items = mutableMapOf<Location, Entry>()
        var failPublish = false
        var race = false
        val backend = SiblingPublisher(caps, items::getValue, move = { e, name ->
            val to = Location.Local("/dir/$name")
            if (e.name == "stage" && failPublish) {
                if (race) items[to] = e.copy(location = to, name = name, inode = 3)
                throw FsException(FsError.IO, "injected failure")
            }
            if (to in items) throw FsException(FsError.EXISTS, name)
            items[to] = items.remove(e.location)!!.copy(location = to, name = name, changed = 12)
            to
        }, remove = { items.remove(it.location) })
    }

    private fun exercise(caps: Capabilities) {
        assertTrue(caps.publishNoReplace)
        assertTrue(caps.recoverableReplace)
        val fs = Namespace(caps)
        val stage = file("stage", 1)
        val old = file("target", 2)
        fs.items[stage.location] = stage
        fs.items[old.location] = old
        val conflict = assertThrows(FsException::class.java) { fs.backend.publish(stage.location, old.name) }
        assertEquals(FsError.EXISTS, conflict.error)
        assertEquals(old, fs.items[old.location])
        fs.failPublish = true
        assertThrows(FsException::class.java) { fs.backend.replace(stage.location, old, "backup") }
        assertEquals(2L, fs.items[old.location]?.inode)
        assertEquals(stage, fs.items[stage.location])
        assertFalse(at("backup") in fs.items)
        fs.failPublish = false
        fs.backend.replace(stage.location, fs.items.getValue(old.location), "backup")
        assertEquals(1L, fs.items[old.location]?.inode)
        assertEquals(setOf(old.location), fs.items.keys)
    }

    @Test fun localPublishAndRecovery() = exercise(local)
    @Test fun smbPublishAndRecovery() = exercise(smb)
    @Test fun sftpPublishAndRecovery() = exercise(sftp)
    @Test fun webDavPublishAndRecovery() = exercise(dav)

    @Test fun unsupportedBackendsRefuseBeforeTouchingAnything() {
        val readOnly = LocalFileSystem.localCapabilities(shared = false, writable = false)
        for (caps in listOf(readOnly, sftpCapabilities(false, true), Capabilities())) {
            assertFalse(caps.publishNoReplace)
            assertFalse(caps.recoverableReplace)
            val fs = Namespace(caps)
            val ex = assertThrows(FsException::class.java) { fs.backend.publish(at("stage"), "target") }
            assertEquals(FsError.UNSUPPORTED, ex.error)
            assertThrows(FsException::class.java) { fs.backend.replace(at("stage"), file("target", 1), "backup") }
        }
    }

    @Test fun failedRestoreDoesNotClobberARacingEntry() {
        val fs = Namespace(local)
        val old = file("target", 2)
        fs.items[at("stage")] = file("stage", 1)
        fs.items[old.location] = old
        fs.failPublish = true
        fs.race = true
        val e = assertThrows(FsException::class.java) { fs.backend.replace(at("stage"), old, "saved") }
        assertTrue(e.message!!.contains("saved"))
        assertEquals(3L, fs.items[old.location]?.inode)
        assertEquals(2L, fs.items[at("saved")]?.inode)
    }

    @Test fun changedVersionAndUnsupportedTypesRefuseBeforeBackup() {
        val fs = Namespace(smb)
        val old = file("target", 2).copy(device = null, inode = null, etag = "\"v1\"")
        fs.items[old.location] = old
        for (type in listOf(EntryType.SYMLINK, EntryType.FIFO, EntryType.DIRECTORY)) {
            fs.items[at("stage")] = file("stage", 1).copy(type = type)
            assertThrows(FsException::class.java) { fs.backend.replace(at("stage"), old, "saved") }
        }
        fs.items[at("stage")] = file("stage", 1)
        assertThrows(FsException::class.java) {
            fs.backend.replace(at("stage"), old.copy(etag = "\"stale\""), "saved")
        }
        assertEquals(old, fs.items[old.location])
        assertFalse(at("saved") in fs.items)
    }

    private inner class Documents : FileSystem {
        val bytes = mutableMapOf<Location, ByteArray>(at("stage") to byteArrayOf(1, 2))
        var corrupt = false
        override fun handles(location: Location) = true
        override fun parent(location: Location) = dir
        override fun child(dir: Location, name: String) = at(name)
        override fun stat(location: Location) = Entry(location, location.name, EntryType.FILE,
            bytes.getValue(location).size.toLong(), synthetic = setOf("deletable"))
        override fun capabilities(location: Location) =
            documentCapabilities(Entry(dir, "dir", EntryType.DIRECTORY, synthetic = setOf("writable")))
        override fun openInput(location: Location, offset: Long) = bytes.getValue(location).inputStream()
        override fun openOutput(location: Location) = object : ByteArrayOutputStream() {
            override fun close() { bytes[location] = if (corrupt) byteArrayOf(3, 4) else toByteArray() }
        }
        override fun createFile(dir: Location, name: String): Location {
            if (at(name) in bytes) throw FsException(FsError.EXISTS, name)
            bytes[at(name)] = byteArrayOf()
            return at(name)
        }
        override fun delete(location: Location) { bytes.remove(location) }
        override fun rename(location: Location, newName: String) = error("SAF must not rename over a sibling")
        override fun list(dir: Location) = error("unused")
        override fun createDirectory(dir: Location, name: String) = error("unused")
    }

    @Test fun documentCreationVerifiesBeforeConsumingStageAndNeverReplaces() {
        val fs = Documents()
        assertTrue(fs.capabilities(dir).publishNoReplace)
        assertFalse(fs.capabilities(dir).recoverableReplace)
        fs.bytes[at("target")] = byteArrayOf(9)
        assertThrows(FsException::class.java) { fs.publishDocument(dir, at("stage"), "target") }
        assertThrows(FsException::class.java) { fs.replaceRecoverably(at("stage"), fs.stat(at("target"))) }
        assertArrayEquals(byteArrayOf(9), fs.bytes[at("target")])
        fs.corrupt = true
        assertThrows(FsException::class.java) { fs.publishDocument(dir, at("stage"), "new") }
        assertFalse(at("new") in fs.bytes)
        fs.corrupt = false
        fs.publishDocument(dir, at("stage"), "new")
        assertArrayEquals(byteArrayOf(1, 2), fs.bytes[at("new")])
        assertFalse(at("stage") in fs.bytes)
    }
}
