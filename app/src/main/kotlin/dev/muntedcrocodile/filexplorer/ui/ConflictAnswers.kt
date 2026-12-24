// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ConflictQuestion

/**
 * Passes on answers to job conflict questions, but not one given before the user can have read the
 * question. The dialog stays open when one question follows another, with its buttons in the same
 * place, so the second half of a double tap would otherwise answer a question nobody saw. Main thread.
 */
internal class ConflictAnswers(private val nowMillis: () -> Long) {
    private var visible: ConflictQuestion? = null
    private var since = 0L

    /** Call when [question] is on the screen, not when it is about to be. */
    fun shown(question: ConflictQuestion) {
        if (visible === question) return
        visible = question
        since = nowMillis()
    }

    /** Whether [question] still waits and has been on the screen long enough to be answered or put off. */
    fun readable(question: ConflictQuestion): Boolean =
        visible === question && nowMillis() - since >= READ_MILLIS && !question.answer.isCompleted

    /** False if the answer was ignored. */
    fun answer(question: ConflictQuestion, decision: ConflictDecision): Boolean =
        readable(question) && question.answer.complete(decision)

    companion object {
        /** Longer than the time between the taps of a double tap. */
        const val READ_MILLIS = 500L
    }
}
