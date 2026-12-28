// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.asContextElement

/**
 * Lets blocking archive code see that the work it belongs to was cancelled. Opening an archive can
 * take minutes, and the libraries that do it know nothing about coroutines. So the reading itself
 * looks here, between small pieces. Cleanup under NonCancellable is never stopped.
 */
internal object Stopping {
    private val current = ThreadLocal<Job?>()

    /** The work that this thread does now. */
    val job: Job? get() = current.get()

    /** For blocking calls below a coroutine that belongs to [job]. It follows dispatcher switches. */
    fun with(job: Job?): CoroutineContext = current.asContextElement(job)

    /** As the other [with], for one blocking call. */
    inline fun <T> with(job: Job?, block: () -> T): T {
        val previous = current.get()
        current.set(job)
        try { return block() } finally { current.set(previous) }
    }

    fun check(job: Job? = this.job) {
        if (job?.isCancelled == true) throw CancellationException("Stopped while reading an archive")
    }
}

/** ZIP and 7z libraries read their tables through this, and 7z also its contents. */
internal class StoppingChannel(private val file: SeekableByteChannel, private val job: Job?) : SeekableByteChannel by file {
    override fun read(target: ByteBuffer): Int {
        Stopping.check(job)
        return file.read(target)
    }
}
