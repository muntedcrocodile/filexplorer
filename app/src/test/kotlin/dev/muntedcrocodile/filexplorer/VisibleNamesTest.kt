// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer

import dev.muntedcrocodile.filexplorer.editor.openChooserTitle
import dev.muntedcrocodile.filexplorer.editor.shareChooserTitle
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Failure
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.tooLargeText
import dev.muntedcrocodile.filexplorer.fs.validateName
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.jobs.ConflictQuestion
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import dev.muntedcrocodile.filexplorer.jobs.jobNotices
import dev.muntedcrocodile.filexplorer.search.SearchEvent
import dev.muntedcrocodile.filexplorer.search.SearchQuery
import dev.muntedcrocodile.filexplorer.ops.Noted
import dev.muntedcrocodile.filexplorer.workspace.TransferDefaults
import dev.muntedcrocodile.filexplorer.ui.Overlay
import dev.muntedcrocodile.filexplorer.ui.SearchSession
import dev.muntedcrocodile.filexplorer.ui.accountText
import dev.muntedcrocodile.filexplorer.ui.changeEach
import dev.muntedcrocodile.filexplorer.ui.endedShellsMessage
import dev.muntedcrocodile.filexplorer.ui.folderPaneTitle
import dev.muntedcrocodile.filexplorer.ui.grid.metaLine
import dev.muntedcrocodile.filexplorer.ui.grid.tileDescription
import dev.muntedcrocodile.filexplorer.ui.metaText
import dev.muntedcrocodile.filexplorer.ui.overlayPaneTitle
import dev.muntedcrocodile.filexplorer.ui.resultText
import dev.muntedcrocodile.filexplorer.ui.shellStayedMessage
import dev.muntedcrocodile.filexplorer.ui.staleDetails
import dev.muntedcrocodile.filexplorer.ui.tabDescription
import dev.muntedcrocodile.filexplorer.ui.waitingText
import dev.muntedcrocodile.filexplorer.workspace.Field
import dev.muntedcrocodile.filexplorer.workspace.ViewSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Characters that change text direction must not make a name look like another one. */
class VisibleNamesTest {
    /** Drawn as photoexe.jpg where the direction character is obeyed. */
    private val raw = "photo\u202Egpj.exe"
    private val shown = "photo\\u202egpj.exe"

    @Test fun everyDirectionCharacterIsEscaped() {
        val codes = listOf(0x061C, 0x200E, 0x200F) + (0x202A..0x202E) + (0x2066..0x2069)
        for (code in codes) {
            val escape = "\\u" + code.toString(16).padStart(4, '0')
            assertEquals(escape, "a${escape}b", visibleName("a${code.toChar()}b"))
        }
        assertEquals(shown, visibleName(raw))
        assertEquals("a second time changes nothing", shown, visibleName(shown))
    }

    @Test fun lettersMarksAndJoinersStay() {
        val names = listOf(
            "\u062A\u0642\u0631\u064A\u0631.pdf", // Arabic
            "\u05D3\u05D5\u05D7.txt", // Hebrew
            "\u05E9\u05B8\u05C1\u05DC\u05D5\u05B9\u05DD.txt", // Hebrew with vowel points
            "\u0645\u06CC\u200C\u062E\u0648\u0627\u0647\u0645.txt", // Persian with a non-joiner
            "\uD83D\uDC69\u200D\uD83D\uDCBB.png", // Emoji with a joiner
            "cafe\u0301.txt", // Combining accent
        )
        for (name in names) assertSame(name, visibleName(name))
    }

    @Test fun onlyTheShownPathChanges() {
        val local = Location.Local("/data/$raw")
        val member = Location.Archive(local, "in\u2067ner/$raw")
        val remote = Location.Remote("c", "/srv/$raw", "sftp://me@host")
        assertEquals("/data/$shown", visibleName(local.display))
        assertEquals("/data/$shown!/in\\u2067ner/$shown", visibleName(member.display))
        assertEquals("sftp://me@host/srv/$shown", visibleName(remote.display))
        assertEquals("/data/$raw", local.display)
        assertEquals("/data/$raw!/in\u2067ner/$raw", member.display)
        for (location in listOf(local, member, remote)) assertEquals(raw, location.name)
    }

    @Test fun errorTextsShowTheName() {
        for (failure in Failure.entries) for (host in listOf(null, "host")) {
            val text = failure.text(raw, host)
            assertEquals(failure.name, failure.text(shown, host), text)
        }
        assertEquals("\"$shown\" is too large to open here (limit 1 MiB).", tooLargeText(raw, "1 MiB"))
        assertEquals("\"$shown\" no longer exists. These are the last known values.", staleDetails(raw, FsException(FsError.NOT_FOUND, "gone")))
        val invalid = assertThrows(FsException::class.java) { validateName("$raw/") }.userMessage
        assertEquals(invalid, visibleName(invalid))
        val items = listOf(raw, "b").map { Entry(Location.Local("/$it"), it, EntryType.FILE) }
        assertEquals("Permissions changed for 1 of 2 items.\n$shown: no",
            changeEach(items, "Permissions") { if (it.name == raw) throw FsException(FsError.ACCESS_DENIED, "no") })
    }

    @Test fun panesTabsAndShellsShowTheName() {
        val at = Location.Local("/data/$raw")
        assertEquals("Folder $shown", folderPaneTitle(at))
        assertEquals("File $shown", overlayPaneTitle(Overlay.Editor(at)))
        assertEquals("1. $shown, /data/$shown", tabDescription(1, at.name, at.display, unavailable = false, shells = emptyList()))
        assertEquals("1. $shown, /data/$shown, Shell here",
            tabDescription(1, at.name, at.display, unavailable = false, shells = listOf("Shell in ${at.display}")))
        assertEquals("1. b, /b, Shell in /data/$shown", tabDescription(1, "b", "/b", unavailable = false, shells = listOf("Shell in ${at.display}")))
        assertEquals("The shell did not change to \"/data/$shown\".", shellStayedMessage(at.path))
        assertEquals("The shell in \"$shown\" was ended because its connection changed.", endedShellsMessage(listOf(raw)))
    }

    @Test fun gridAndWaitingItemsShowTheName() {
        val link = Entry(Location.Local("/$raw"), raw, EntryType.SYMLINK, linkTarget = "/to/$raw")
        assertEquals("$shown, link", tileDescription(link, selected = false))
        assertEquals("\u2192 /to/$shown", metaLine(link, ViewSettings()))
        assertEquals("$shown, link, cut", tileDescription(link, selected = false, cut = true))
        val noted = Noted("n", cut = true, listOf(link), Location.Local("/data/$raw"), "a", TransferDefaults())
        assertEquals("Cut $shown from $shown", waitingText(noted))
    }

    /** They share a line with the link target, which an unescaped one would reverse. */
    @Test fun ownerAndGroupAreEscaped() {
        val link = Entry(Location.Local("/a"), "a", EntryType.SYMLINK, owner = "me\u202E", group = "us\u2067", linkTarget = "/to/$raw")
        val fields = setOf(Field.OWNER, Field.GROUP, Field.TARGET)
        assertEquals("me\\u202e  us\\u2067  \u2192\u00A0/to/$shown\u00A0(broken)", metaText(link, ViewSettings(fields = fields)))
        assertEquals("1  2", metaText(link.copy(owner = null, group = null, uid = 1, gid = 2, linkTarget = null), ViewSettings(fields = fields)))
        assertEquals("me\\u202e (1)", accountText("me\u202E", 1))
        assertEquals("me\\u202e", accountText("me\u202E", null))
        assertEquals("unresolved (1)", accountText(null, 1))
        assertEquals("not reported", accountText(null, null))
    }

    @Test fun choosersShowTheName() {
        assertEquals("Open $shown with", openChooserTitle(raw))
        assertEquals("Share $shown", shareChooserTitle(listOf(raw)))
        assertEquals("Share 2 files", shareChooserTitle(listOf(raw, "b")))
    }

    // Journals keep the names as they are, so titles, results and errors reach the screen unescaped.

    @Test fun jobNotificationsShowTheName() {
        fun job(status: JobStatus, current: String? = null, error: String? = null, question: ConflictQuestion? = null) =
            JobSnapshot("a", "ops.transfer", "Copy \"$raw\"", status, current = current, error = error, question = question)
        assertEquals("Running \u00B7 Copy \"$shown\"", jobNotices(listOf(job(JobStatus.RUNNING))).progress?.text)
        val question = ConflictQuestion(Entry(Location.Local("/to/$raw"), raw, EntryType.FILE), raw, null, CompletableDeferred())
        assertEquals("\"$shown\" already exists \u00B7 Copy \"$shown\"",
            jobNotices(listOf(job(JobStatus.WAITING, question = question))).waiting?.text)
        assertEquals("Check $shown \u00B7 Copy \"$shown\"",
            jobNotices(listOf(job(JobStatus.FAILED, error = "Check $raw")), setOf("a")).stopped?.text)
        assertEquals("Copying $shown \u00B7 Copy \"$shown\"",
            jobNotices(listOf(job(JobStatus.PAUSED, current = "Copying $raw")), setOf("a")).stopped?.text)
    }

    @Test fun jobResultsShowTheName() {
        fun text(name: String, message: String? = null) = resultText(ItemResult(name, ItemOutcome.FAILED, message))
        assertEquals(text("dir/$shown"), text("dir/$raw"))
        assertEquals(text("a\\nb", "Check $shown"), text("a\nb", "Check $raw"))
        assertTrue("a message keeps its lines", text("a", "one\ntwo").endsWith("  a\n    one\ntwo"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun searchProgressShowsTheName() = runBlocking {
        Dispatchers.setMain(coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher)
        val session = SearchSession { flow { emit(SearchEvent.Progress(3, "/data/$raw", 0)); awaitCancellation() } }
        try {
            session.start(SearchQuery(Location.Local("/"), "x"), ViewSettings())
            withTimeout(5000) { while (session.status == "Searching\u2026") delay(1) }
            assertEquals("Searching\u2026 3 checked \u00B7 /data/$shown", session.status)
        } finally {
            session.close()
            Dispatchers.resetMain()
        }
    }
}
