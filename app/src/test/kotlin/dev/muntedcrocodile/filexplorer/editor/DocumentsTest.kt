// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.PublicationVerifier
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/** In-memory remote-like backend with coarse or missing timestamps. */
private class MemoryFs(var atomic: Boolean = false) : FileSystem {
    val files = HashMap<String, ByteArray>()
    val times = HashMap<String, Long?>()
    var writes = 0
    var replace = true
    var afterWrite: () -> Unit = {}
    var failPublish = false
    var crashAfterBackup = false
    var crashAfterPublish = false
    var beforePublisher: (Location) -> Unit = {}
    var beforeBackup: () -> Unit = {}
    var beforeCleanup: () -> Unit = {}
    var corruptPublication = false
    var approved: Entry? = null
    var expectUnused = false
    var receipt: String? = null
    var etag: String? = null
    /** The number of the volume, and of each file on it, as local storage has them. */
    var device: Long? = null
    val inodes = HashMap<String, Long>()
    /** The app dies at this step, and nothing it does later reaches the backend. */
    var dieAt: Int? = null
    private var steps = 0

    fun step() { if (dieAt?.let { steps++ >= it } == true) throw InterruptedException("simulated process death") }

    private fun key(l: Location) = (l as Location.Remote).path
    override fun handles(location: Location) = location is Location.Remote
    override fun list(dir: Location) = Listing(emptyList())
    override fun stat(location: Location): Entry {
        step()
        val b = files[key(location)] ?: throw FsException(FsError.NOT_FOUND, "missing")
        return Entry(location, location.name, EntryType.FILE, size = b.size.toLong(), modified = times[key(location)], etag = etag,
            device = device, inode = inodes[key(location)])
    }
    override fun parent(location: Location) = (location as Location.Remote).copy(path = location.path.substringBeforeLast('/'))
    override fun child(dir: Location, name: String) = (dir as Location.Remote).copy(path = "${dir.path}/$name")
    override fun capabilities(location: Location) =
        Capabilities(write = true, atomicReplace = atomic, publishNoReplace = true, recoverableReplace = replace)
    override fun openInput(location: Location, offset: Long): InputStream {
        val b = files[key(location)] ?: throw FsException(FsError.NOT_FOUND, "missing")
        return ByteArrayInputStream(b, offset.toInt().coerceAtMost(b.size), (b.size - offset).toInt().coerceAtLeast(0))
    }
    override fun openOutput(location: Location): OutputStream = object : ByteArrayOutputStream() {
        override fun close() { step(); files[key(location)] = toByteArray(); times[key(location)] = 2000L + writes++; afterWrite() }
    }
    override fun writeWithReceipt(location: Location, write: (OutputStream) -> Unit): String? {
        assertEquals(expectUnused, key(location) !in files)
        openOutput(location).use(write)
        return receipt
    }
    override fun createDirectory(dir: Location, name: String) = throw UnsupportedOperationException()
    override fun createFile(dir: Location, name: String) = child(dir, name).also {
        step()
        if (files.putIfAbsent(it.path, byteArrayOf()) != null) throw FsException(FsError.EXISTS, name)
    }
    override fun delete(location: Location) { step(); beforeCleanup(); files.remove(key(location)) }
    override fun rename(location: Location, newName: String): Location {
        step()
        val to = child(parent(location), newName)
        if (to.path in files) throw FsException(FsError.EXISTS, newName)
        if (failPublish && location.name.startsWith(".fx-edit-")) throw FsException(FsError.IO, "injected")
        if (newName.startsWith(".fx-backup-")) beforeBackup()
        files[to.path] = files.remove(key(location))!!
        times[to.path] = times.remove(key(location))
        inodes.remove(key(location))?.let { inodes[to.path] = it }
        if (corruptPublication && location.name.startsWith(".fx-edit-")) files[to.path] = "oops".toByteArray()
        return to
    }

    private fun publisher(staged: Location) = dev.muntedcrocodile.filexplorer.fs.SiblingPublisher(
        capabilities(parent(staged)), ::stat, move = { e, name -> rename(e.location, name) },
        remove = { delete(it.location) }, open = { openInput(it) },
    )

    override fun publishNoReplace(staged: Location, newName: String) = publisher(staged).publish(staged, newName)

    override fun replaceRecoverably(
        staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
        verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?,
        beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
    ): Location {
        approved = expected
        beforePublisher(staged)
        if (crashAfterBackup || crashAfterPublish) {
            rename(expected.location, backupName)
            if (crashAfterPublish) rename(staged, expected.name)
            throw InterruptedException("simulated process death")
        }
        return publisher(staged).replace(staged, expected, backupName, expectedStage, verifyOriginal,
            verifyPublished, beforeRollback, onCommitted)
    }
}

class DocumentsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val loc = Location.Remote("conn1", "/etc/app.conf", "sftp://host")
    private val limit = 1L shl 20

    private fun fsWith(bytes: ByteArray, modified: Long? = 1000L) = MemoryFs().apply { files[loc.path] = bytes; times[loc.path] = modified }

    private fun save(fs: MemoryFs, bytes: ByteArray, base: Baseline?, journal: SaveJournal): SaveOutcome {
        val draft = journal.drafts.save(loc, base, TextEncoding.UTF8, NewlineStyle.LF, String(bytes))
        return Documents.save(fs, loc, bytes, base, journal, draft)
    }

    @Test fun publisherRefusesStageChangedSinceTheCallerVerifiedIt() {
        val fs = fsWith("old".toByteArray())
        val base = Documents.observe(fs, loc)!!
        val journal = SaveJournal(tmp.newFolder())
        fs.beforePublisher = { stage -> fs.times[(stage as Location.Remote).path] = 9000L }
        fs.beforeBackup = { org.junit.Assert.fail("Original moved before stage identity check") }
        val failure = assertThrows(FsException::class.java) { save(fs, "mine".toByteArray(), base, journal) }
        assertEquals(FsError.EXISTS, failure.error)
        assertEquals("old", String(fs.files.getValue(loc.path)))
    }

    @Test fun verificationUsesOnlyThePublishersReaderAndCommitsBeforeCleanup() {
        val events = mutableListOf<String>()
        fun at(name: String) = Location.Local("/docs/$name")
        val entries = listOf("stage", "original").associateWith { name ->
            Entry(at(name), name, EntryType.FILE, size = 4)
        }.toMutableMap()
        val publisher = dev.muntedcrocodile.filexplorer.fs.SiblingPublisher(
            Capabilities(publishNoReplace = true, recoverableReplace = true),
            stat = { entries.getValue(it.name) },
            move = { from, name ->
                events.add("move $name")
                entries[name] = entries.remove(from.name)!!.copy(name = name, location = at(name))
                at(name)
            },
            remove = { events.add("delete ${it.name}") },
            open = { events.add("read ${it.name}"); it.name.byteInputStream() },
        )
        val verify: PublicationVerifier = { file, open ->
            assertEquals(file.name, open().bufferedReader().use { it.readText() })
        }
        publisher.replace(at("stage"), entries.getValue("original"), "backup", entries.getValue("stage"),
            verify, verify) { events.add("commit") }
        assertEquals(listOf("move backup", "read backup", "move original", "read original", "commit", "delete backup"), events)
    }

    @Test fun changedStageIsRejectedBeforePublication() {
        val fs = fsWith("old".toByteArray())
        val base = Documents.observe(fs, loc)!!
        val journal = SaveJournal(tmp.newFolder())
        fs.beforeBackup = {
            val stage = fs.files.keys.single { it.contains(".fx-edit-") }
            fs.times[stage] = 9000L
        }
        val failure = assertThrows(FsException::class.java) { save(fs, "mine".toByteArray(), base, journal) }
        assertEquals(FsError.EXISTS, failure.error)
        assertEquals("old", String(fs.files.getValue(loc.path)))
        assertNotNull(journal.unsavedDraft(loc))
    }

    @Test fun publishedDigestAndDirectorySyncMustSucceedBeforeCleanup() {
        for (scenario in listOf("digest", "sync", "cleanup")) {
            val fs = fsWith("old".toByteArray())
            val base = Documents.observe(fs, loc)!!
            var syncs = 0
            val dir = tmp.newFolder()
            val journal = SaveJournal(dir, sync = {
                syncs++
                if (syncs == 2 && scenario == "sync") throw java.io.IOException("sync failure")
            })
            fs.corruptPublication = scenario == "digest"
            var cleanup = false
            fs.beforeCleanup = {
                cleanup = true
                assertEquals(2, syncs)
                assertNotNull(journal.unsavedDraft(loc))
                throw InterruptedException("death after committed marker")
            }
            val error = assertThrows(FsException::class.java) { save(fs, "mine".toByteArray(), base, journal) }
            val detail = when (scenario) {
                "digest" -> "Could not verify"
                "sync" -> "completion could not be recorded"
                else -> "cleanup failed"
            }
            assertTrue(error.userMessage, error.userMessage.contains(detail))
            assertEquals(scenario == "cleanup", cleanup)
            assertEquals(if (scenario == "digest") 1 else 2, syncs)
            assertEquals("old", String(fs.files.getValue(fs.files.keys.single { it.contains(".fx-backup-") })))
            val fresh = SaveJournal(dir)
            assertTrue(fresh.pending(loc))
            if (scenario == "cleanup") {
                fresh.reconcile(fs, loc)
                assertNull(fresh.drafts.find(loc))
                assertEquals("mine", String(fs.files.getValue(loc.path)))
            }
        }
    }

    @Test fun localDestinationSyncPrecedesCompletionAndFailureKeepsAllRecoveryData() {
        for (failFirst in listOf(false, true)) {
            val parent = tmp.newFolder()
            val file = parent.resolve("note.txt").apply { writeText("old") }
            val location = Location.Local(file.path)
            val records = tmp.newFolder()
            val events = mutableListOf<String>()
            var fail = failFirst
            val journal = SaveJournal(records, sync = { directory ->
                when (directory) {
                    records -> events.add("journal")
                    parent -> {
                        events.add("destination")
                        assertEquals("mine", file.readText())
                        if (fail) throw java.io.IOException("injected destination sync failure")
                    }
                    else -> error("Unexpected directory $directory")
                }
                syncRecoveryDirectory(directory)
            })
            val fs = object : FileSystem by JavaIoFileSystem {
                override fun capabilities(location: Location) = JavaIoFileSystem.capabilities(location)
                    .copy(publishNoReplace = true, recoverableReplace = true)

                override fun replaceRecoverably(
                    staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
                    verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?,
                    beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
                ) = dev.muntedcrocodile.filexplorer.fs.SiblingPublisher(
                    capabilities(parent(staged)!!), ::stat, move = { e, name -> rename(e.location, name) },
                    remove = { events.add("cleanup"); delete(it.location) }, open = { openInput(it) },
                ).replace(staged, expected, backupName, expectedStage, verifyOriginal, verifyPublished, beforeRollback, onCommitted)
            }
            val base = Documents.observe(fs, location)!!
            val draft = journal.drafts.save(location, base, TextEncoding.UTF8, NewlineStyle.LF, "mine")
            fun publish() = Documents.save(fs, location, "mine".toByteArray(), base, journal, draft)
            if (failFirst) {
                val failure = assertThrows(FsException::class.java) { publish() }
                assertTrue(failure.cause is DestinationSyncException)
                assertEquals(listOf("journal", "destination"), events)
                val row = journal.pendingRow(location)
                assertEquals(draft, row.draft)
                assertEquals("old", parent.resolve(row.backup).readText())
                assertThrows(DestinationSyncException::class.java) { journal.reconcile(fs, location) }
                assertEquals(row, journal.pendingRow(location))
                fail = false
                journal.reconcile(fs, location)
                assertEquals(listOf("journal", "destination", "destination", "destination", "journal", "journal"), events)
            } else {
                publish()
                assertEquals(listOf("journal", "destination", "journal", "cleanup", "journal"), events)
            }
            assertFalse(journal.pending(location))
            assertNull(journal.drafts.find(location))
            assertEquals("mine", file.readText())
        }
    }

    /** A stuck move will still replace whatever has its name, so the text must not go there. */
    @Test fun aNameThatAHangingMoveHasReservedIsRefusedBeforeAnythingIsWritten() {
        val parent = tmp.newFolder()
        val file = parent.resolve("note.txt").apply { writeText("old") }
        val location = Location.Local(file.path)
        val journal = SaveJournal(tmp.newFolder())
        val fs = object : FileSystem by JavaIoFileSystem {
            override fun capabilities(location: Location) = JavaIoFileSystem.capabilities(location)
                .copy(publishNoReplace = true, recoverableReplace = true)
        }
        val base = Documents.observe(fs, location)!!
        val draft = journal.drafts.save(location, base, TextEncoding.UTF8, NewlineStyle.LF, "mine")
        val copy = parent.resolve("copy.txt")
        dev.muntedcrocodile.filexplorer.fs.ReservedNames.hold(file.path) {
            val save = assertThrows(FsException::class.java) { Documents.save(fs, location, "mine".toByteArray(), base, journal, draft) }
            assertEquals("Another job is still moving an item to this name. Try again when that job has ended", save.userMessage)
        }
        dev.muntedcrocodile.filexplorer.fs.ReservedNames.hold(copy.path) {
            val save = assertThrows(FsException::class.java) {
                Documents.saveCopy(fs, Location.Local(parent.path), copy.name, "mine".toByteArray(), journal.drafts, draft)
            }
            assertEquals("Another job is still moving an item to this name. Try again when that job has ended", save.userMessage)
        }
        assertEquals("old", file.readText())
        assertEquals(listOf("note.txt"), parent.list()!!.toList())
        assertFalse(journal.pending(location))
        assertEquals("mine", journal.drafts.text(journal.drafts.find(location)!!))
    }

    @Test fun unresolvedSaveKeepsItsDraftAccessibleAndDiscardIsBoundToConfirmation() {
        val fs = fsWith("old".toByteArray()).apply { crashAfterBackup = true }
        val base = Documents.observe(fs, loc)!!
        val journal = SaveJournal(tmp.newFolder())
        assertThrows(InterruptedException::class.java) { save(fs, "mine".toByteArray(), base, journal) }
        val offline = object : FileSystem by fs {
            override fun stat(location: Location): Entry = throw FsException(FsError.DISCONNECTED, "offline")
        }
        assertThrows(FsException::class.java) { journal.reconcile(offline, loc) }
        val row = journal.pendingRow(loc)
        assertEquals("mine", journal.drafts.recover(row.draft!!.key)!!.text)
        journal.drafts.exportSibling(row.draft, fs, fs.parent(loc), "export.txt")
        assertEquals("mine", String(fs.files.getValue("/etc/export.txt")))
        val newer = journal.drafts.save(loc, base, TextEncoding.UTF8, NewlineStyle.LF, "newer", replaces = row.draft)
        assertThrows(java.io.IOException::class.java) { journal.discard(row) }
        assertEquals(newer, journal.pendingRow(loc).draft)
        journal.discard(journal.pendingRow(loc))
        // The interrupted save did not write this draft, so it stays listed.
        assertEquals(newer, journal.drafts.find(loc))
        assertFalse(journal.pending(loc))
        assertTrue(fs.files.keys.any { it.contains(".fx-backup-") })
    }

    @Test fun remoteArchiveRechecksStrongValidatorDuringCopyAndAfterRestart() = kotlinx.coroutines.runBlocking {
        val root = dev.muntedcrocodile.filexplorer.archive.TestEnv.init()
        val staging = dev.muntedcrocodile.filexplorer.archive.ArchiveStaging
        val remote = loc.copy(connectionId = "test-archive-etag")
        val fs = fsWith("1234".toByteArray()).apply { etag = "\"v1\"" }
        dev.muntedcrocodile.filexplorer.fs.FileSystems.register(object : FileSystem by fs {
            override fun handles(location: Location) = location == remote
        })
        try {
            val request = staging.needed(remote)!!
            try {
                staging.stage(request) { _, _ -> fs.etag = "\"v2\"" }
                org.junit.Assert.fail("Changed ETag")
            } catch (e: FsException) { assertEquals(FsError.INVALID, e.error) }
            assertNotNull(staging.needed(remote))
            staging.stage(staging.needed(remote)!!)
            staging.init(root.resolve("staging").toFile())
            assertEquals(fs.etag, staging.resolve(remote).use { it.identity.etag })
            fs.etag = "\"v3\""
            assertNotNull(staging.needed(remote))
            assertThrows(FsException::class.java) { staging.resolve(remote) }
            Unit
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun sameLengthWriteBetweenFinalHashAndMoveIsRestored() {
        val fs = fsWith("old".toByteArray(), modified = null)
        val base = Documents.observe(fs, loc)!!
        val journal = SaveJournal(tmp.newFolder())
        fs.beforeBackup = { fs.files[loc.path] = "new".toByteArray() }
        val conflict = assertThrows(FsException::class.java) { save(fs, "mine".toByteArray(), base, journal) }
        assertEquals(FsError.EXISTS, conflict.error)
        assertEquals("new", String(fs.files.getValue(loc.path)))
        assertTrue(fs.files.keys.none { it.contains(".fx-backup-") })
        assertNotNull(journal.drafts.find(loc))
    }

    @Test fun interruptedCommitRetiresOnlyItsDraftAndOnlyWhenTheDigestMatches() {
        for (scenario in listOf("committed", "newer", "unverified")) {
            val fs = fsWith("old".toByteArray()).apply { crashAfterPublish = true }
            val base = Documents.observe(fs, loc)!!
            val dir = tmp.newFolder()
            val journal = SaveJournal(dir)
            assertThrows(InterruptedException::class.java) { save(fs, "mine".toByteArray(), base, journal) }
            val draft = journal.drafts.find(loc)!!
            assertEquals("mine", String(fs.files.getValue(loc.path)))
            val newer = if (scenario == "newer") journal.drafts.save(loc, base, TextEncoding.UTF8, NewlineStyle.LF,
                "newer", now = draft.savedAt) else null
            if (scenario == "unverified") fs.files[loc.path] = "else".toByteArray()
            val fresh = SaveJournal(dir)
            assertEquals(listOf(loc), fresh.pendingLocations())
            fresh.reconcile(fs, loc)
            assertEquals(if (scenario == "unverified") draft else newer, fresh.drafts.find(loc))
            assertEquals(scenario == "unverified", fresh.pending(loc))
        }
    }

    @Test fun persistedCompletionSurvivesDeathBeforeDraftRetirement() {
        val fs = fsWith("old".toByteArray()).apply { crashAfterPublish = true }
        val base = Documents.observe(fs, loc)!!
        val dir = tmp.newFolder()
        val journal = SaveJournal(dir)
        assertThrows(InterruptedException::class.java) { save(fs, "mine".toByteArray(), base, journal) }
        val draft = journal.drafts.find(loc)!!
        val payload = dir.resolve("drafts/${draft.key}.txt")
        val bytes = payload.readBytes()
        payload.writeBytes(byteArrayOf())
        assertThrows(java.io.IOException::class.java) { journal.reconcile(fs, loc) }
        assertTrue(journal.pending(loc))
        payload.writeBytes(bytes)
        fs.files[loc.path] = "later".toByteArray()
        assertEquals(draft, journal.unsavedDraft(loc))
        val fresh = SaveJournal(dir)
        assertThrows(java.io.IOException::class.java) { fresh.reconcile(fs, loc) }
        assertEquals(draft, fresh.pendingRow(loc).draft)
        assertEquals("later", String(fs.files.getValue(loc.path)))
    }

    @Test fun postCallbackDriftLeavesTheGenerationActionableAcrossRestart() {
        val fs = fsWith("old".toByteArray())
        val dir = tmp.newFolder()
        var syncs = 0
        val journal = SaveJournal(dir, sync = {
            if (++syncs == 2) {
                fs.files[loc.path] = "else".toByteArray()
                fs.times[loc.path] = 9090L
            }
        })
        val base = Documents.observe(fs, loc)!!
        val error = assertThrows(FsException::class.java) { save(fs, "mine".toByteArray(), base, journal) }
        assertTrue(error.userMessage.contains("Ambiguous"))
        val row = journal.pendingRow(loc)
        assertEquals("mine", journal.drafts.text(row.draft!!))
        val fresh = SaveJournal(dir)
        assertThrows(java.io.IOException::class.java) { fresh.reconcile(fs, loc) }
        assertEquals(row, fresh.pendingRow(loc))
        assertEquals("mine", fresh.drafts.recover(row.draft.key)!!.text)
    }

    @Test fun conflictProbeSkipsOversizedFilesAndBoundsUnknownStreams() {
        val fs = fsWith("old".toByteArray())
        var known: Long? = 4096L
        var reads = 0
        val source = object : FileSystem by fs {
            override fun stat(location: Location) = fs.stat(location).copy(size = known)
            override fun openInput(location: Location, offset: Long) = object : InputStream() {
                override fun read(): Int { reads++; return 1 }
            }
        }
        assertEquals(4096L, assertThrows(Documents.BeyondCheckLimit::class.java) {
            Documents.observe(source, loc, 3, 1024)
        }.size)
        assertEquals(0, reads)
        // Even a huge expected size never lifts the bound past the hard cap.
        known = Documents.checkCap + 1
        assertThrows(Documents.BeyondCheckLimit::class.java) { Documents.observe(source, loc, Long.MAX_VALUE, 16) }
        assertEquals(0, reads)
        known = null
        assertThrows(Documents.BeyondCheckLimit::class.java) { Documents.observe(source, loc, limit = 1024) }
        assertEquals(1025, reads)
    }

    @Test fun statefulCharsetsStayCheckableAtTheCharacterLimit() {
        val budget = EditBudget()
        for (encoding in TextEncoding.legacyChoices() + TextEncoding.unicodeChoices) {
            val worst = encoding.charset().newEncoder().maxBytesPerChar().toDouble() * budget.maxChars + encoding.bomBytes().size
            assertTrue("${encoding.label} needs $worst", worst <= Documents.checkCap)
        }
        // Each switch between ASCII and kanji writes an escape sequence, about 4.5 bytes per character.
        val sample = "a日".repeat(1000)
        val encoded = (TextCodec.encode(sample, TextEncoding("ISO-2022-JP")) as EncodeResult.Ok).bytes.size.toLong()
        assertTrue(encoded > 4L * sample.length)
        val saved = encoded * (budget.maxChars / sample.length)
        val fs = fsWith("old".toByteArray())
        val source = object : FileSystem by fs {
            override fun stat(location: Location) = fs.stat(location).copy(size = saved)
            override fun openInput(location: Location, offset: Long) = object : InputStream() {
                var left = saved
                override fun read() = if (left-- > 0) 1 else -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (left <= 0) return -1
                    return minOf(left, len.toLong()).toInt().also { left -= it }
                }
            }
        }
        assertEquals(saved, Documents.observe(source, loc, saved)!!.size)
    }

    @Test fun sizeChangeWithinTheBoundIsAConflictNotSaveAs() {
        val fs = fsWith("old".toByteArray())
        val opened = Documents.open(fs, loc, limit) as Opened.Text
        fs.files[loc.path] = "changed elsewhere".toByteArray()
        val observed = Documents.observe(fs, loc, opened.baseline.size, 1024)!!
        assertFalse(Documents.sameVersion(opened.baseline, observed))
        assertEquals(17L, observed.size)
        // The user chose Overwrite: the observed version is the approved one.
        val out = save(fs, "mine".toByteArray(), observed, SaveJournal(tmp.newFolder()))
        assertEquals("mine", String(fs.files.getValue(loc.path)))
        assertEquals(4L, out.baseline.size)
    }

    @Test fun fileSavedBeyondTheCharacterLimitStillSavesInPlace() {
        val charLimit = 1024L
        for (grown in listOf("x".repeat(3000), "é🦀".repeat(400))) {
            val fs = fsWith("small".toByteArray())
            val journal = SaveJournal(tmp.newFolder())
            val opened = Documents.open(fs, loc, charLimit) as Opened.Text
            var approved: Baseline = Documents.observe(fs, loc, opened.baseline.size, charLimit)!!
            assertTrue(Documents.sameVersion(opened.baseline, approved))
            val first = grown.toByteArray()
            assertTrue(first.size > charLimit)
            var baseline = save(fs, first, approved, journal).baseline
            for (text in listOf(grown + "more", grown + "é".repeat(600))) {
                approved = Documents.observe(fs, loc, baseline.size, charLimit)!!
                assertTrue(Documents.sameVersion(baseline, approved))
                baseline = save(fs, text.toByteArray(), approved, journal).baseline
                assertArrayEquals(text.toByteArray(), fs.files.getValue(loc.path))
            }
        }
    }

    @Test fun missingDraftOrUnwritableSaveRecordNeverMovesTheOriginal() {
        val fs = fsWith("old".toByteArray())
        val base = Documents.observe(fs, loc)!!
        val store = DraftStore(tmp.newFolder())
        val draft = store.save(loc, base, TextEncoding.UTF8, NewlineStyle.LF, "mine")
        for (journal in listOf(SaveJournal(tmp.newFile(), store), SaveJournal(tmp.newFolder()))) {
            val error = assertThrows(FsException::class.java) {
                Documents.save(fs, loc, "mine".toByteArray(), base, journal, draft)
            }
            assertEquals(FsError.IO, error.error)
            assertTrue(error.userMessage.contains("unchanged"))
            assertNull(fs.approved)
            assertEquals("old", String(fs.files.getValue(loc.path)))
        }
    }

    @Test fun autosaveRaceContinuesForSameContentAndAsksToRetryOtherwise() {
        val fs = fsWith("old".toByteArray())
        val base = Documents.observe(fs, loc)!!
        val journal = SaveJournal(tmp.newFolder())
        val stale = journal.drafts.save(loc, base, TextEncoding.UTF8, NewlineStyle.LF, "mine", now = 1)
        val newer = journal.drafts.save(loc, base, TextEncoding.UTF8, NewlineStyle.LF, "mine", now = 2)
        assertTrue(stale.generation != newer.generation)
        val edited = journal.drafts.save(loc, base, TextEncoding.UTF8, NewlineStyle.LF, "mine!", now = 3)
        val error = assertThrows(FsException::class.java) {
            Documents.save(fs, loc, "mine".toByteArray(), base, journal, newer)
        }
        assertEquals(FsError.IO, error.error)
        assertEquals("The recovery draft changed while saving. Save again.", error.userMessage)
        val shown = saveFailure("a.txt", error)
        assertTrue(shown, shown.contains("Save again") && shown.contains("original is unchanged"))
        assertFalse(shown, shown.contains("interrupted save") || shown.contains(".."))
        assertEquals("Saving a.txt failed. Disk full. Your edits remain here. Reopen to check for an interrupted save.",
            saveFailure("a.txt", FsException(FsError.IO, "Disk full.")))
        assertEquals("old", String(fs.files.getValue(loc.path)))
        assertEquals(edited, journal.drafts.find(loc))
        journal.drafts.save(loc, base, TextEncoding.UTF8, NewlineStyle.LF, "mine", now = 4)
        Documents.save(fs, loc, "mine".toByteArray(), base, journal, stale)
        assertEquals("mine", String(fs.files.getValue(loc.path)))
        // The save record names the generation it verified, so that one is retired.
        assertNull(journal.drafts.find(loc))
        assertFalse(journal.pending(loc))
    }

    @Test fun pendingSaveCanBeFoundEvenWhenTheDraftAndOriginalAreMissing() {
        val fs = fsWith("old".toByteArray()).apply { crashAfterBackup = true }
        val base = Documents.observe(fs, loc)!!
        val dir = tmp.newFolder()
        val journal = SaveJournal(dir)
        assertThrows(InterruptedException::class.java) { save(fs, "mine".toByteArray(), base, journal) }
        journal.drafts.delete(loc)
        val fresh = SaveJournal(dir)
        assertTrue(fresh.drafts.list().isEmpty())
        fresh.restoreBackup(fs, fresh.pendingRow(fresh.pendingLocations().single()))
        assertEquals("old", String(fs.files.getValue(loc.path)))
    }

    @Test fun opensTextAndSavesUnchangedBytesIdentically() {
        val original = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "key = välue\r\nother = 1\r\n".toByteArray()
        val fs = fsWith(original)
        val opened = Documents.open(fs, loc, limit) as Opened.Text
        assertEquals(TextEncoding("UTF-8", bom = true), opened.encoding)
        assertEquals(NewlineStyle.CRLF, opened.newlines.dominant)
        val bytes = (TextCodec.encode(opened.text, opened.encoding) as EncodeResult.Ok).bytes
        val out = save(fs, bytes, opened.baseline, SaveJournal(tmp.newFolder()))
        assertTrue(fs.approved === opened.baseline.entry)
        assertArrayEquals(original, fs.files[loc.path])
        assertFalse(out.atomic)
        assertEquals(TextCodec.sha256(original), out.baseline.sha256)
    }

    @Test fun weakMetadataCannotHideEditsDuringStaging() {
        val fs = fsWith("old".toByteArray(), modified = null)
        val base = (Documents.open(fs, loc, limit) as Opened.Text).baseline
        val journal = SaveJournal(tmp.newFolder())
        fs.afterWrite = { fs.files[loc.path] = "new".toByteArray() }
        val error = assertThrows(FsException::class.java) { save(fs, "mine".toByteArray(), base, journal) }
        assertEquals(FsError.EXISTS, error.error)
        assertNull(fs.approved)
        assertEquals("new", String(fs.files.getValue(loc.path)))
    }

    @Test fun rejectsChangedVersionAndUnavailableReplacement() {
        val fs = fsWith("old".toByteArray())
        val base = (Documents.open(fs, loc, limit) as Opened.Text).baseline
        val journal = SaveJournal(tmp.newFolder())
        fs.replace = false
        assertEquals(FsError.UNSUPPORTED, assertThrows(FsException::class.java) {
            save(fs, "mine".toByteArray(), base, journal)
        }.error)
        assertEquals(0, fs.writes)
        fs.replace = true
        fs.times[loc.path] = 6000L
        assertEquals(FsError.EXISTS, assertThrows(FsException::class.java) {
            save(fs, "mine".toByteArray(), base, journal)
        }.error)
        assertEquals("old", String(fs.files.getValue(loc.path)))
    }

    @Test fun failedPublishLeavesOriginalAndRecoveryRecord() {
        val fs = fsWith("old".toByteArray()).apply { failPublish = true }
        val base = (Documents.open(fs, loc, limit) as Opened.Text).baseline
        val journal = SaveJournal(tmp.newFolder())
        assertThrows(FsException::class.java) { save(fs, "mine".toByteArray(), base, journal) }
        assertEquals("old", String(fs.files.getValue(loc.path)))
        assertTrue(journal.pending(loc))
        assertTrue(journal.reconcile(fs, loc)!!.contains(".fx-edit-"))
        assertFalse(journal.pending(loc))
    }

    @Test fun theBackupIsRestoredAfterTheVolumeGotAnotherNumber() {
        for (sameFile in listOf(true, false)) {
            val fs = fsWith("old".toByteArray()).apply { crashAfterBackup = true; device = 113; inodes[loc.path] = 7 }
            val base = (Documents.open(fs, loc, limit) as Opened.Text).baseline
            val directory = tmp.newFolder()
            assertThrows(InterruptedException::class.java) {
                save(fs, "mine".toByteArray(), base, SaveJournal(directory))
            }
            fs.device = 108
            val backup = fs.files.keys.single { ".fx-backup-" in it }
            if (!sameFile) fs.inodes[backup] = 8
            val fresh = SaveJournal(directory)
            if (sameFile) {
                fresh.restoreBackup(fs, fresh.pendingRow(loc))
                assertEquals("old", String(fs.files.getValue(loc.path)))
            } else {
                assertThrows(java.io.IOException::class.java) { fresh.restoreBackup(fs, fresh.pendingRow(loc)) }
                assertNull(fs.files[loc.path])
                assertTrue(backup in fs.files)
            }
        }
    }

    @Test fun restartRestoresVerifiedBackupWithoutOverwritingANewArrival() {
        for (race in listOf(false, true)) {
            val fs = fsWith("old".toByteArray()).apply { crashAfterBackup = true }
            val base = (Documents.open(fs, loc, limit) as Opened.Text).baseline
            val directory = tmp.newFolder()
            assertThrows(InterruptedException::class.java) {
                save(fs, "mine".toByteArray(), base, SaveJournal(directory))
            }
            assertNull(fs.files[loc.path])
            if (race) fs.files[loc.path] = "other".toByteArray()
            val fresh = SaveJournal(directory)
            val row = fresh.pendingRow(loc)
            if (race) {
                assertThrows(java.io.IOException::class.java) { fresh.restoreBackup(fs, row) }
                assertNotNull(fresh.reconcile(fs, loc))
            } else {
                assertThrows(java.io.IOException::class.java) { fresh.reconcile(fs, loc) }
                assertNull(fs.files[loc.path])
                fresh.restoreBackup(fs, row)
            }
            assertEquals(if (race) "other" else "old", String(fs.files.getValue(loc.path)))
            assertEquals(race, fs.files.keys.any { it.contains(".fx-backup-") })
            if (race) {
                assertTrue(fresh.pending(loc))
                fs.files.remove(loc.path)
                fresh.restoreBackup(fs, fresh.pendingRow(loc))
                assertEquals("old", String(fs.files.getValue(loc.path)))
            }
            assertNull(fresh.reconcile(fs, loc))
        }
    }

    @Test fun webDavStageUsesUnusedNameAndChecksConditionalWriteReceipt() {
        val fs = MemoryFs().apply { expectUnused = true; receipt = "v1"; etag = "v1" }
        val bytes = "mine".toByteArray()
        fun stage() = fs.stage(fs.parent(loc), bytes.size.toLong(), TextCodec.sha256(bytes), createOnWrite = true) {
            it.write(bytes)
        }
        assertEquals("v1", stage().etag)
        fs.etag = "v2"
        assertThrows(java.io.IOException::class.java) { stage() }
    }

    /** Kills the app at each backend call and each sync of the save record, then opens the draft from the list. */
    @Test fun openingTheDraftAfterASaveDiedAtAnyStepNeverLosesText() = runBlocking {
        for (replacing in listOf(true, false)) {
            var dieAt = 0
            var finishedByOpening = 0
            var saved = false
            while (!saved) {
                val fs = if (replacing) fsWith("old".toByteArray()) else MemoryFs()
                val base = if (replacing) (Documents.open(fs, loc, limit) as Opened.Text).baseline else null
                val directory = tmp.newFolder()
                val writer = SaveJournal(directory, sync = { fs.step(); syncRecoveryDirectory(it) })
                val draft = writer.drafts.save(loc, base, TextEncoding.UTF8, NewlineStyle.LF, "mine")
                fs.dieAt = dieAt
                saved = runCatching { Documents.save(fs, loc, "mine".toByteArray(), base, writer, draft) }.isSuccess
                fs.dieAt = null
                val at = "replacing=$replacing, step ${dieAt++}"
                assertTrue("$at: the save never finishes", dieAt <= 100)

                val journal = SaveJournal(directory)
                val file = fs.files[loc.path]?.let(::String)
                val listed = journal.drafts.list().singleOrNull()
                if (listed == null) {
                    assertEquals(at, "mine", file)
                    continue
                }
                val opened = openOrRecover(journal, loc, listed, { fs }, {}) { Loading.Failed("the file", null) }
                if (file == "mine") {
                    // The save did finish. Its draft and record go, and the file opens.
                    assertEquals(at, Loading.Failed("the file", null), opened)
                    assertFalse(at, journal.pending(loc))
                    assertNull(at, journal.drafts.find(loc))
                    finishedByOpening++
                } else {
                    assertEquals(at, "mine", ((opened as Loading.Ready).opened as Opened.Text).text)
                    assertEquals(at, draft, journal.drafts.find(loc))
                    if (replacing) assertTrue(at, fs.files.values.any { String(it) == "old" })
                }
            }
            assertTrue("$finishedByOpening", finishedByOpening > 0)
            assertTrue("$dieAt", dieAt > 10)
        }
    }

    @Test fun restartRefusesAnUnrelatedBackupEvenWithTheSameSize() {
        val fs = fsWith("old".toByteArray()).apply { crashAfterBackup = true }
        val base = (Documents.open(fs, loc, limit) as Opened.Text).baseline
        val journal = SaveJournal(tmp.newFolder())
        assertThrows(InterruptedException::class.java) { save(fs, "mine".toByteArray(), base, journal) }
        val backup = fs.files.keys.single { it.contains(".fx-backup-") }
        fs.files[backup] = "bad".toByteArray()
        assertThrows(java.io.IOException::class.java) { journal.restoreBackup(fs, journal.pendingRow(loc)) }
        assertThrows(java.io.IOException::class.java) { journal.reconcile(fs, loc) }
        assertTrue(journal.pending(loc))
        assertNull(fs.files[loc.path])
        assertEquals("bad", String(fs.files.getValue(backup)))
    }

    @Test fun recreationCannotOverwriteAnArrivalDuringUpload() {
        val fs = MemoryFs()
        fs.afterWrite = { fs.files[loc.path] = "new".toByteArray() }
        val journal = SaveJournal(tmp.newFolder())
        val error = assertThrows(FsException::class.java) { save(fs, "mine".toByteArray(), null, journal) }
        assertEquals(FsError.EXISTS, error.error)
        assertEquals("new", String(fs.files.getValue(loc.path)))
        assertNull(fs.approved)
    }

    @Test fun changedValidatorRequiresNewApprovalEvenForIdenticalBytes() {
        val fs = fsWith("old".toByteArray()).apply { etag = "first" }
        val base = (Documents.open(fs, loc, limit) as Opened.Text).baseline
        fs.etag = "second"
        val observed = Documents.observe(fs, loc)!!
        assertFalse(Documents.sameVersion(base, observed))
        val journal = SaveJournal(tmp.newFolder())
        assertEquals(FsError.EXISTS, assertThrows(FsException::class.java) {
            save(fs, "mine".toByteArray(), base, journal)
        }.error)
        assertEquals(0, fs.writes)
        save(fs, "mine".toByteArray(), observed, journal)
        assertTrue(fs.approved === observed.entry)
    }

    @Test fun exportsVerifiedDraftNextToRemoteOriginalWithoutReplacing() {
        val fs = fsWith("old".toByteArray())
        val store = DraftStore(tmp.newFolder())
        val base = (Documents.open(fs, loc, limit) as Opened.Text).baseline
        val draft = store.save(loc, base, TextEncoding.UTF8, NewlineStyle.LF, "mine")
        val parent = fs.parent(loc)
        val target = store.exportSibling(draft, fs, parent, "recovered.txt")
        assertEquals("/etc/recovered.txt", (target as Location.Remote).path)
        assertEquals("mine", String(fs.files.getValue(target.path)))
        assertThrows(FsException::class.java) { store.exportSibling(draft, fs, parent, loc.name) }
        assertEquals("old", String(fs.files.getValue(loc.path)))
        assertEquals(base, store.recover(draft.key)!!.baseline)
    }

    @Test fun classifiesBinaryLargeAndUndecodableFiles() {
        assertTrue(Documents.open(fsWith(byteArrayOf(0x7F, 0x45, 0x4C, 0x46, 2, 1, 1, 0, 0, 0)), loc, limit) is Opened.Binary)
        val big = ByteArray(2048) { 'a'.code.toByte() }
        val large = Documents.open(fsWith(big), loc, 1024)
        assertTrue(large is Opened.LargeText)
        val bigBinary = ByteArray(2048).also { it[10] = 0 }
        assertTrue(Documents.open(fsWith(bigBinary), loc, 1024) is Opened.Binary)

        val latin1 = "naïve café\n".toByteArray(Charsets.ISO_8859_1)
        val unknown = Documents.open(fsWith(latin1), loc, limit)
        assertTrue(unknown is Opened.UnknownEncoding)
        unknown as Opened.UnknownEncoding
        val chosen = Documents.reinterpret(loc, unknown.bytes, unknown.baseline, TextEncoding("ISO-8859-1"))
        assertEquals("naïve café\n", (chosen as Opened.Text).text)
    }

    @Test fun externalChangeDetectedEvenWithSameSizeAndTime() {
        val fs = fsWith("value=1\n".toByteArray(), modified = 5000L)
        val opened = Documents.open(fs, loc, limit) as Opened.Text
        assertEquals(ExternalState.Unchanged, Documents.checkExternal(fs, loc, opened.baseline))
        // Same size, same reported time (coarse remote timestamps), different bytes.
        fs.files[loc.path] = "value=2\n".toByteArray()
        assertTrue(Documents.checkExternal(fs, loc, opened.baseline) is ExternalState.Changed)
        // A differing size is a change without re-reading.
        fs.files[loc.path] = "value=22\n".toByteArray()
        assertTrue(Documents.checkExternal(fs, loc, opened.baseline) is ExternalState.Changed)
        fs.files.remove(loc.path)
        assertEquals(ExternalState.Missing, Documents.checkExternal(fs, loc, opened.baseline))
    }

    @Test fun missingTimestampsFallBackToHashing() {
        val fs = fsWith("a\n".toByteArray(), modified = null)
        val opened = Documents.open(fs, loc, limit) as Opened.Text
        assertNull(opened.baseline.modified)
        assertEquals(ExternalState.Unchanged, Documents.checkExternal(fs, loc, opened.baseline))
        fs.files[loc.path] = "b\n".toByteArray()
        assertTrue(Documents.checkExternal(fs, loc, opened.baseline) is ExternalState.Changed)
    }

    @Test fun draftsRoundTripAndListByName() {
        val store = DraftStore(tmp.newFolder("drafts"))
        val base = Baseline(10, 1234L, "abc")
        val local = Location.Local("/sdcard/notes/todo.md")
        store.save(loc, base, TextEncoding("UTF-16LE", bom = true), NewlineStyle.CRLF, "remote 🦀\r\ntext", now = 100)
        store.save(local, null, TextEncoding.UTF8, NewlineStyle.LF, "local", now = 200)

        val d = store.find(loc)
        assertNotNull(d)
        d!!
        assertEquals(loc, d.location)
        assertEquals("app.conf", d.fileName)
        assertEquals("sftp://host/etc/app.conf", d.address)
        assertEquals(base, d.baseline)
        assertEquals(TextEncoding("UTF-16LE", bom = true), d.encoding)
        assertEquals(NewlineStyle.CRLF, d.newline)
        assertEquals("remote 🦀\r\ntext", store.text(d))

        assertEquals(listOf("todo.md", "app.conf"), store.list().map { it.fileName })
        assertNull(store.find(local)!!.baseline)

        // Its owner replaces the draft for the same location.
        store.save(loc, base, TextEncoding.UTF8, NewlineStyle.LF, "newer", now = 300, replaces = d)
        assertEquals(2, store.list().size)
        assertEquals("newer", store.text(store.find(loc)!!))

        store.delete(loc)
        assertNull(store.find(loc))
        assertEquals(1, store.list().size)
    }

    @Test fun damagedDraftTextIsNotRestored() {
        val dir = tmp.newFolder("drafts2")
        val store = DraftStore(dir)
        val d = store.save(loc, null, TextEncoding.UTF8, NewlineStyle.LF, "important text")
        java.io.File(dir, "${d.key}.txt").writeText("importa")
        assertNull(store.text(d))
    }
}
