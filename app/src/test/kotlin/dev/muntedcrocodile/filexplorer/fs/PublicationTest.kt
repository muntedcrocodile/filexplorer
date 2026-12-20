// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.fs

import dev.muntedcrocodile.filexplorer.remote.sftpCapabilities
import dev.muntedcrocodile.filexplorer.remote.smbCapabilities
import dev.muntedcrocodile.filexplorer.remote.validateSmbName
import dev.muntedcrocodile.filexplorer.remote.webDavCapabilities
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class PublicationTest {
    private val local = LocalFileSystem.localCapabilities(shared = true, writable = true, supported = true)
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

    @Test fun smbValidatesStageDestinationAndBackupBeforeAnyMove() {
        val fs = SiblingPublisher(smb, stat = { file(it.name, 1) }, move = { _, _ -> error("premature move") },
            remove = { error("premature delete") }, validateComponent = ::validateSmbName)
        val bad = "notes\\draft.txt"
        assertThrows(FsException::class.java) { fs.publish(at("stage"), bad) }
        assertThrows(FsException::class.java) { fs.replace(at(bad), file("old", 1), "saved") }
        assertThrows(FsException::class.java) { fs.replace(at("stage"), file(bad, 1), "saved") }
        assertThrows(FsException::class.java) { fs.replace(at("stage"), file("old", 1), bad) }
    }

    private inner class Moves(val source: Entry, var code: Int = 22) : LocalMoveOps {
        val entries = mutableMapOf("a" to source)
        val calls = mutableListOf<String>()
        var linkError = 0
        var afterReserve: () -> Unit = {}
        var beforeRename: () -> Unit = {}
        var afterLink: () -> Unit = {}
        fun move(owned: Boolean = false) = moveExclusive("a", "b", owned)
        override fun noReplace(from: String, to: String) = code
        override fun stat(name: String) = entries.getValue(name)
        override fun fail(path: String, code: Int): Nothing =
            throw FsException(if (code == 17) FsError.EXISTS else FsError.IO, path)
        override fun link(from: String, to: String): Int {
            calls.add("link")
            if (linkError == 0) {
                if (entries.putIfAbsent(to, stat(from)) != null) return 17
                afterLink()
            }
            return linkError
        }
        override fun reserve(name: String, directory: Boolean): Reservation {
            calls.add(if (directory) "mkdir" else "open")
            val placeholder = file(name, 42).copy(size = 0, type = if (directory) EntryType.DIRECTORY else EntryType.FILE)
            if (entries.putIfAbsent(name, placeholder) != null) fail(name, 17)
            afterReserve()
            return Reservation(7, 42, directory)
        }
        override fun rename(from: String, to: String) {
            calls.add("rename")
            beforeRename()
            entries[to] = entries.remove(from)!!
        }
        override fun unlink(name: String, directory: Boolean) {
            calls.add(if (directory) "rmdir:$name" else "unlink:$name")
            entries.remove(name)
        }
    }

    @Test fun exclusiveErrnoDispatchAndFileReservation() {
        val file = file("a", 1)
        val collision = Moves(file, 17)
        assertEquals(FsError.EXISTS, assertThrows(FsException::class.java) { collision.move(true) }.error)
        assertTrue(collision.calls.isEmpty())
        for (code in listOf(22, 38)) {
            val public = Moves(file, code)
            public.move()
            assertEquals(listOf("open", "rename"), public.calls)
            assertEquals(file, public.entries["b"])
        }
        for (linkFailure in listOf(1, 18, 38, 95)) {
            val stage = Moves(file).apply { linkError = linkFailure }
            stage.move(true)
            assertEquals(listOf("link", "open", "rename"), stage.calls)
        }
        val linked = Moves(file)
        linked.move(true)
        assertEquals(listOf("link", "unlink:a"), linked.calls)
        val raced = Moves(file)
        raced.afterLink = { raced.entries["a"] = file.copy(inode = 2) }
        assertThrows(FsException::class.java) { raced.move(true) }
        assertEquals(2L, raced.entries["a"]?.inode)
        assertEquals(1L, raced.entries["b"]?.inode)
    }

    @Test fun cleanupIsRestrictedToOwnedFileOrDirectoryReservation() {
        for (directory in listOf(false, true)) {
            val source = file("a", 1).copy(type = if (directory) EntryType.DIRECTORY else EntryType.FILE)
            val example = Moves(source)
            example.beforeRename = { throw FsException(FsError.NOT_EMPTY, "added child") }
            assertThrows(FsException::class.java) { example.move() }
            assertEquals(if (directory) "mkdir" else "open", example.calls.first())
            assertEquals(if (directory) "rmdir:b" else "unlink:b", example.calls.last())
            assertEquals(source, example.entries["a"])
            val race = Moves(source)
            race.afterReserve = { race.entries["b"] = file("b", 77) }
            assertThrows(FsException::class.java) { race.move() }
            assertEquals(1, race.calls.size)
            assertEquals(77L, race.entries["b"]?.inode)
            val occupied = Moves(source)
            occupied.entries["b"] = file("b", 88)
            assertEquals(FsError.EXISTS, assertThrows(FsException::class.java) { occupied.move() }.error)
            assertEquals(88L, occupied.entries["b"]?.inode)
        }
    }

    @Test fun symlinkIsPublishedAsALink() {
        val link = file("a", 1).copy(type = EntryType.SYMLINK, linkTarget = "original")
        val fs = Moves(link)
        fs.move(true)
        assertEquals(link, fs.entries["b"])
        assertEquals(listOf("open", "rename"), fs.calls)
    }

    @Test fun unavailableProbeAndUnimplementedHookDeclinePublication() {
        assertFalse(LocalFileSystem.localCapabilities(true, true, false).publishNoReplace)
        assertFalse(LocalFileSystem.localCapabilities(true, true, false).recoverableReplace)
        assertEquals(FsError.UNSUPPORTED, assertThrows(FsException::class.java) {
            Documents().publishNoReplace(at("stage"), "new")
        }.error)
    }

    @Test fun occupiedBackupAndPostPublishFailuresPreserveBothVersions() {
        val stage = file("stage", 1)
        val old = file("old", 2)
        val ns = Namespace(local)
        ns.items.putAll(listOf(stage, old, file("saved", 3)).associateBy { it.location })
        assertThrows(FsException::class.java) { ns.backend.replace(stage.location, old, "saved") }
        assertEquals(setOf(1L, 2L, 3L), ns.items.values.map { it.inode }.toSet())
        for (verify in listOf(false, true)) {
            val items = mutableMapOf(stage.location to stage, old.location to old)
            val publisher = SiblingPublisher(local, { key ->
                if (verify && key == old.location && stage.location !in items) error("verification")
                items.getValue(key)
            }, { e, name ->
                items.remove(e.location)
                items[at(name)] = e.copy(location = at(name), name = name)
                at(name)
            }, { error("cleanup") })
            val ex = assertThrows(FsException::class.java) { publisher.replace(stage.location, old, "saved") }
            assertTrue(ex.message!!.contains(if (verify) "Could not verify" else "cleanup failed"))
            assertTrue(ex.message!!.contains("saved"))
            assertEquals(1L, items[old.location]?.inode)
            assertEquals(2L, items[at("saved")]?.inode)
        }
    }

    @Test fun webDavMoveCanReissueValidatorsAndRestoreWithNewVersion() {
        for (fail in listOf(false, true)) {
            val old = file("target", 2).copy(size = 9, etag = "\"old\"", modified = 1)
            val stage = file("stage", 1).copy(size = 7, etag = "\"stage\"", modified = 2)
            val items = mutableMapOf(old.location to old, stage.location to stage)
            val backend = SiblingPublisher(dav, items::getValue, move = { e, name ->
                assertEquals(e, items[e.location])
                if (fail && e == stage) throw FsException(FsError.IO, "injected publish failure")
                val to = at(name)
                assertFalse(to in items)
                items.remove(e.location)
                items[to] = e.copy(name = name, location = to, modified = e.modified!! + 1, etag = "\"new-$name\"")
                to
            }, remove = { assertEquals(it, items.remove(it.location)) }, moveChangesValidators = true)
            if (fail) assertThrows(FsException::class.java) { backend.replace(stage.location, old, "saved") }
            else backend.replace(stage.location, old, "saved")
            assertFalse(at("saved") in items)
            assertEquals(if (fail) 2L else 1L, items[old.location]?.inode)
            assertEquals("\"new-target\"", items[old.location]?.etag)
        }
    }

    @Test fun missingRecoveryEvidenceRefusesBeforeBackupAndMismatchRestores() {
        val old = file("target", 2).copy(size = 9)
        val stage = file("stage", 1).copy(size = 7)
        val items = mutableMapOf(old.location to old, stage.location to stage)
        var moves = 0
        val backend = SiblingPublisher(dav, items::getValue, move = { e, name ->
            moves++
            val to = at(name)
            items.remove(e.location)
            items[to] = e.copy(name = name, location = to, size = 10)
            to
        }, remove = { error("unexpected cleanup") }, moveChangesValidators = true)
        assertThrows(FsException::class.java) { backend.replace(stage.location, old.copy(size = null), "saved") }
        assertEquals(0, moves)
        assertThrows(FsException::class.java) { backend.replace(stage.location, old, "saved") }
        assertEquals(2, moves)
        assertEquals(2L, items[old.location]?.inode)
    }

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
        var autoRename = false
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
            val created = at(if (autoRename) "$name (1)" else name)
            bytes[created] = byteArrayOf()
            return created
        }
        override fun delete(location: Location) { bytes.remove(location) }
        override fun rename(location: Location, newName: String) = error("SAF must not rename over a sibling")
        override fun list(dir: Location) = error("unused")
        override fun createDirectory(dir: Location, name: String) = error("unused")
    }

    @Test fun finalProviderListingMustBeCompleteAndEmptyBeforeDelete() {
        val folder = Entry(dir, "dir", EntryType.DIRECTORY)
        var deletes = 0
        fun attempt(children: () -> Listing) = deleteDocumentChecked(folder, children) { deletes++; true }
        val failures = listOf<() -> Listing>(
            { Listing(emptyList(), complete = false) },
            { Listing(listOf(file("child", 1)), complete = false) },
            { throw IllegalStateException("cursor failed") },
            { throw FsException(FsError.NOT_FOUND, "child query failed") },
        )
        for (listing in failures) {
            assertEquals(FsError.IO, assertThrows(FsException::class.java) { attempt(listing) }.error)
        }
        assertEquals(FsError.NOT_EMPTY, assertThrows(FsException::class.java) {
            attempt { Listing(listOf(file("child", 1))) }
        }.error)
        assertEquals(0, deletes)
        attempt { Listing(emptyList()) }
        assertEquals(1, deletes)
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
        val error = assertThrows(FsException::class.java) { fs.publishDocument(dir, at("stage"), "new") }
        assertTrue(error.message!!.contains("new") && error.message!!.contains("stage"))
        assertArrayEquals(byteArrayOf(3, 4), fs.bytes[at("new")])
        assertArrayEquals(byteArrayOf(1, 2), fs.bytes[at("stage")])
        fs.autoRename = true
        val conflict = assertThrows(FsException::class.java) { fs.publishDocument(dir, at("stage"), "other") }
        assertEquals(FsError.EXISTS, conflict.error)
        assertTrue(conflict.message!!.contains("other (1)"))
        assertEquals(0, fs.bytes[at("other (1)")]!!.size)
        fs.bytes.remove(at("new"))
        fs.autoRename = false
        fs.corrupt = false
        fs.publishDocument(dir, at("stage"), "new")
        assertArrayEquals(byteArrayOf(1, 2), fs.bytes[at("new")])
        assertFalse(at("stage") in fs.bytes)
    }
}
