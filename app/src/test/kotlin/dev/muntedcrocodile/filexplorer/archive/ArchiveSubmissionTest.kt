// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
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

    @Test fun cancelWorksAgainAfterTheQueueRefusesTheJob() = runBlocking {
        val submission = Submission(this)
        var error: Throwable? = null
        submission.launch {
            try { submission.commit({ started.add(it) }) { throw IOException("full") } } catch (e: IOException) { error = e }
        }
        yield()
        assertEquals("full", error?.message)
        submission.cancel { dismissed++ }
        assertEquals(1, dismissed)
    }

    @Test fun cancelHandsOverTheStoppedWorkBeforeTheDialogGoes() = runBlocking {
        val stopped = ArrayList<Job?>()
        val submission = Submission(this) { stopped.add(it); assertEquals(0, dismissed) }
        submission.launch { awaitCancellation() }
        val work = submission.work
        yield()
        submission.cancel { dismissed++ }
        assertEquals(listOf(work), stopped)
        assertTrue(work!!.isCancelled)
        assertEquals(1, dismissed)
    }

    @Test fun aRefusedJobLeavesNoPassword() = runBlocking {
        val submission = Submission(this)
        val ref = ArchivePasswords.remember("secret".toCharArray())
        submission.launch {
            try { submission.commit({ started.add(it) }, ref) { throw IOException("full") } } catch (_: IOException) {}
        }
        yield()
        assertNull(ArchivePasswords.byRef(ref))
    }

    @Test fun cancelBeforeTheQueueHasTheJobLeavesNoPassword() = runBlocking {
        val submission = Submission(this)
        val checked = CompletableDeferred<Unit>()
        var ref = ""
        submission.launch {
            withContext(NonCancellable) { checked.await() }
            ref = ArchivePasswords.remember("secret".toCharArray())
            submission.commit({ started.add(it) }, ref) { "id" }
        }
        yield()
        submission.cancel { dismissed++ }
        checked.complete(Unit)
        submission.work!!.join()
        assertTrue(started.isEmpty())
        assertTrue(ref.isNotEmpty())
        assertNull(ArchivePasswords.byRef(ref))
    }

    @Test fun aStartedJobKeepsItsPasswordWhenTheDialogGoesAway() = runBlocking {
        val dialog = CoroutineScope(coroutineContext + Job())
        val submission = Submission(dialog)
        val saved = CompletableDeferred<String>()
        val ref = ArchivePasswords.remember("secret".toCharArray())
        submission.launch { submission.commit({ started.add(it) }, ref) { saved.await() } }
        yield()
        dialog.cancel()
        saved.complete("id")
        submission.work!!.join()
        assertEquals(listOf("id"), started)
        assertEquals("secret", ArchivePasswords.byRef(ref)?.concatToString())
        ArchivePasswords.forgetRef(ref)
    }
}
