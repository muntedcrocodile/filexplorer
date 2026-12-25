// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.ui.graphics.Color
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.fs.visibleText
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
    return "$outcome  ${visibleName(result.name)}" + result.message?.let { "\n    ${visibleText(it)}" }.orEmpty()
}

/**
 * Chooses which results of one open job are listed, at most [limit]: failed first, then skipped, then the
 * latest done ones. A job only ever adds results, so [update] reads each of them once.
 */
internal class ResultOrder(private val limit: Int = 500) {
    private val failed = ArrayList<Int>()
    private val skipped = ArrayList<Int>()
    private val done = ArrayDeque<Int>()
    private var seen = 0

    /** Positions in [results], in the order to show them. */
    fun update(results: List<ItemResult>): List<Int> {
        for (i in seen until results.size) when (results[i].outcome) {
            ItemOutcome.FAILED -> if (failed.size < limit) failed.add(i)
            ItemOutcome.SKIPPED -> if (skipped.size < limit) skipped.add(i)
            ItemOutcome.DONE -> {
                done.addLast(i)
                if (done.size > limit) done.removeFirst()
            }
        }
        seen = maxOf(seen, results.size)
        val problems = (failed + skipped).take(limit)
        return problems + done.takeLast(limit - problems.size)
    }
}

/** Said above a list that does not hold every result. */
internal fun resultsCut(shown: Int, total: Int): String? =
    if (shown < total) "Showing $shown of $total results. Failed and skipped items are listed first." else null
