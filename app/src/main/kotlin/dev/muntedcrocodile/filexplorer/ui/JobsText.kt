// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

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
