// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ConflictQuestion
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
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

    private fun waiting(id: String, existing: EntryType = EntryType.FILE, incoming: EntryType? = EntryType.FILE): JobSnapshot {
        fun entry(dir: String, type: EntryType) = Entry(Location.Local("/$dir/$id"), id, type, targetType = EntryType.DIRECTORY)
        val q = ConflictQuestion(entry("to", existing), id, incoming?.let { entry("from", it) }, CompletableDeferred())
        return JobSnapshot(id, "transfer", "Copy $id", JobStatus.WAITING, question = q)
    }

    @Test fun deferringOneQuestionShowsTheNextAndNeverAnswersIt() {
        val (a, b) = listOf(waiting("a"), waiting("b"))
        val jobs = listOf(a, b)
        assertSame(a.question, conflictToShow(jobs, emptySet()))
        assertSame(b.question, conflictToShow(jobs, setOf(a.question!!)))
        assertNull(conflictToShow(jobs, setOf(a.question!!, b.question!!)))
        // Progress updates copy the snapshot. The question stays put off, and its job's next one shows.
        assertNull(conflictToShow(listOf(a.copy(itemsDone = 3)), setOf(a.question!!)))
        val next = waiting("a")
        assertSame(next.question, conflictToShow(listOf(next), setOf(a.question!!)))
        assertFalse(a.question!!.answer.isCompleted)
    }

    @Test fun onlyTwoRealDirectoriesMerge() {
        fun merges(existing: EntryType, incoming: EntryType?) = mergesFolders(waiting("x", existing, incoming).question!!)
        assertTrue(merges(EntryType.DIRECTORY, EntryType.DIRECTORY))
        assertFalse(merges(EntryType.DIRECTORY, EntryType.FILE))
        assertFalse(merges(EntryType.FILE, EntryType.DIRECTORY))
        assertFalse(merges(EntryType.SYMLINK, EntryType.DIRECTORY))
        assertFalse(merges(EntryType.DIRECTORY, null))
    }
}
