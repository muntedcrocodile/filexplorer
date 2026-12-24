// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ConflictQuestion
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConflictAnswersTest {
    private var now = 1_000L
    private val answers = ConflictAnswers { now }
    private val replace = ConflictDecision(ConflictChoice.REPLACE)

    private fun question(name: String = "a.txt") = ConflictQuestion(
        Entry(Location.Local("/data/$name"), name, EntryType.FILE), name, null, CompletableDeferred(),
    )

    private fun show(question: ConflictQuestion, forMillis: Long) {
        answers.shown(question)
        now += forMillis
    }

    @Test fun secondHalfOfADoubleTapDoesNotAnswerTheNextQuestion() {
        val first = question()
        val next = question("b.txt")
        show(first, 2_000)
        assertTrue(answers.answer(first, replace))
        show(next, 150)
        for (choice in ConflictChoice.entries) assertFalse("$choice", answers.answer(next, ConflictDecision(choice)))
        assertFalse(next.answer.isCompleted)
        now += ConflictAnswers.READ_MILLIS
        assertTrue(answers.answer(next, ConflictDecision(ConflictChoice.SKIP)))
        assertEquals(ConflictChoice.SKIP, next.answer.getCompleted().choice)
        assertEquals(ConflictChoice.REPLACE, first.answer.getCompleted().choice)
    }

    @Test fun answerBeforeTheQuestionIsOnTheScreenIsIgnored() {
        val first = question()
        val next = question("b.txt")
        show(first, 2_000)
        // However long the screen takes to catch up.
        now += 60_000
        assertFalse(answers.answer(next, replace))
        assertFalse(next.answer.isCompleted)
    }

    @Test fun firstQuestionNeedsTimeToBeReadToo() {
        val only = question()
        show(only, ConflictAnswers.READ_MILLIS - 1)
        assertFalse(answers.answer(only, replace))
        now += 1
        assertTrue(answers.answer(only, replace))
    }

    @Test fun showingTheSameQuestionAgainDoesNotStartOver() {
        val only = question()
        show(only, 400)
        show(only, 100)
        assertTrue(answers.answer(only, replace))
    }

    @Test fun questionsAboutTheSameFileAreToldApart() {
        val first = question()
        val again = question()
        show(first, 2_000)
        show(again, 10)
        assertFalse(answers.answer(again, replace))
    }

    @Test fun answeringTwiceKeepsTheFirstAnswer() {
        val only = question()
        show(only, 2_000)
        assertTrue(answers.answer(only, replace))
        assertFalse(answers.answer(only, ConflictDecision(ConflictChoice.CANCEL)))
        assertEquals(ConflictChoice.REPLACE, only.answer.getCompleted().choice)
    }

    @Test fun aQuestionCanOnlyBePutOffOnceItCouldBeRead() {
        val first = question()
        val next = question("b.txt")
        show(first, 2_000)
        assertTrue(answers.readable(first))
        assertFalse(answers.readable(next))
        show(next, 150)
        assertFalse(answers.readable(next))
        now += ConflictAnswers.READ_MILLIS
        assertTrue(answers.readable(next))
        assertFalse(next.answer.isCompleted)
        // The queue has not taken the answer yet, but there is nothing left to put off.
        assertTrue(answers.answer(next, replace))
        assertFalse(answers.readable(next))
    }
}
