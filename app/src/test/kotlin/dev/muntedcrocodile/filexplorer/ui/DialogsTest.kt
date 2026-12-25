// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.unit.dp
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ConflictQuestion
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.RemoteNotes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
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

    @Test fun notesOfTheActionJoinItsResult() {
        rename { RemoteNotes.tell("A test file may remain: x"); null }
        assertEquals(listOf("Renamed. A test file may remain: x"), reports)
        shown = true
        reports.clear()
        rename { RemoteNotes.tell("A test file may remain: x"); throw FsException(FsError.EXISTS, "Already exists.") }
        assertEquals("Already exists. A test file may remain: x", action.error)
        assertTrue(reports.isEmpty())

        val gate = CompletableDeferred<Unit>()
        rename { gate.await(); RemoteNotes.tell("A test file may remain: x"); throw FsException(FsError.IO, "Lost.") }
        shown = false
        gate.complete(Unit)
        assertEquals(listOf("Could not rename \"a\": Lost. A test file may remain: x"), reports)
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

    @After fun showEveryQuestionAgain() = answerConflict(jobs = emptyList())

    @Test fun deferringOneQuestionShowsTheNextAndNeverAnswersIt() {
        val (a, b) = listOf(waiting("a"), waiting("b"))
        val jobs = listOf(a, b)
        assertSame(a.question, conflictToShow(jobs))
        decideLater(a.question!!, jobs)
        assertSame(b.question, conflictToShow(jobs))
        decideLater(b.question!!, jobs)
        assertNull(conflictToShow(jobs))
        // Progress updates copy the snapshot. The question stays put off, and its job's next one shows.
        assertNull(conflictToShow(listOf(a.copy(itemsDone = 3), b)))
        val next = waiting("a")
        assertSame(next.question, conflictToShow(listOf(next, b)))
        assertFalse(a.question!!.answer.isCompleted || b.question!!.answer.isCompleted)
    }

    @Test fun questionsPutOffCanBeReopenedAllAtOnceOrByJob() {
        val (a, b) = listOf(waiting("a"), waiting("b"))
        val jobs = listOf(a, b)
        for (job in jobs) decideLater(job.question!!, jobs)
        answerConflict("b", jobs)
        assertSame(b.question, conflictToShow(jobs))
        decideLater(b.question!!, jobs)
        answerConflict("finished", jobs)
        assertNull(conflictToShow(jobs))
        answerConflict(jobs = jobs)
        assertSame(a.question, conflictToShow(jobs))
        decideLater(a.question!!, jobs)
        assertSame(b.question, conflictToShow(jobs))
    }

    @Test fun onlyTwoRealDirectoriesMerge() {
        fun merges(existing: EntryType, incoming: EntryType?) = mergesFolders(waiting("x", existing, incoming).question!!)
        assertTrue(merges(EntryType.DIRECTORY, EntryType.DIRECTORY))
        assertFalse(merges(EntryType.DIRECTORY, EntryType.FILE))
        assertFalse(merges(EntryType.FILE, EntryType.DIRECTORY))
        assertFalse(merges(EntryType.SYMLINK, EntryType.DIRECTORY))
        assertFalse(merges(EntryType.DIRECTORY, null))
    }

    private val here = Location.Local("/here")
    private val other = Location.Local("/other")

    @Test fun transferWithoutAnotherPlaceAsksForOneInsteadOfFailing() {
        assertEquals(here, defaultDestination(emptyList(), here) { true })
        assertEquals(DestinationCheck.Choose, destinationCheck(here, here, false, null))
        // A source whose connection changed is still not a chosen destination.
        assertEquals(DestinationCheck.Choose, destinationCheck(here, here, true, null))
    }

    @Test fun transferNeverStartsOnAnUnavailableDestination() {
        val gone = Location.Remote("gone", "/")
        val candidates = listOf("Tab" to gone, "Bookmark b" to other)
        assertEquals(other, defaultDestination(candidates, here) { it != gone })
        assertEquals(here, defaultDestination(candidates, here) { false })
    }

    @Test fun destinationSaysWhyItCannotBeUsedYet() {
        assertEquals(DestinationCheck.Checking, destinationCheck(other, here, false, null))
        assertEquals(DestinationCheck.Unavailable, destinationCheck(other, here, true, null))
        val failed = DestinationCheck.Failed("Permission denied")
        assertEquals(failed, destinationCheck(other, here, false, failed))
        assertEquals(DestinationCheck.Ready(true), destinationCheck(other, here, false, DestinationCheck.Ready(true)))
    }

    @Test fun deleteWarnsAboutUnlistedItemsOnlyWhereTheyCanBeDeleted() {
        fun warns(at: Location, type: EntryType = EntryType.DIRECTORY, protocol: Protocol? = null) =
            deleteMayExceedList(listOf(Entry(at, "x", type))) { protocol }
        val remote = Location.Remote("id", "/x")
        assertTrue(warns(Location.Document("content://p/tree/t", "x")))
        assertTrue(warns(remote, protocol = Protocol.WEBDAV))
        assertTrue(warns(remote, protocol = null))
        assertFalse(warns(remote, protocol = Protocol.SFTP))
        assertFalse(warns(remote, protocol = Protocol.SMB))
        assertFalse(warns(here))
        assertFalse(warns(Location.Document("content://p/tree/t", "x"), EntryType.FILE))
    }

    @Test fun pickerListsFoldersAndMarksAnIncompleteListing() {
        fun entry(name: String, type: EntryType) = Entry(Location.Local("/$name"), name, type)
        val entries = listOf(entry("b", EntryType.DIRECTORY), entry("f", EntryType.FILE), entry("A", EntryType.DIRECTORY))
        assertEquals(listOf("A", "b"), pickerState(Listing(entries, note = "Not a problem")).folders.map { it.name })
        assertNull(pickerState(Listing(entries, note = "Not a problem")).note)
        assertEquals("2 unread", pickerState(Listing(entries, complete = false, note = "2 unread")).note)
        assertNotNull(pickerState(Listing(emptyList(), complete = false)).note)
    }

    private fun files(n: Int) = (1..n).map { Entry(Location.Local("/f$it"), "f$it", EntryType.FILE) }

    @Test fun changingSeveralItemsTriesEachAndNamesTheOnesThatFailed() {
        val changed = mutableListOf<String>()
        val text = changeEach(files(4), "Permissions") {
            if (it.name == "f2") throw FsException(FsError.ACCESS_DENIED, "Permission denied")
            changed += it.name
        }
        assertEquals(listOf("f1", "f3", "f4"), changed)
        assertEquals("Permissions changed for 3 of 4 items.\nf2: Permission denied", text)
        assertNull(changeEach(files(4), "Permissions") {})
        val all = changeEach(files(5), "Ownership") { throw FsException(FsError.ACCESS_DENIED, "no") }!!
        assertTrue(all, all.startsWith("Ownership changed for 0 of 5 items.") && all.endsWith("2 more could not be changed."))
    }

    @Test fun aLostConnectionOrSignInIsNotRepeatedForEveryItem() {
        for (error in listOf(FsError.AUTH, FsError.DISCONNECTED, FsError.CANCELLED)) {
            var tried = 0
            val text = changeEach(files(5), "Permissions") { if (++tried == 2) throw FsException(error, "gone") }
            assertEquals(2, tried)
            assertEquals("Permissions changed for 1 of 5 items.\nf2: gone\nNot tried: 3.", text)
        }
    }

    @Test fun onlyWhatIsShownCanBeApplied() {
        assertEquals(0x1a4, octalMode("0644"))
        assertEquals(0xfff, octalMode("7777"))
        for (bad in listOf("", "8", "10000", "-1", "rw")) assertNull(bad, octalMode(bad))
        assertTrue(validId("") && validId("0") && validId("10166"))
        assertFalse(validId("99999999999"))
    }

    @Test fun detailsOffersOnlyWhatCanWork() {
        val dir = detailActions(Entry(here, "here", EntryType.DIRECTORY), archive = false)
        for (absent in listOf(DetailAction.OPEN, DetailAction.SHARE, DetailAction.SHA256, DetailAction.SHA512, DetailAction.EXTRACT, DetailAction.HARD_LINK))
            assertFalse(absent.name, absent in dir)
        assertTrue(DetailAction.NEW_TAB in dir && DetailAction.DELETE in dir)
        val zip = detailActions(Entry(here, "a.zip", EntryType.FILE), archive = true)
        assertTrue(DetailAction.OPEN in zip && DetailAction.EXTRACT in zip && DetailAction.SHARE in zip)
        assertFalse(DetailAction.NEW_TAB in zip)
        assertEquals(DetailAction.entries.size, DetailAction.entries.map { it.label }.toSet().size)
    }

    @Test fun providerFlagsReadAsWords() {
        val doc = Entry(Location.Document("content://p/tree/t", "x"), "x", EntryType.FILE, synthetic = setOf("movable", "writable", "deletable"))
        assertEquals("Provider allows" to "write, delete, move", entryNotes(doc))
        val member = Entry(Location.Archive(here, "m"), "m", EntryType.FILE, synthetic = setOf("hardlink", "encrypted"))
        assertEquals("Archive notes" to "encrypted, hard link", entryNotes(member))
        assertNull(entryNotes(member.copy(synthetic = emptySet())))
    }

    @Test fun detailsThatCouldNotBeReadAgainSaySo() {
        assertEquals("\"a\" no longer exists. These are the last known values.", staleDetails("a", FsException(FsError.NOT_FOUND, "Not found: /a")))
        assertEquals("Could not refresh these details. Server gone. These are the last known values.",
            staleDetails("a", FsException(FsError.DISCONNECTED, "Server gone.")))
    }

    private val anything = object : SaverScope { override fun canBeSaved(value: Any) = true }

    private fun <T : Any> saved(opening: String, value: T): Any =
        with(inputSaver<T>(opening)) { anything.save(mutableStateOf(value)) }!!

    @Test fun inputComesBackOnlyToTheDialogItWasTypedIn() {
        assertEquals("0777", inputSaver<String>("a").restore(saved("a", "0777"))?.value)
        assertEquals(false, inputSaver<Boolean>("a").restore(saved("a", false))?.value)
        assertNull(inputSaver<String>("b").restore(saved("a", "0777")))
        // Saved by a version that did not name the dialog.
        assertNull(inputSaver<String>("a").restore(mutableStateOf("0777")))
        assertNull(inputSaver<String>("a").restore("0777"))
    }

    @Test fun eachOpeningIsItsOwnEvenForTheSameItem() {
        fun chmod(name: String) = DialogRequest.Chmod(listOf(Entry(Location.Local("/$name"), name, EntryType.FILE)), "tab")
        val a = chmod("a")
        val id = openingId(a)
        assertEquals("recreating the activity keeps the input", id, openingId(a))
        assertNotEquals(id, openingId(chmod("b")))
        assertNotEquals(id, openingId(chmod("a")))
    }

    @Test fun aRestoredDialogContinuesTheOneThatWasOpen() {
        try {
            val open = DialogRequest.Create(here, "tab")
            val id = openingId(open)
            val route = saveRoute(Page.EXPLORE, null, open)
            openingId(DialogRequest.Bookmark(other)) // Nothing of the old process is left.
            restoreRoute(route)
            assertEquals(open, AppState.dialog)
            assertEquals(id, openingId(AppState.dialog!!))
        } finally {
            AppState.dialog = null
        }
    }

    @Test fun aDialogSaysOneThingAtATime() {
        assertNull(actionStatus(action))
        assertEquals("bad name", actionStatus(action, "bad name")?.text)
        rename { throw FsException(FsError.EXISTS, "Already exists") }
        assertEquals("Already exists", actionStatus(action)?.text)
        assertEquals("bad name", actionStatus(action, "bad name")?.text)
        val gate = CompletableDeferred<Unit>()
        rename { gate.await(); null }
        assertTrue(actionStatus(action)!!.text.startsWith("Working…"))
        gate.complete(Unit)
        assertNull(actionStatus(action))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aDialogWithARunningOrFailedActionIsNotRestored() {
        val open = DialogRequest.Create(here, "tab")
        fun restored(): DialogRequest? {
            val route = saveRoute(Page.EXPLORE, null, open)
            AppState.dialog = null
            restoreRoute(route)
            return AppState.dialog.also { AppState.dialog = open }
        }
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            AppState.dialog = open
            val creating = actionOf(open)
            val gate = CompletableDeferred<Unit>()
            creating.run("Created", "Could not create \"a\"", {}) { gate.await(); throw FsException(FsError.EXISTS, "Already exists") }
            assertTrue(creating.running)
            assertNull(restored())
            gate.complete(Unit)
            assertNotNull(creating.error)
            assertNull(restored())
            creating.edited()
            assertEquals(open, restored())
        } finally {
            AppState.dialog = null
            Dispatchers.resetMain()
        }
    }

    @Test fun aLowWindowWithLargeTextMovesTheTitleIntoTheBody() {
        assertTrue("Landscape at the largest font size", tooLowForTitle(360.dp, 2f))
        assertTrue(tooLowForTitle(412.dp, 1.5f))
        assertFalse("Landscape at the normal font size", tooLowForTitle(360.dp, 1f))
        assertFalse("Portrait at the largest font size", tooLowForTitle(640.dp, 2f))
    }
}
