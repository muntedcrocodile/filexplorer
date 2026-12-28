// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import java.io.IOException

/** Counts the pauses that were long enough for a server to drop a stream that stayed open. */
internal class PauseWatch(private val ctx: JobContext) : JobContext by ctx {
    val changes get() = ctx as? ChangedSaves

    var pauses = 0
        private set

    override suspend fun checkpoint() {
        val start = System.nanoTime()
        ctx.checkpoint()
        if (System.nanoTime() - start >= 1_000_000_000L) pauses++
    }

    /** Whether [failure] looks like a stream that broke because of a pause. [since] is an earlier value of [pauses]. */
    fun explains(failure: Throwable, since: Int): Boolean = pauses > since && (failure is IOException ||
        (failure is FsException && (failure.error == FsError.IO || failure.error == FsError.DISCONNECTED)))
}
