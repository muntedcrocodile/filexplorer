// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ConflictQuestion

/** Passes on answers to job conflict questions. The dialog stays open when one question follows another. */
internal class ConflictAnswers : PromptGuard<ConflictQuestion>() {
    /** Also false once the job no longer waits, so that it can be neither answered nor put off. */
    override fun readable(asked: ConflictQuestion): Boolean = super.readable(asked) && !asked.answer.isCompleted

    /** False if the answer was ignored. */
    fun answer(question: ConflictQuestion, decision: ConflictDecision): Boolean =
        readable(question) && question.answer.complete(decision)
}
