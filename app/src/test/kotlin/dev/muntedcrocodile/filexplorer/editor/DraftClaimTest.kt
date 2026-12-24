// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.Location
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DraftClaimTest {
    @get:Rule val temp = TemporaryFolder()

    private val local = object : FileSystem by JavaIoFileSystem {
        override fun capabilities(location: Location) = JavaIoFileSystem.capabilities(location).copy(publishNoReplace = true)
        override fun publishNoReplace(staged: Location, newName: String) = rename(staged, newName)
    }

    private fun DraftStore.keep(location: Location, text: String, now: Long = 1) =
        save(location, null, TextEncoding.UTF8, NewlineStyle.LF, text, now)

    /** Every draft a restarted app can list and restore. */
    private fun texts(dir: File) = DraftStore(dir).run { list().map { recover(it.key)!!.text }.sorted() }

    @Test fun declinedDraftSurvivesTheNextDraft() {
        val dir = temp.newFolder()
        val location = Location.Local("/note")
        val declined = DraftStore(dir).keep(location, "A")
        DraftStore(dir).keep(location, "B", now = 2)
        assertEquals(listOf("A", "B"), texts(dir))
        val store = DraftStore(dir)
        val kept = store.list().single { it.generation == declined.generation }
        store.delete(kept.key)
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
}
