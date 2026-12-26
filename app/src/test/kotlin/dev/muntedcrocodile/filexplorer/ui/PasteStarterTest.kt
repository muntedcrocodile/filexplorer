// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.runtime.snapshots.Snapshot
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.ops.Noted
import dev.muntedcrocodile.filexplorer.ops.NotedItems
import dev.muntedcrocodile.filexplorer.ops.PasteCheck
import dev.muntedcrocodile.filexplorer.ops.Pasted
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PasteStarterTest {
    private val root = TestEnv.init()
    private val dest = Location.Local("/to")
    private val item = Entry(Location.Local("/from/x"), "x", EntryType.FILE)
    private val started = mutableListOf<Location>()
    private val shown = mutableListOf<DialogRequest>()
    private val said = mutableListOf<String>()

    @After fun stop() {
        NotedItems.drop()
        AppState.dialog = null
        root.toFile().deleteRecursively()
    }

    private suspend fun note(cut: Boolean = false) = NotedItems.note(cut, listOf(item), Location.Local("/from"), "a")

    private fun found(note: Noted, changed: Boolean = false) = PasteCheck(note, if (changed) emptyList() else listOf(item),
        if (changed) listOf(item) else emptyList(), emptyList(), emptyList(), listOf(item), emptyMap())

    private fun CoroutineScope.starter(check: suspend (Noted) -> PasteCheck = { found(it) }, failure: Exception? = null) =
        PasteStarter(this, check, { _, to -> failure?.let { throw it }; started += to; Pasted("job", emptyList()) }, { request, stillTrue -> if (stillTrue()) shown += request }, { said += it })

    /** Returns when everything that was started has ended. */
    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(20_000) { coroutineScope(block) } }

    @Test fun aDoubleTapStartsOneJob() {
        test {
            val note = note()
            val answer = CompletableDeferred<Unit>()
            val starter = starter({ answer.await(); found(it) })
            starter.tap(note, dest)
            starter.tap(note, dest)
            answer.complete(Unit)
            while (started.isEmpty()) kotlinx.coroutines.yield()
            // The job has started, and the finger is still on its way down.
            starter.tap(note, dest)
        }
        assertEquals(listOf<Location>(dest), started)
        assertEquals(listOf("Copy started (see Jobs)"), said)
    }

    @Test fun pasteCanBeUsedAgainAfterwards() {
        lateinit var starter: PasteStarter
        test { starter = starter(); starter.tap(note(), dest) }
        assertNull(starter.busy)
        assertEquals(1, started.size)
    }

    @Test fun itAsksOnceAboutChangedItems() {
        test { starter({ found(it, changed = true) }).tap(note(), dest) }
        assertEquals(emptyList<Location>(), started)
        val question = shown.single() as DialogRequest.PasteQuestion
        assertEquals(dest, question.dest)
        test { starter().confirm(question.check, question.dest) }
        assertEquals(listOf<Location>(dest), started)
        assertEquals(1, shown.size)
    }

    @Test fun aFailureBeforeTheJobIsShownAndTheItemsStay() {
        test { starter(failure = IOException("Storage is full")).tap(note(cut = true), dest) }
        assertEquals(listOf<DialogRequest>(DialogRequest.Message("Nothing was pasted", "Storage is full")), shown)
        assertNotNull(NotedItems.noted.value)
        assertEquals(emptyList<String>(), said)
    }

    @Test fun cancellingTheItemsEndsAWaitForASilentServer() {
        test {
            val starter = starter({ kotlinx.coroutines.awaitCancellation() })
            starter.tap(note(), dest)
            kotlinx.coroutines.yield()
            NotedItems.drop()
        }
        assertEquals(emptyList<Location>(), started)
        assertEquals(emptyList<DialogRequest>(), shown)
    }

    @Test fun aQuestionThatWaitedForAnotherDialogIsDroppedWithTheItems() {
        for (cancelled in listOf(true, false)) test {
            AppState.dialog = DialogRequest.Message("Rename", "half typed")
            val found = found(note(), changed = true)
            val starter = PasteStarter(this, { found }, { _, _ -> error("Not confirmed") }, say = { said += it })
            starter.tap(found.noted, dest)
            repeat(20) { kotlinx.coroutines.yield() }
            assertEquals(DialogRequest.Message("Rename", "half typed"), AppState.dialog)
            if (cancelled) NotedItems.drop()
            AppState.dialog = null
            Snapshot.sendApplyNotifications()
            val pasting = launch { while (starter.busy != null) kotlinx.coroutines.delay(20) }
            pasting.join()
            assertEquals(if (cancelled) null else DialogRequest.PasteQuestion(found, dest), AppState.dialog)
            AppState.dialog = null
        }
    }

    @Test fun confirmingItemsThatNoLongerWaitSaysSo() {
        test {
            val found = found(note(), changed = true)
            NotedItems.drop()
            PasteStarter(this, show = { request, stillTrue -> if (stillTrue()) shown += request }, say = { said += it }).confirm(found, dest)
        }
        assertEquals(listOf<DialogRequest>(DialogRequest.Message("Nothing was pasted", "These items are no longer waiting to be pasted.")), shown)
        assertEquals(emptyList<String>(), said)
    }

    @Test fun theListActsOnlyOnTheNoteItShows() = test {
        val shown = note(cut = true)
        val newer = note()
        val options = shown.options.copy(verify = !shown.options.verify)
        NotedItems.setOptions(shown.id, options)
        NotedItems.drop(shown.id)
        assertEquals(newer, NotedItems.noted.value)
        NotedItems.setOptions(newer.id, options)
        assertEquals(options, NotedItems.noted.value?.options)
        NotedItems.drop(newer.id)
        assertNull(NotedItems.noted.value)
    }

    @Test fun closingTheAppForgetsTheItems() = test {
        AppState.dialog = DialogRequest.PasteQuestion(found(note(cut = true), changed = true), dest)
        Integration.close()
        assertNull(NotedItems.noted.value)
        assertNull(AppState.dialog)
    }
}
