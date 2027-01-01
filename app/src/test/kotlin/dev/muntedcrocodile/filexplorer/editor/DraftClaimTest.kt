// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

internal fun DraftStore.text(draft: Draft): String? = open(draft)?.text

class DraftClaimTest {
    @get:Rule val temp = TemporaryFolder()

    private val local = object : FileSystem by JavaIoFileSystem {
        override fun capabilities(location: Location) = JavaIoFileSystem.capabilities(location).copy(publishNoReplace = true)
        override fun publishNoReplace(staged: Location, newName: String) = rename(staged, newName)
    }

    private fun DraftStore.keep(location: Location, text: String, now: Long = 1) =
        save(location, null, TextEncoding.UTF8, NewlineStyle.LF, text, now)

    private fun DraftClaim.write(text: String) = write(null, TextEncoding.UTF8, NewlineStyle.LF, text)

    /** Every draft a restarted app can list and restore. */
    private fun texts(dir: File) = DraftStore(dir).run { list().map { recover(it.location, it.id)!!.text }.sorted() }

    private fun legacy(dir: File, location: Location, text: String) {
        val key = DraftStore(dir).keyFor(location)
        File(dir, "$key.txt").writeText(text)
        File(dir, "$key.json").writeText(JSONObject().put("version", 1).put("location", location.toJson())
            .put("fileName", location.name).put("address", location.display).put("charset", "UTF-8").put("bom", false)
            .put("newline", "LF").put("savedAt", 100).put("textLength", text.length)
            .put("textSha256", TextCodec.sha256(text.toByteArray())).toString())
    }

    @Test fun declinedDraftSurvivesTheNextDraft() {
        val dir = temp.newFolder()
        val location = Location.Local("/note")
        val declined = DraftStore(dir).keep(location, "A")
        DraftStore(dir).keep(location, "B", now = 2)
        assertEquals(listOf("A", "B"), texts(dir))
        val store = DraftStore(dir)
        val kept = store.list().single { it.generation == declined.generation }
        store.retire(kept.location, kept.id)
        assertEquals(listOf("B"), texts(dir))
    }

    @Test fun declinedDraftSurvivesASave() {
        val folder = temp.newFolder()
        val location = Location.Local(folder.resolve("note").path)
        val journal = SaveJournal(temp.newFolder())
        val drafts = journal.drafts
        drafts.keep(location, "A")
        val own = drafts.keep(location, "B", now = 2)
        Documents.save(local, location, "B".toByteArray(), null, journal, own)
        assertEquals("B", folder.resolve("note").readText())
        assertNull(drafts.find(location))
        assertEquals(listOf("A"), drafts.list().map { drafts.text(it) })
    }

    @Test fun declinedDraftSurvivesSaveAsAndCrashRecovery() {
        val folder = temp.newFolder()
        val location = Location.Local(folder.resolve("note").path)
        val journal = SaveJournal(temp.newFolder())
        val drafts = journal.drafts
        drafts.keep(location, "A")
        val claim = DraftClaim(drafts, location)
        Documents.saveCopy(local, Location.Local(folder.path), "copy", "B".toByteArray(), drafts, claim.write("B"))
        assertEquals(listOf("A"), drafts.list().map { drafts.text(it) })

        // The app dies after the new file is in place, while another editor holds the current draft.
        val own = claim.write("C")
        val hash = TextCodec.sha256("C".toByteArray())
        val stage = local.stage(Location.Local(folder.path), 1, hash) { it.write("C".toByteArray()) }
        journal.begin(location, null, stage, hash, 1, own)
        local.rename(stage.location, "note")
        DraftClaim(drafts, location).write("D")
        journal.reconcile(local, location)
        assertFalse(journal.pending(location))
        assertEquals(listOf("A", "D"), drafts.list().map { drafts.text(it)!! }.sorted())
    }

    @Test fun discardingAnInterruptedSaveRemovesOnlyItsOwnDraft() {
        val location = Location.Local(temp.newFolder().resolve("note").path)
        val journal = SaveJournal(temp.newFolder())
        val drafts = journal.drafts
        drafts.keep(location, "A")
        val own = DraftClaim(drafts, location).write("B")
        val hash = TextCodec.sha256("B".toByteArray())
        val stage = local.stage(local.parent(location)!!, 1, hash) { it.write("B".toByteArray()) }
        journal.begin(location, null, stage, hash, 1, own)
        DraftClaim(drafts, location).write("C")
        val row = journal.pendingRow(location)
        assertEquals("B", drafts.text(row.draft!!))
        // The row shows only its own draft, so the list still has the newest and the set-aside one.
        val listed = journal.recovery()
        assertEquals(listOf(row), listed.pending)
        assertEquals(listOf("A", "C"), listed.drafts.map { drafts.text(it)!! }.sorted())
        journal.discard(row)
        assertFalse(journal.pending(location))
        assertEquals(listOf("A", "C"), drafts.list().map { drafts.text(it)!! }.sorted())
    }

    @Test fun severalSetAsideDraftsSurviveAndOwnDraftsDoNotPileUp() {
        val dir = temp.newFolder()
        val location = Location.Local("/note")
        val store = DraftStore(dir)
        store.keep(location, "A")
        repeat(3) { DraftClaim(store, location).write("B$it") }
        assertEquals(listOf("A", "B0", "B1", "B2"), texts(dir))
        var notices = 0
        val claim = DraftClaim(store, location) { notices++ }
        repeat(3) { claim.write("C$it") }
        assertEquals(1, notices)
        assertEquals(listOf("A", "B0", "B1", "B2", "C2"), texts(dir))
        claim.discard()
        assertEquals(listOf("A", "B0", "B1", "B2"), texts(dir))
    }

    @Test fun editorsOnOneFileKeepEachOthersDrafts() {
        val dir = temp.newFolder()
        val location = Location.Local("/note")
        val first = DraftClaim(DraftStore(dir), location)
        val second = DraftClaim(DraftStore(dir), location)
        repeat(3) {
            first.write("first $it")
            second.write("second $it")
            assertEquals(listOf("first $it", "second $it"), texts(dir))
        }
        first.discard()
        assertEquals(listOf("second 2"), texts(dir))
        first.discard()
        assertEquals(listOf("second 2"), texts(dir))
    }

    @Test fun ofTwoDraftsWithTheSameTextTheOpenedOneIsReplaced() {
        val store = DraftStore(temp.newFolder())
        val location = Location.Local("/note")
        val a = store.keep(location, "same")
        val b = store.keep(location, "same", now = 2)
        DraftClaim(store, location).apply { adopt(store.recover(location, a.id)!!.draft) }.write("edited")
        assertEquals(setOf("same", "edited"), store.list().map { store.text(it) }.toSet())
        assertNull(store.find(location, a.id))
        assertNotNull(store.find(location, b.id))
    }

    @Test fun restoredSetAsideDraftIsReplacedOnlyByItsEditor() {
        val dir = temp.newFolder()
        val location = Location.Local("/note")
        val store = DraftStore(dir)
        val a = store.keep(location, "A")
        store.keep(location, "B", now = 2)
        val opened = store.recover(location, a.id)!!
        val claim = DraftClaim(store, location).apply { adopt(opened.draft) }
        claim.write("A edited")
        assertEquals(listOf("A edited", "B"), texts(dir))
        assertEquals("A edited", store.text(store.find(location)!!))
    }

    @Test fun discardingAListedDraftFollowsItAfterTheCurrentKeyChangesHands() {
        val dir = temp.newFolder()
        val location = Location.Local("/note")
        val store = DraftStore(dir)
        val a = store.keep(location, "A")
        store.keep(location, "B", now = 2)
        val listed = store.list().single { it.textSha256 == TextCodec.sha256("B".toByteArray()) }
        assertEquals(store.keyFor(location), listed.key)
        DraftClaim(store, location).run { adopt(a); write("A edited") }
        assertEquals("A edited", store.text(store.find(location)!!))
        store.retire(listed.location, listed.id)
        assertEquals(listOf("A edited"), texts(dir))
        store.retire(listed.location, listed.id)
        assertEquals(listOf("A edited"), texts(dir))
    }

    @Test fun legacyDraftIsSetAsideListedAndRestorable() {
        val dir = temp.newFolder()
        val location = Location.Remote("server", "/note")
        legacy(dir, location, "ä old")
        val store = DraftStore(dir)
        val offered = store.find(location)!!
        assertEquals("ä old", store.text(offered))
        DraftClaim(store, location).write("B")
        assertEquals(listOf("B", "ä old"), texts(dir))
        assertEquals(100L, store.list().single { it.generation == null }.savedAt)

        // Restoring it, or discarding it from the prompt, removes exactly that draft.
        DraftClaim(store, location).run { adopt(offered); discard() }
        assertEquals(listOf("B"), texts(dir))
        val other = Location.Local("/other")
        legacy(dir, other, "legacy")
        DraftClaim(store, other).run { adopt(store.find(other)); write("edited") }
        assertEquals(listOf("B", "edited"), texts(dir))
    }

    /** The app died after publishing [text] and before recording it. */
    private fun interruptedSave(journal: SaveJournal, location: Location, text: String): Draft {
        val own = DraftClaim(journal.drafts, location).write(text)
        val hash = TextCodec.sha256(text.toByteArray())
        val size = text.length.toLong()
        val stage = local.stage(local.parent(location)!!, size, hash) { it.write(text.toByteArray()) }
        journal.begin(location, null, stage, hash, size, own)
        local.rename(stage.location, location.name)
        return own
    }

    private fun open(journal: SaveJournal, location: Location, draft: Draft, notices: MutableList<String?>,
        fs: () -> FileSystem = { local }) = runBlocking {
        openOrRecover(journal, location, draft, fs, { notices += it }) { Loading.Failed("the file", null) }
    }

    @Test fun selectedDraftOpensOnlyAfterAnInterruptedSaveIsReconciled() {
        val location = Location.Local(temp.newFolder().resolve("note").path)
        val journal = SaveJournal(temp.newFolder())
        interruptedSave(journal, location, "saved")
        val other = DraftClaim(journal.drafts, location).write("other")
        val notices = mutableListOf<String?>()
        val opened = (open(journal, location, other, notices) as Loading.Ready).opened as Opened.Text
        assertEquals("other", opened.text)
        assertFalse(journal.pending(location))
        assertTrue("$notices", notices.single().orEmpty().contains("completed"))
    }

    @Test fun draftThatTurnsOutToBeSavedOpensTheFileInstead() {
        val location = Location.Local(temp.newFolder().resolve("note").path)
        val journal = SaveJournal(temp.newFolder())
        val own = interruptedSave(journal, location, "saved")
        val notices = mutableListOf<String?>()
        assertEquals(Loading.Failed("the file", null), open(journal, location, own, notices))
        assertFalse(journal.pending(location))
        assertTrue("$notices", notices.single().orEmpty().contains("completed"))
    }

    @Test fun selectedDraftStillOpensWhenTheInterruptedSaveCannotBeResolved() {
        val location = Location.Local(temp.newFolder().resolve("note").path)
        val journal = SaveJournal(temp.newFolder())
        val own = interruptedSave(journal, location, "saved")
        val notices = mutableListOf<String?>()
        val opened = open(journal, location, own, notices) { throw FsException(FsError.DISCONNECTED, "offline") }
        assertEquals("saved", ((opened as Loading.Ready).opened as Opened.Text).text)
        assertTrue(journal.pending(location))
        assertTrue("$notices", notices.single().orEmpty().contains("offline"))
    }

    @Test fun selectedDraftIsNeverSwappedForANewerOne() {
        val location = Location.Local(temp.newFolder().resolve("note").path)
        val journal = SaveJournal(temp.newFolder())
        val editor = DraftClaim(journal.drafts, location)
        val picked = editor.write("picked")
        // Another editor writes its own draft, which takes the picked one's place and sets it aside.
        DraftClaim(journal.drafts, location).write("other")
        val opened = (open(journal, location, picked, mutableListOf()) as Loading.Ready).opened as Opened.Text
        assertEquals("picked", opened.text)
        // The picked draft's own editor replaces it with a newer one, so it no longer exists.
        editor.write("newer")
        assertEquals(Loading.Failed("The unsaved changes are missing, damaged or too large to edit safely.", null),
            open(journal, location, picked, mutableListOf()))
        assertEquals(listOf("newer", "other"), journal.drafts.list().map { journal.drafts.text(it) }.sortedBy { it })
    }

    @Test fun failureToSetAsideLeavesTheDraftAndRefusesTheWrite() {
        val location = Location.Local("/note")
        for (old in listOf(false, true)) {
            val dir = temp.newFolder()
            if (old) legacy(dir, location, "A") else DraftStore(dir).keep(location, "A")
            val current = File(dir, "${DraftStore(dir).keyFor(location)}.txt")
            val before = current.readBytes()
            // Only the final publication over the current key would succeed.
            val store = DraftStore(dir) { from, to -> to == current && from.renameTo(to) }
            assertThrows(IOException::class.java) { DraftClaim(store, location).write("B") }
            assertArrayEquals(before, current.readBytes())
            assertEquals(listOf("A"), texts(dir))
        }
    }

    @Test fun unreadableDraftIsKeptOnDisk() {
        val dir = temp.newFolder()
        val location = Location.Local("/note")
        val current = File(dir, "${DraftStore(dir).keyFor(location)}.txt").apply { writeText("no metadata") }
        DraftClaim(DraftStore(dir), location) { fail("Nothing was kept in the list") }.write("B")
        assertEquals(listOf("B"), texts(dir))
        val kept = dir.listFiles()!!.single { it != current }
        assertEquals("no metadata", kept.readText())
    }

    @Test fun smbBaselineStaysTheSameVersionThroughADraft() {
        val location = Location.Remote("nas", "/share/note.txt")
        val entry = Entry(location, "note.txt", EntryType.FILE, size = 3, modified = 1000, inode = 7,
            smbWriteTime = 133_000_000_000_000_001, smbChangeTime = 133_000_000_000_000_002)
        val base = Baseline(3, 1000, "abc", entry)
        val restored = Baseline.fromJson(JSONObject(base.toJson().toString()))
        assertTrue(Documents.sameVersion(restored, base))
        assertFalse(Documents.sameVersion(restored, base.copy(entry = entry.copy(smbWriteTime = 1))))
        assertFalse(Documents.sameVersion(restored, base.copy(entry = entry.copy(smbChangeTime = 1))))

        val older = base.toJson().apply { getJSONObject("entry").run { remove("smbWriteTime"); remove("smbChangeTime") } }
        assertEquals(entry.copy(smbWriteTime = null, smbChangeTime = null), Baseline.fromJson(older).entry)
    }
}
