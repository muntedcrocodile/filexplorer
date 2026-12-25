// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import kotlinx.coroutines.asContextElement
import java.io.FilterInputStream
import java.io.InputStream
import kotlin.coroutines.CoroutineContext

/**
 * Lets storage code far below a job say that it is still working, so that the job keeps the device
 * awake. Unlike [JobContext.checkpoint] it never waits, throws or lets Pause or Cancel stop a step.
 * It does nothing outside a job's own thread.
 */
internal object SignOfLife {
    private val reporter = ThreadLocal<() -> Unit>()

    /** The context for a worker whose signs go to [report]. */
    fun reportingTo(report: () -> Unit): CoroutineContext = reporter.asContextElement(report)

    fun report() { reporter.get()?.invoke() }

    /** [input], reporting after each read. For loops that reach no checkpoint. */
    fun reading(input: InputStream): InputStream {
        val alive = reporter.get() ?: return input
        return object : FilterInputStream(input) {
            override fun read(): Int = super.read().also { alive() }
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { alive() }
        }
    }
}
