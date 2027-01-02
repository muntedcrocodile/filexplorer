// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

/** Cancel in the archive dialogs, against a queue that keeps a job its submitter abandoned. */
class ArchiveSubmissionTest {
    private var dismissed = 0
    private val started = ArrayList<String>()

    @Test fun cancelBeforeTheQueueHasTheJobSubmitsNothing() = runBlocking {
        val submission = Submission(this)
        val checked = CompletableDeferred<Unit>()
        var submitted = false
        submission.launch {
            checked.await()
            submission.commit({ started.add(it) }) { submitted = true; "id" }
        }
        yield()
        // The check finishes in the same frame as the tap, before the dialog leaves the screen.
        checked.complete(Unit)
        submission.cancel { dismissed++ }
        yield()
        assertEquals(1, dismissed)
        assertFalse(submitted)
        assertTrue(started.isEmpty())
    }

    @Test fun cancelWhileTheJobIsSavedKeepsTheDialogUntilItStarts() = runBlocking {
        val submission = Submission(this)
        val saved = CompletableDeferred<String>()
        submission.launch { submission.commit({ started.add(it) }) { saved.await() } }
        yield()
        submission.cancel { dismissed++ }
        assertEquals(0, dismissed)
        assertTrue(submission.committing)
        saved.complete("id")
        yield()
        assertEquals(listOf("id"), started)
    }

    @Test fun aDialogThatGoesAwayStillReportsTheStartedJob() = runBlocking {
        val dialog = CoroutineScope(coroutineContext + Job())
        val submission = Submission(dialog)
        val saved = CompletableDeferred<String>()
        submission.launch { submission.commit({ started.add(it) }) { saved.await() } }
        yield()
        dialog.cancel()
        yield()
        saved.complete("id")
        yield()
        assertEquals(listOf("id"), started)
    }

    @Test fun aRefusedJobIsToldAndCanBeConfirmedOrCancelled() = runBlocking {
        val submission = Submission(this)
        submission.launch { submission.commit({ started.add(it) }) { throw IOException("full") } }
        assertTrue(submission.busy)
        yield()
        assertEquals("full", submission.error)
        assertFalse("the user can confirm again", submission.busy)
        submission.launch { yield() }
        assertNull("the old problem is gone", submission.error)
        submission.cancel { dismissed++ }
        yield()
        assertEquals(1, dismissed)
        assertNull("a cancelled one is no problem to tell", submission.error)
    }

    /** Such as a copy from a server whose sign-in is no longer valid. Both dialogs that copy an archive take their progress and their button from [Submission.busy]. */
    @Test fun workThatIsCancelledBelowAnOpenDialogCanBeConfirmedAgain() = runBlocking {
        val dialog = CoroutineScope(coroutineContext + Job())
        val submission = Submission(dialog)
        var copied = false
        submission.launch { withContext(Job()) { throw CancellationException("signed out") } }
        val first = submission.work!!
        first.join()
        assertTrue("the exception is passed on", first.isCancelled)
        assertFalse(submission.busy)
        assertNull(submission.error)
        submission.launch { copied = true; submission.stop() }
        submission.work!!.join()
        assertTrue("the dialog can try again", copied)
        dialog.cancel()
    }

    @Test fun aStartedJobCannotBeConfirmedAgain() = runBlocking {
        val submission = Submission(this)
        submission.launch { submission.commit({ started.add(it) }) { "id" } }
        yield()
        assertEquals(listOf("id"), started)
        assertTrue(submission.busy)
    }
}
