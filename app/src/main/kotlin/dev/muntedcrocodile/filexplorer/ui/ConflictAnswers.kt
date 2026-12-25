// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ConflictQuestion

/** Passes on answers to job conflict questions. The dialog stays open when one question follows another. */
internal class ConflictAnswers : PromptGuard<ConflictQuestion>() {
    /** False if the answer was ignored. */
    fun answer(question: ConflictQuestion, decision: ConflictDecision): Boolean =
        readable(question) && question.answer.complete(decision)
}
