// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.ui.graphics.Color
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus

// What the Jobs page says and offers, apart from the drawing in Screens.kt.

internal enum class JobButton(val label: String) { ANSWER("Answer…"), RESUME("Resume"), PAUSE("Pause"), CANCEL("Cancel") }

/** The buttons under a job that is not finished. A paused job can have an open question too. */
internal fun jobButtons(job: JobSnapshot, cancelling: Boolean): List<JobButton> =
    if (job.status.finished || cancelling) emptyList() else listOfNotNull(
        JobButton.ANSWER.takeIf { job.question != null },
        if (job.status == JobStatus.PAUSED) JobButton.RESUME else JobButton.PAUSE,
        JobButton.CANCEL,
    )

/** Colour of a finished job's message. A cancellation the user asked for is not an error. */
internal fun jobMessageColor(status: JobStatus): Color = if (status == JobStatus.CANCELLED) Fx.muted else Fx.dangerText

/** One line of a job's results, with its message below. */
internal fun resultText(result: ItemResult): String {
    val outcome = when (result.outcome) {
        ItemOutcome.DONE -> "Done"
        ItemOutcome.SKIPPED -> "Skipped"
        ItemOutcome.FAILED -> "Failed"
    }
    return "$outcome  ${result.name}" + result.message?.let { "\n    $it" }.orEmpty()
}
