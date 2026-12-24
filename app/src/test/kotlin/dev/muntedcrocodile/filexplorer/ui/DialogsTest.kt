// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Test

class DialogsTest {
    private var shown = true
    private var closed = 0
    private val reports = mutableListOf<String>()
    private val action = DialogAction({ shown }, { reports.add(it) }, CoroutineScope(Dispatchers.Unconfined))

    private fun rename(work: suspend () -> String?) =
        action.run("Renamed", "Could not rename \"a\"", { closed++; shown = false }, work)

    @Test fun failedActionKeepsTheDialogOpenWithItsReason() {
        rename { throw FsException(FsError.EXISTS, "Already exists") }
        assertEquals("Already exists", action.error)
        assertFalse(action.running)
        assertEquals(0, closed)
        assertTrue(reports.isEmpty())
        action.edited()
        assertNull(action.error)
        rename { null }
        assertEquals(1, closed)
        assertEquals(listOf("Renamed"), reports)
    }

    @Test fun secondTapDoesNotRunTheActionAgain() {
        val gate = CompletableDeferred<Unit>()
        var runs = 0
        repeat(2) { rename { runs++; gate.await(); null } }
        assertTrue(action.running)
        assertEquals(0, closed)
        gate.complete(Unit)
        assertEquals(1, runs)
        assertEquals(1, closed)
        assertFalse(action.running)
    }

    @Test fun resultAfterTheDialogHasGoneIsStillReported() {
        for ((result, expected) in listOf<Pair<() -> String?, String>>(
            { null } to "Renamed",
            { throw FsException(FsError.ACCESS_DENIED, "Permission denied") } to "Could not rename \"a\": Permission denied",
            { "Changed 1 of 2" } to "Changed 1 of 2",
        )) {
            shown = true
            reports.clear()
            val gate = CompletableDeferred<Unit>()
            rename { gate.await(); result() }
            shown = false
            gate.complete(Unit)
            assertEquals(listOf(expected), reports)
            assertNull(action.error)
        }
        // The dialog open by now belongs to something else and must stay.
        assertEquals(0, closed)
    }

    @Test fun namesAreCheckedAsTheyAreTyped() {
        for (name in listOf("", "a", ".hidden", "...", "résumé 1.txt")) assertNull(name, nameProblem(name))
        for (name in listOf(".", "..", "a/b", "/")) assertNotNull(name, nameProblem(name))
    }
}
