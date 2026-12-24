// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ConflictQuestion
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConflictAnswersTest {
    private val answers = ConflictAnswers()
    private val replace = ConflictDecision(ConflictChoice.REPLACE)

    private fun question(name: String = "a.txt") = ConflictQuestion(
        Entry(Location.Local("/data/$name"), name, EntryType.FILE), name, null, CompletableDeferred(),
    )

    /** One showing of a question, moved on by the test: a frame, the wait, another frame. */
    private inner class Showing(scope: CoroutineScope, question: ConflictQuestion) {
        val steps = List(3) { CompletableDeferred<Unit>() }
        val waited = mutableListOf<Long>()
        private val frames = listOf(steps[0], steps[2]).iterator()
        val job: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            answers.show(question, { frames.next().await() }) { waited += it; steps[1].await() }
        }
    }

    private suspend fun read(scope: CoroutineScope, question: ConflictQuestion) {
        val showing = Showing(scope, question)
        showing.steps.forEach { it.complete(Unit) }
        showing.job.join()
    }

    @Test fun secondHalfOfADoubleTapDoesNotAnswerTheNextQuestion() = runBlocking {
        val first = question()
        val next = question("b.txt")
        read(this, first)
        assertTrue(answers.answer(first, replace))
        // Before the dialog has caught up with the next question.
        assertFalse(answers.answer(next, replace))
        val showing = Showing(this, next)
        // At every point before the end, however long each step takes.
        for (step in showing.steps) {
            for (choice in ConflictChoice.entries) assertFalse("$choice", answers.answer(next, ConflictDecision(choice)))
            step.complete(Unit)
            if (step !== showing.steps.last()) yield()
        }
        assertEquals(listOf(ConflictAnswers.READ_MILLIS), showing.waited)
        assertFalse(next.answer.isCompleted)
        showing.job.join()
        assertTrue(answers.answer(next, ConflictDecision(ConflictChoice.SKIP)))
        assertEquals(ConflictChoice.SKIP, next.answer.getCompleted().choice)
        assertEquals(ConflictChoice.REPLACE, first.answer.getCompleted().choice)
    }

    @Test fun aCoveredQuestionMustBeReadAgain() = runBlocking {
        val only = question()
        read(this, only)
        answers.covered()
        assertFalse(answers.answer(only, replace))
        // It can always be answered in the end.
        read(this, only)
        assertTrue(answers.answer(only, replace))
    }

    @Test fun aQuestionCoveredTooSoonStaysUnread() = runBlocking {
        val only = question()
        val showing = Showing(this, only)
        showing.steps[0].complete(Unit)
        yield()
        showing.job.cancel()
        showing.steps.forEach { it.complete(Unit) }
        showing.job.join()
        assertFalse(answers.answer(only, replace))
        read(this, only)
        assertTrue(answers.answer(only, replace))
    }

    @Test fun questionsAboutTheSameFileAreToldApart() = runBlocking {
        read(this, question())
        assertFalse(answers.answer(question(), replace))
    }

    @Test fun answeringTwiceKeepsTheFirstAnswer() = runBlocking {
        val only = question()
        read(this, only)
        assertTrue(answers.answer(only, replace))
        assertFalse(answers.answer(only, ConflictDecision(ConflictChoice.CANCEL)))
        assertEquals(ConflictChoice.REPLACE, only.answer.getCompleted().choice)
    }

    @Test fun aQuestionCanOnlyBePutOffOnceItCouldBeRead() = runBlocking {
        val only = question()
        assertFalse(answers.readable(only))
        read(this, only)
        assertTrue(answers.readable(only))
        assertFalse(only.answer.isCompleted)
        // The queue has not taken the answer yet, but there is nothing left to put off.
        assertTrue(answers.answer(only, replace))
        assertFalse(answers.readable(only))
    }
}
