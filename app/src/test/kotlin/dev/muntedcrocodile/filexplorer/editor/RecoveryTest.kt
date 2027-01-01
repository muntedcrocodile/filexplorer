// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class RecoveryTest {
    @get:Rule val temp = TemporaryFolder()

    private val local = object : FileSystem by JavaIoFileSystem {
        override fun capabilities(location: Location) = JavaIoFileSystem.capabilities(location).copy(publishNoReplace = true)
        override fun publishNoReplace(staged: Location, newName: String) = rename(staged, newName)
    }

    @Test fun saveAsRetiresDraftOnlyAfterTheDestinationDirectoryIsSynced() {
        val dir = temp.newFolder()
        val parent = Location.Local(dir.path)
        val store = DraftStore(temp.newFolder())
        val source = Location.Remote("offline", "/note")
        val draft = store.save(source, null, TextEncoding.UTF8, NewlineStyle.LF, "draft")
        assertThrows(DestinationSyncException::class.java) {
            Documents.saveCopy(local, parent, "first", "draft".toByteArray(), store, draft) {
                assertEquals(dir, it)
                assertEquals("draft", dir.resolve("first").readText())
                throw IOException("sync failed")
            }
        }
        assertEquals(draft, store.find(source))
        Documents.saveCopy(local, parent, "second", "draft".toByteArray(), store, draft) {
            assertEquals(draft, store.find(source))
            syncRecoveryDirectory(it)
        }
        assertNull(store.find(source))
    }

    @Test fun recoveryMessagesShowTheName() {
        val dir = temp.newFolder("a\nb")
        val target = dir.resolve("note").apply { writeText("old") }
        val location = Location.Local(target.path)
        val base = Documents.observe(local, location)!!
        val journal = SaveJournal(temp.newFolder())
        val draft = journal.drafts.save(location, base, TextEncoding.UTF8, NewlineStyle.LF, "new")
        val stage = local.stage(Location.Local(dir.path), 3, TextCodec.sha256("new".toByteArray())) { it.write("new".toByteArray()) }
        val backup = journal.begin(location, base, stage, TextCodec.sha256("new".toByteArray()), 3, draft)
        dir.resolve(backup).writeText("old")
        val shown = dir.path.replace("\n", "\\n")
        assertEquals("An interrupted save left a backup at $shown/$backup. Both files were kept. Edited copy kept at $shown/${stage.name}.",
            journal.reconcile(local, location))
    }

    @Test fun restoreKeepsJournalUntilDestinationSyncCanBeReplayed() {
        val dir = temp.newFolder()
        val target = dir.resolve("note").apply { writeText("old") }
        val location = Location.Local(target.path)
        val base = Documents.observe(local, location)!!
        val records = temp.newFolder()
        val journal = SaveJournal(records, sync = {
            if (it == dir) throw IOException("sync failed")
            syncRecoveryDirectory(it)
        })
        val draft = journal.drafts.save(location, base, TextEncoding.UTF8, NewlineStyle.LF, "new")
        val hash = TextCodec.sha256("new".toByteArray())
        val stage = local.stage(Location.Local(dir.path), 3, hash) { it.write("new".toByteArray()) }
        val backup = journal.begin(location, base, stage, hash, 3, draft)
        local.rename(location, backup)
        assertThrows(DestinationSyncException::class.java) { journal.restoreBackup(local, journal.pendingRow(location)) }
        assertEquals("old", target.readText())
        assertThrows(DestinationSyncException::class.java) { journal.reconcile(local, location) }
        assertEquals(draft, journal.pendingRow(location).draft)
        SaveJournal(records).reconcile(local, location)
        assertFalse(journal.pending(location))
        assertEquals(draft, journal.drafts.find(location))
    }

    @Test fun establishingRecoveryFoldersRetriesParentSyncEvenWhenAlreadyVisible() {
        val parent = temp.newFolder()
        for (name in listOf("drafts", "editor-saves")) {
            val child = parent.resolve(name)
            assertThrows(IOException::class.java) {
                establishRecoveryDirectory(child) { assertEquals(parent, it); throw IOException("sync failed") }
            }
            assertTrue(child.isDirectory)
            var retried = false
            establishRecoveryDirectory(child) { assertEquals(parent, it); retried = true }
            assertTrue(retried)
        }
    }

    @Test fun interruptedPublicationLeavesOneRecoverableGeneration() {
        val dir = temp.newFolder()
        val file = temp.newFile()
        val loc = Location.Local(file.path)
        val store = DraftStore(dir)
        val draft = store.save(loc, null, TextEncoding.UTF8, NewlineStyle.CR, "old")
        val attempts = mutableSetOf<File>()
        val interrupted = DraftStore(dir) { part, _ ->
            assertTrue(attempts.add(part))
            assertTrue(part.length() > 0)
            assertEquals(listOf(draft), store.list())
            false
        }
        repeat(2) {
            assertThrows(IOException::class.java) {
                interrupted.save(loc, null, TextEncoding.UTF8, NewlineStyle.LF, "new", replaces = draft)
            }
        }
        assertEquals(1, dir.listFiles()!!.size)
        file.writeBytes(ByteArray(100_000))
        fun current() = store.recover(loc, store.list().single { it.key == store.keyFor(loc) }.id)
        val recovered = current()!!
        assertEquals("old", recovered.text)
        assertEquals(NewlineStyle.CR, recovered.draft!!.newline)
        assertEquals(draft, recovered.draft)
        file.delete()
        assertEquals("old", current()!!.text)
        store.save(loc, null, TextEncoding.UTF8, NewlineStyle.LF, "new")
        assertNull(store.text(draft))
        assertEquals("new", current()!!.text)
    }

    @Test fun legacySidecarIsReadableAndMigratedOnlyOnSuccessfulPublish() {
        val dir = temp.newFolder()
        val store = DraftStore(dir)
        val loc = Location.Local("/legacy")
        val key = store.keyFor(loc)
        val bytes = "first".toByteArray()
        File(dir, "$key.txt").writeBytes(bytes)
        val sidecar = File(dir, "$key.json")
        sidecar.writeText(JSONObject().put("version", 1).put("location", loc.toJson())
            .put("fileName", loc.name).put("address", loc.display).put("charset", "UTF-8")
            .put("newline", "LF").put("savedAt", 100).put("textLength", 5)
            .put("textSha256", TextCodec.sha256(bytes)).toString())
        fun current() = store.recover(loc, store.list().single { it.key == store.keyFor(loc) }.id)
        assertEquals("first", current()!!.text)
        store.save(loc, null, TextEncoding.UTF8, NewlineStyle.LF, "second")
        assertFalse(sidecar.exists())
        assertEquals("second", current()!!.text)
    }

    @Test fun legacyDraftOverLineBudgetExportsWithoutReplacingAnything() {
        val dir = temp.newFolder()
        val original = temp.newFile().apply { writeText("unchanged") }
        val loc = Location.Local(original.path)
        val store = DraftStore(dir)
        val key = store.keyFor(loc)
        val text = "ä".repeat(EditBudget().maxLine * 4) + "\r\n🦀"
        val bytes = text.toByteArray()
        val payload = File(dir, "$key.txt").apply { writeBytes(bytes) }
        File(dir, "$key.json").writeText(JSONObject().put("version", 1).put("location", loc.toJson())
            .put("fileName", loc.name).put("address", loc.display).put("charset", "UTF-16LE")
            .put("newline", "CRLF").put("savedAt", 100).put("textLength", text.length)
            .put("textSha256", TextCodec.sha256(bytes)).toString())
        val draft = store.list().single()
        assertNull(store.recover(loc, draft.id))
        val target = File(original.parentFile, "recovered.txt")
        val fs = object : FileSystem by JavaIoFileSystem {
            override fun capabilities(location: Location) = JavaIoFileSystem.capabilities(location).copy(publishNoReplace = true)
            override fun publishNoReplace(staged: Location, newName: String): Location {
                assertFalse(target.exists())
                assertArrayEquals(bytes, File((staged as Location.Local).path).readBytes())
                return rename(staged, newName)
            }
        }
        fun export(file: File) = store.exportSibling(draft, fs, Location.Local(file.parent!!), file.name)
        export(target)
        assertArrayEquals(bytes, target.readBytes())
        assertThrows(FsException::class.java) { export(original) }
        assertEquals("unchanged", original.readText())
        payload.appendText("corruption")
        val rejected = File(original.parentFile, "bad.txt")
        assertThrows(IOException::class.java) { export(rejected) }
        assertFalse(rejected.exists())
    }

    @Test fun restoreAndDiscardExcludeInputAndEachOtherDuringBlockedIo() = runBlocking {
        var editable = true
        val guard = DraftTransition { editable = !it }
        for (action in listOf("restore", "discard")) {
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val job = launch {
                guard.run {
                    entered.complete(Unit)
                    resume.await()
                    assertFalse(action, editable)
                }
            }
            entered.await()
            assertFalse(action, editable)
            guard.run { fail("Overlapping transition") }
            assertTrue(guard.active)
            resume.complete(Unit)
            job.join()
            assertTrue(editable)
        }
    }

    @Test fun onlyCurrentRevisionClosesEvenIfDraftCleanupSuspends() = runBlocking {
        var revision = 1L
        var retained = 0L
        suspend fun finish(clear: suspend () -> Unit) =
            finishSave(1, { revision }, clear, { retained = revision })
        assertTrue(finish {})
        assertFalse(finish { revision++ })
        assertEquals(2L, retained)
        revision++
        assertFalse(finish { fail("Must keep the newer draft") })
        assertEquals(3L, retained)
    }
}
