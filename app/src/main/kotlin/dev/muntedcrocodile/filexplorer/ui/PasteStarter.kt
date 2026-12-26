// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.ops.Noted
import dev.muntedcrocodile.filexplorer.ops.NotedItems
import dev.muntedcrocodile.filexplorer.ops.PasteCheck
import dev.muntedcrocodile.filexplorer.ops.Pasted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Copy or Cut. The selection goes once the items are noted, or a tap on a folder would select it instead of opening it. */
internal fun noteItems(cut: Boolean, items: List<Entry>, folder: Location, tabId: String) {
    if (items.isEmpty()) return
    val selected = AppState.selected(tabId)
    actionScope.launch {
        try {
            fileIo { NotedItems.note(cut, items, folder, tabId) }
            if (AppState.selected(tabId) == selected) AppState.clearSelection(tabId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            showWhenFree(DialogRequest.Message(if (cut) "Nothing was cut" else "Nothing was copied", failureText(e)))
        }
    }
}

/**
 * Never takes the place of a dialog in which something may have been typed. [stillTrue] is asked when
 * the place is free, which can be much later.
 */
internal suspend fun showWhenFree(request: DialogRequest, stillTrue: () -> Boolean = { true }) {
    while (AppState.dialog != null) snapshotFlow { AppState.dialog }.first { it == null }
    if (stillTrue()) AppState.dialog = request
}

/** From a tap on Paste to the job. It outlives the screen. Main thread. */
internal class PasteStarter(
    private val scope: CoroutineScope = actionScope,
    private val check: suspend (Noted) -> PasteCheck = { fileIo { NotedItems.check(it) } },
    private val start: suspend (PasteCheck, Location) -> Pasted = NotedItems::paste,
    private val show: suspend (DialogRequest, stillTrue: () -> Boolean) -> Unit = ::showWhenFree,
    private val say: (String) -> Unit = AppState::show,
) {
    /** The note that is being pasted. Paste is grey for it. */
    var busy by mutableStateOf<String?>(null)
        private set
    private var run: Any? = null

    /** Checks the items, asks if some are not as they were noted, and starts the job. */
    fun tap(note: Noted, dest: Location) {
        if (busy != note.id) launch(note) {
            val found = checked(note) ?: return@launch
            when {
                !found.asks -> paste(found, dest)
                else -> show(DialogRequest.PasteQuestion(found, dest)) { isWaiting(note) }
            }
        }
    }

    /** The answer to the question, which [PromptGuard] lets through once. */
    fun confirm(check: PasteCheck, dest: Location) = launch(check.noted, answered = true) { paste(check, dest) }

    private suspend fun paste(check: PasteCheck, dest: Location) = say(pastedText(start(check, dest), check.noted.cut))

    private fun isWaiting(note: Noted) = NotedItems.noted.value?.id == note.id

    /** Null if the items stopped waiting meanwhile: a silent server must not hold up the next Copy. */
    private suspend fun checked(note: Noted): PasteCheck? = coroutineScope {
        val reading = async { check(note) }
        val dropped = launch {
            NotedItems.noted.first { it?.id != note.id }
            reading.cancel()
        }
        try {
            reading.await()
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        } finally {
            dropped.cancel()
        }
    }

    private fun launch(note: Noted, answered: Boolean = false, work: suspend () -> Unit) {
        val mine = Any()
        run = mine
        busy = note.id
        scope.launch {
            try {
                work()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Whoever cancelled the waiting items knows that nothing was pasted, unless they then said Paste.
                if (answered || isWaiting(note)) show(DialogRequest.Message("Nothing was pasted", failureText(e))) { true }
            }
            // The second half of a double tap must not paste copied items twice.
            delay(PromptGuard.READ_MILLIS)
            if (run === mine) busy = null
        }
    }
}

internal val pasteStarter = PasteStarter()
