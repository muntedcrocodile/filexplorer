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

    @Test fun recoveryCannotReplaceTheCheckedBackupValidatorWithANewerOne() {
        val checked = file("backup", 1).copy(etag = "\"old\"")
        val fs = Namespace(dav)
        fs.items[checked.location] = checked.copy(etag = "\"other\"")
        val failure = assertThrows(FsException::class.java) {
            fs.backend.publish(checked.location, "original", expected = checked)
        }
        assertEquals(FsError.EXISTS, failure.error)
        assertEquals(setOf(checked.location), fs.items.keys)
    }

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
        var beforeStat: (String) -> Unit = {}
        var corrupt = false
        var failCleanup = false
        var openedEntry: (String, Entry) -> Entry = { _, e -> e }
        val opens = mutableListOf<Pair<String, Entry?>>()
        var applyMetadata: (Entry, RollbackMetadata) -> Entry = { e, metadata ->
            e.copy(modified = metadata.modified, mode = metadata.mode ?: e.mode)
        }
        var nextId = 42L
        val bytes = mutableMapOf("a" to "new", "b" to "old")
        fun key(path: String) = path.substringAfterLast('/')
        fun move(owned: Boolean = false) {
            if (owned) installExclusive(source, "/dir/b") else movePublic("a", "b")
        }
        override fun noReplace(from: String, to: String): Int {
            if (code == 0) {
                if (key(to) in entries) return 17
                entries[key(to)] = entries.remove(key(from))!!
            }
            return code
        }
        override fun stat(name: String): Entry {
            beforeStat(key(name))
            return entries[key(name)] ?: throw FsException(FsError.NOT_FOUND, name)
        }
        override fun fail(path: String, code: Int): Nothing =
            throw FsException(if (code == 17) FsError.EXISTS else FsError.IO, path)
        override fun link(from: String, to: String): Int {
            calls.add("link")
            if (linkError == 0) {
                if (entries.putIfAbsent(key(to), stat(from)) != null) return 17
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
        override fun open(name: String, expected: Entry?): java.io.InputStream {
            val opened = openedEntry(key(name), stat(name))
            opens += key(name) to expected
            requireBoundFile(name, expected, opened.type == EntryType.FILE, opened.device!!, opened.inode!!, opened.size!!)
            return bytes.getValue(key(name)).byteInputStream()
        }
        override fun writeExclusive(
            name: String, restore: RollbackMetadata?, write: (Reservation, java.io.OutputStream) -> Unit,
        ) {
            val to = key(name)
            calls += "create:$to"
            val id = nextId++
            val created = file(to, id).copy(size = 0)
            if (entries.putIfAbsent(to, created) != null) fail(name, 17)
            bytes[to] = ""
            val buffer = ByteArrayOutputStream()
            write(Reservation(7, id, false), buffer)
            bytes[to] = if (corrupt) "bad" else buffer.toString()
            val written = created.copy(size = buffer.size().toLong(), mode = 0x180)
            entries[to] = if (restore == null) written else applyMetadata(written, restore)
            calls += "sync:$to"
        }
        override fun rename(from: String, to: String) {
            calls.add("rename")
            beforeRename()
            val prior = entries.remove(key(from))!!
            entries[key(to)] = if (to.startsWith('/')) prior.copy(location = at(key(to)), name = key(to)) else prior
            bytes[key(to)] = bytes.remove(key(from))!!
        }
        override fun names(dir: String) = entries.keys.toSet()
        override fun ignoresCase(dir: String) = false
        override fun unlink(name: String, directory: Boolean) {
            calls.add(if (directory) "rmdir:${key(name)}" else "unlink:${key(name)}")
            if (failCleanup) throw FsException(FsError.IO, "cleanup failed")
            entries.remove(key(name))
            bytes.remove(key(name))
        }
    }

    @Test fun localRenameNeverJournalsASubstitutedDestination() {
        val stage = file("a", 1).copy(size = 3)
        for (case in listOf("inode", "device", "missing", "unchanged")) {
            val fs = Moves(stage, code = 0)
            val replacement = file("b", if (case == "inode") 99 else 1).copy(
                device = if (case == "device") 88 else 7, size = 3)
            fs.beforeStat = { name ->
                if (name == "b") {
                    assertFalse("a" in fs.entries)
                    if (case == "missing") fs.entries.remove("b") else fs.entries["b"] = replacement
                    fs.entries["a"] = file("a", 77)
                }
            }
            var receipt: Entry? = null
            val publisher = fs.publisher(local, "/dir") { receipt = it }
            if (case == "unchanged") {
                assertEquals(at("b"), publisher.publish(stage.location, "b"))
                assertEquals(replacement, receipt)
            } else {
                val error = assertThrows(FsException::class.java) { publisher.publish(stage.location, "b") }
                assertEquals(FsError.IO, error.error)
                assertTrue(listOf("Ambiguous publication", "/dir/a", "/dir/b").all { it in error.message!! })
                assertNull(receipt)
            }
            assertEquals(77L, fs.entries["a"]?.inode)
            assertEquals(if (case == "missing") null else replacement, fs.entries["b"])
            assertTrue(fs.calls.isEmpty())
        }
    }

    @Test fun exclusiveErrnoDispatchAndFileReservation() {
        val file = file("a", 1).copy(size = 3)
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
            assertEquals(listOf("link", "create:b", "sync:b", "unlink:a"), stage.calls)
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
        val fs = Moves(link, code = 0)
        fs.move(true)
        assertEquals(link, fs.entries["b"])
        assertTrue(fs.calls.isEmpty())
        val fallback = Moves(link)
        assertEquals(FsError.UNSUPPORTED, assertThrows(FsException::class.java) { fallback.move(true) }.error)
        assertTrue(fallback.calls.isEmpty())
    }

    @Test fun publicMoveReportsAmbiguousNameWhenReservationIdentityIsUnavailable() {
        val fs = Moves(file("a", 1))
        fs.afterReserve = { throw FsException(FsError.IO, "fstat failed") }
        val failure = assertThrows(FsException::class.java) { fs.move() }
        assertTrue(failure.message!!.contains("Ambiguous destination") && failure.message!!.contains("b"))
        assertEquals(listOf("open"), fs.calls)
        assertEquals(setOf("a", "b"), fs.entries.keys)
    }

    @Test fun publicMoveWarnsWhenReservationCleanupFails() {
        val fs = Moves(file("a", 1))
        fs.beforeRename = { throw FsException(FsError.IO, "rename failed") }
        fs.failCleanup = true
        val failure = assertThrows(FsException::class.java) { fs.move() }
        assertTrue(failure.message!!.contains("Ambiguous destination") && failure.message!!.contains("b"))
        assertEquals(setOf("a", "b"), fs.entries.keys)
    }

    @Test fun copyModePublishesOnlyToFreshFilesAndKeepsStagesOnFailure() {
        val stage = file("a", 1).copy(size = 3)
        val caps = LocalFileSystem.localCapabilities(true, true, true, true)
        assertTrue(caps.publishByCopy)
        for (case in listOf("occupied", "corrupt", "receipt", "ok")) {
            val fs = Moves(stage).apply { linkError = 1; corrupt = case == "corrupt" }
            if (case == "occupied") fs.entries["b"] = file("b", 2)
            var recorded = false
            val publisher = fs.publisher(caps, "/dir") { created ->
                assertEquals(42L, created.inode)
                assertEquals("", fs.bytes["b"])
                recorded = true
                if (case == "receipt") throw FsException(FsError.IO, "journal failed")
            }
            if (case == "ok") publisher.publish(stage.location, "b")
            else assertThrows(FsException::class.java) { publisher.publish(stage.location, "b") }
            assertEquals(case != "occupied", recorded)
            assertEquals(case != "ok", "a" in fs.entries)
            assertFalse("rename" in fs.calls)
            assertEquals(mapOf("occupied" to "old", "corrupt" to "bad", "receipt" to "", "ok" to "new")[case], fs.bytes["b"])
        }
        val dir = Moves(stage.copy(type = EntryType.DIRECTORY))
        assertEquals(FsError.UNSUPPORTED, assertThrows(FsException::class.java) { dir.move(true) }.error)
        assertTrue(dir.calls.isEmpty())
    }

    @Test fun copyRefusesSwappedDescriptorsEvenWhenThePathsStillMatch() {
        val stage = file("a", 1).copy(size = 3)
        for (swapped in listOf("a", "b")) {
            for (change in listOf("device", "inode", "size", "type")) {
                val fs = Moves(stage).apply { linkError = 1 }
                fs.openedEntry = { name, entry ->
                    if (name != swapped) entry else when (change) {
                        "device" -> entry.copy(device = 88)
                        "inode" -> entry.copy(inode = 99)
                        "size" -> entry.copy(size = 4)
                        else -> entry.copy(type = EntryType.FIFO)
                    }
                }
                val error = assertThrows(FsException::class.java) { fs.move(true) }
                assertEquals(FsError.IO, error.error)
                assertEquals(swapped, fs.opens.last().first)
                assertEquals(stage, fs.entries["a"])
                assertEquals("new", fs.bytes["a"])
                assertFalse("unlink:a" in fs.calls)
            }
        }
    }

    @Test fun recoveryCopyRollbackPreservesMetadataOrRetainsTheBackup() {
        val backup = file("a", 1).copy(size = 3, modified = 1234567L, mode = 0x1a0)
        for (fail in listOf(false, true)) {
            val fs = Moves(backup).apply { linkError = 1 }
            if (fail) fs.applyMetadata = { _, _ -> throw FsException(FsError.IO, "metadata failed") }
            val result = runCatching { fs.installExclusive(backup, "/dir/b", rollback = local.copy(chmod = true)) }
            assertEquals(fail, result.isFailure)
            assertEquals(fail, "a" in fs.entries)
            if (!fail) {
                assertEquals(backup.modified, fs.entries.getValue("b").modified)
                assertEquals(backup.mode, fs.entries.getValue("b").mode)
            }
        }
    }

    @Test fun copyRollbackVerifiesMetadataBeforeConsumingTheBackup() {
        val stage = file("a", 1).copy(size = 3)
        val old = file("b", 2).copy(size = 3, modified = 1234567L, mode = 0x1a0)
        for (case in listOf("shared", "posix", "ignoredTime", "ignoredMode", "failed")) {
            val fs = Moves(stage).apply { linkError = 1; entries["b"] = old }
            val supportsMode = case != "shared"
            val publisher = fs.publisher(local.copy(chmod = supportsMode), "/dir")
            val apply = fs.applyMetadata
            fs.applyMetadata = { entry, metadata ->
                assertEquals(old.modified, metadata.modified)
                assertEquals(if (supportsMode) old.mode else null, metadata.mode)
                assertEquals("old", fs.bytes["backup"])
                when (case) {
                    "ignoredTime" -> apply(entry, metadata).copy(modified = 9)
                    "ignoredMode" -> apply(entry, metadata).copy(mode = 0x180)
                    "failed" -> throw FsException(FsError.IO, "metadata failed")
                    else -> apply(entry, metadata)
                }
            }
            val failure = assertThrows(FsException::class.java) {
                publisher.replace(stage.location, old, "backup",
                    verifyOriginal = { _, _ -> throw FsException(FsError.IO, "injected failure") })
            }
            assertEquals("new", fs.bytes["a"])
            if (case == "shared" || case == "posix") {
                assertEquals("injected failure", failure.message)
                assertEquals("old", fs.bytes["b"])
                assertEquals(old.modified, fs.entries.getValue("b").modified)
                assertEquals(if (supportsMode) old.mode else 0x180, fs.entries.getValue("b").mode)
                assertFalse("backup" in fs.entries)
            } else {
                assertTrue(failure.message!!.contains("Restoration incomplete"))
                assertTrue(failure.message!!.contains("backup"))
                assertEquals("old", fs.bytes["backup"])
                assertFalse("unlink:backup" in fs.calls)
            }
        }
    }

    @Test fun commitHookCannotRemoveOrChangeDestinationAndStillDiscardBackup() {
        for (remove in listOf(false, true)) {
            val fs = Namespace(local)
            val stage = file("stage", 1)
            val old = file("target", 2)
            fs.items[stage.location] = stage
            fs.items[old.location] = old
            val failure = assertThrows(FsException::class.java) {
                fs.backend.replace(stage.location, old, "saved", onCommitted = { verified ->
                    if (remove) fs.items.remove(verified.location)
                    else fs.items[verified.location] = verified.copy(inode = 99)
                })
            }
            assertEquals(FsError.IO, failure.error)
            assertTrue(listOf("Ambiguous", "target", "saved").all { it in failure.message!! })
            assertEquals(2L, fs.items[at("saved")]?.inode)
            assertEquals(if (remove) null else 99L, fs.items[old.location]?.inode)
        }
    }

    @Test fun copyReplacementUsesNewIdentityAndRetainsRecoveryUntilCommit() {
        val stage = file("a", 1).copy(size = 3)
        val old = file("b", 2).copy(size = 3, modified = 100)
        for (case in listOf("stage", "original", "race", "verify", "commit", "ok")) {
            val fs = Moves(stage).apply { linkError = 1; entries["b"] = old }
            val events = mutableListOf<String>()
            val publisher = fs.publisher(local, "/dir")
            val result = runCatching {
                publisher.replace(stage.location, old, "backup",
                    expectedStage = if (case == "stage") stage.copy(size = 4) else stage,
                    verifyOriginal = { loc, open ->
                        assertEquals(at("backup"), loc)
                        assertEquals("old", open().use { String(it.readBytes()) })
                        events += "original"
                        if (case == "original") throw FsException(FsError.IO, "original failed")
                        if (case == "race") {
                            fs.entries["b"] = file("b", 92)
                            fs.bytes["b"] = "theirs"
                        }
                    },
                    verifyPublished = { loc, open ->
                        assertEquals(at("b"), loc)
                        assertEquals("new", open().use { String(it.readBytes()) })
                        events += "verified"
                        if (case == "verify") throw FsException(FsError.IO, "verification failed")
                    },
                    onCommitted = {
                        assertEquals(42L, it.inode)
                        assertEquals("old", fs.bytes["backup"])
                        events += "committed"
                        if (case == "commit") throw FsException(FsError.IO, "commit failed")
                    })
            }
            if (case == "ok") assertEquals(at("b"), result.getOrThrow())
            else assertTrue(case, result.exceptionOrNull() is FsException)
            if (case == "ok") {
                assertEquals(listOf("backup", "a", "b", "b"), fs.opens.map { it.first })
                assertEquals(listOf(2L, 1L, 42L, 42L), fs.opens.map { it.second?.inode })
            }
            assertEquals(if (case == "stage") 0 else 1, fs.calls.count { it == "rename" })
            assertEquals(when (case) {
                "stage" -> emptyList()
                "original", "race" -> listOf("original")
                "verify" -> listOf("original", "verified")
                else -> listOf("original", "verified", "committed")
            }, events)
            assertEquals(when (case) {
                "stage", "original" -> mapOf("a" to "new", "b" to "old")
                "race" -> mapOf("a" to "new", "b" to "theirs", "backup" to "old")
                "ok" -> mapOf("b" to "new")
                else -> mapOf("b" to "new", "backup" to "old")
            }, fs.bytes)
        }
    }

    @Test fun deletionCapabilitiesDistinguishServerEnforcement() {
        for (caps in listOf(local, sftp, smb)) assertTrue(caps.emptyOnlyDelete)
        assertFalse(dav.emptyOnlyDelete)
        assertFalse(Documents().capabilities(dir).emptyOnlyDelete)
    }

    @Test fun capabilitiesSayWhereAFinishedWriteMayNotBeOnDisk() {
        for (caps in listOf(local, sftp, smb, documentCapabilities(null))) assertFalse(caps.unflushedWrites)
        for (caps in listOf(dav, sftpCapabilities(true, true, fsync = false), documentCapabilities(null, unflushed = true)))
            assertTrue(caps.unflushedWrites)
    }

    @Test fun documentStatAndReceiptFailuresPreserveCreatedIdentity() {
        val error = assertThrows(FsException::class.java) {
            verifyCreatedDocument("requested", "provider-id") { error("cursor unavailable") }
        }
        assertTrue(error.message!!.contains("requested") && error.message!!.contains("provider-id"))
        val fs = Documents()
        assertThrows(FsException::class.java) {
            fs.publishDocument(dir, at("stage"), "new") { created ->
                assertEquals(at("new"), created.location)
                throw FsException(FsError.IO, "journal failure")
            }
        }
        assertTrue(at("stage") in fs.bytes)
        assertArrayEquals(byteArrayOf(), fs.bytes[at("new")])
        val failure = assertThrows(FsException::class.java) {
            fs.replaceRecoverably(at("stage"), fs.stat(at("new")), verifyOriginal = { _, _ -> fail() },
                verifyPublished = { _, _ -> fail() }, onCommitted = { fail() })
        }
        assertEquals(FsError.UNSUPPORTED, failure.error)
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

    // An editor save stages and stats straight after the PUT, inside Apache's weak window. The
    // publisher's settled looks then report the strong form of the same validator.
    @Test fun saveInsideTheWeakWindowAcceptsOnlyTheStrongFormOfTheSameVersion() {
        val old = file("target", 2).copy(size = 9, etag = "W/\"old\"", modified = 1_000)
        val stage = file("stage", 1).copy(size = 7, etag = "W/\"stage\"", modified = 2_000)
        fun settled(e: Entry) = e.copy(etag = e.etag!!.removePrefix("W/"))
        for (drift in listOf<(Entry) -> Entry>(
            { it },
            { it.copy(size = 8) },
            { it.copy(modified = 3_000) },
            { it.copy(etag = "\"other\"") },
            { it.copy(modified = null) },
        )) {
            val same = drift(stage) == stage
            val items = mutableMapOf(old.location to settled(old), stage.location to drift(settled(stage)))
            val backend = SiblingPublisher(dav, items::getValue, move = { e, name ->
                val to = at(name)
                assertFalse(to in items)
                items[to] = items.remove(e.location)!!.copy(name = name, location = to, etag = "\"new-$name\"")
                to
            }, remove = { items.remove(it.location) }, moveChangesValidators = true)
            if (same) {
                // Both the caller's weak original and the weak stage receipt bind.
                backend.replace(stage.location, old, "saved", expectedStage = stage)
                assertEquals(7L, items[old.location]?.size)
                assertFalse(at("saved") in items)
            } else {
                val error = assertThrows(FsException::class.java) {
                    backend.replace(stage.location, old, "saved", expectedStage = stage)
                }
                assertEquals(FsError.EXISTS, error.error)
                assertEquals(9L, items[old.location]?.size)
            }
        }
        // The original's known size and time must also match before W/ and strong forms bind.
        val items = mutableMapOf(old.location to settled(old).copy(modified = 1_500), stage.location to settled(stage))
        val backend = SiblingPublisher(dav, items::getValue, move = { _, _ -> error("premature move") },
            remove = { error("premature delete") }, moveChangesValidators = true)
        assertEquals(FsError.EXISTS, assertThrows(FsException::class.java) {
            backend.replace(stage.location, old, "saved", expectedStage = stage)
        }.error)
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

    @Test fun sftpPublishesWithoutThePosixExtensionButKeepsMovedSources() {
        val caps = sftpCapabilities(posixRename = false, hardlink = false)
        assertTrue(caps.publishNoReplace && caps.recoverableReplace && caps.mayOverwrite)
        assertFalse(caps.atomicReplace)
        exercise(caps)
    }

    @Test fun unsupportedBackendsRefuseBeforeTouchingAnything() {
        val readOnly = LocalFileSystem.localCapabilities(shared = false, writable = false)
        for (caps in listOf(readOnly, Capabilities())) {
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
