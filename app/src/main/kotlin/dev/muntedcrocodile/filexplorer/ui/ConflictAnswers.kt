// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ConflictQuestion
import kotlinx.coroutines.delay

/**
 * Passes on answers to job conflict questions, but not one given before the user can have read the
 * question. The dialog stays open when one question follows another, with its buttons in the same
 * place, so the second half of a double tap would otherwise answer a question nobody saw. Main thread.
 */
internal class ConflictAnswers {
    private var read: ConflictQuestion? = null

    /** Call when another question is shown, or something covers the dialog. */
    fun covered() { read = null }

    /**
     * Run this while [question] is in front of the user, and cancel it when it no longer is.
     * No clocks are compared: a tap that waited behind a busy main thread is handled before the last
     * [nextFrame] returns, so it still finds the question unread, however late it is handled.
     */
    suspend fun show(question: ConflictQuestion, nextFrame: suspend () -> Unit, wait: suspend (Long) -> Unit = { delay(it) }) {
        covered()
        nextFrame() // It starts after the question was drawn.
        wait(READ_MILLIS)
        nextFrame()
        read = question
    }

    /** Whether [question] still waits and could have been read, so that it may be answered or put off. */
    fun readable(question: ConflictQuestion): Boolean = read === question && !question.answer.isCompleted

    /** False if the answer was ignored. */
    fun answer(question: ConflictQuestion, decision: ConflictDecision): Boolean =
        readable(question) && question.answer.complete(decision)

    companion object {
        /** Longer than the time between the taps of a double tap. */
        const val READ_MILLIS = 500L
    }
}
