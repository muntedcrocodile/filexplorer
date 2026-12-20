// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class RecoveryTest {
    @get:Rule val temp = TemporaryFolder()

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
                interrupted.save(loc, null, TextEncoding.UTF8, NewlineStyle.LF, "new")
            }
        }
        assertEquals(1, dir.listFiles()!!.size)
        file.writeBytes(ByteArray(100_000))
        val recovered = store.recover(draft.key)!!
        assertEquals("old", recovered.text)
        assertEquals(NewlineStyle.CR, recovered.draftNewline)
        assertTrue(recovered.recovered)
        file.delete()
        assertEquals("old", store.recover(draft.key)!!.text)
        store.save(loc, null, TextEncoding.UTF8, NewlineStyle.LF, "new")
        assertNull(store.text(draft))
        assertEquals("new", store.recover(draft.key)!!.text)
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
