// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Opens the remote file as a stream starting at [offset] (e.g. `ProtocolSession.openInput(path, offset)`). */
fun interface RangeOpener {
    fun open(offset: Long): InputStream
}

/** A remote thumbnail fetch failed (becomes `ThumbState.Failed`). */
open class ThumbFetchException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * A fetch attempt ran past its overall deadline: a slow or stalling server during connect,
 * sign-in, open or the body. Not covered: a platform decoder (PdfRenderer, ImageDecoder,
 * MediaMetadataRetriever) that spins inside one blocking call keeps its slot until it returns.
 */
class ThumbFetchTimeout(cause: Throwable? = null) : ThumbFetchException(TIMED_OUT, cause) {
    companion object {
        const val TIMED_OUT = "Thumbnail took too long to fetch"
    }
}

/**
 * Bounded reads of one remote file for one thumbnail. Every byte received counts against
 * [budget] (25 MiB) across all ranges, whatever size the server reported; a server that sends
 * more than [reportedSize] fails the fetch. Blocking; one reader thread at a time, while
 * [abort] may be called from any thread. Cancellation is checked between chunks, and [abort]
 * closes the open stream so a blocked read returns.
 */
class CappedReader(
    private val opener: RangeOpener,
    private val reportedSize: Long?,
    private val budget: Long = RemoteThumbPolicy.MAX_BYTES,
    private val chunk: Int = CHUNK,
) : Closeable {
    @Volatile private var stream: InputStream? = null
    /** File offset of the next byte [stream] returns. */
    private var position = -1L
    @Volatile var aborted = false
        private set

    /** Bytes received from the server so far, over all ranges. */
    @Volatile var bytesRead = 0L
        private set

    init {
        require(budget >= 0 && chunk > 0)
    }

    /**
     * Reads [offset, offset + length), clipped to [reportedSize]. Returns fewer bytes only at end
     * of file. Fails before reading when the range would exceed the remaining budget.
     */
    fun read(offset: Long, length: Int): ByteArray {
        require(offset >= 0 && length >= 0)
        checkActive()
        val end = reportedSize?.let { minOf(offset + length, it) } ?: (offset + length)
        if (end <= offset) return ByteArray(0)
        val want = (end - offset).toInt()
        if (bytesRead + want > budget) throw ThumbFetchException(OVER_BUDGET)
        val input = streamAt(offset)
        val out = ByteArray(want)
        var got = 0
        var stalls = 0
        while (got < want) {
            checkActive()
            val n = guarded { input.read(out, got, minOf(chunk, want - got)) }
            if (n < 0) break
            stalls = if (n == 0) stall(stalls) else 0
            got += n
            advance(n)
        }
        return if (got == want) out else out.copyOf(got)
    }

    /**
     * Copies [from, end of file) to [out]. Fails as soon as the file would run past
     * [reportedSize] or the remaining budget, and when it ends short of [reportedSize].
     * Returns the number of bytes copied.
     */
    fun copyTo(out: OutputStream, from: Long = 0): Long {
        require(from >= 0)
        checkActive()
        val byBudget = budget - bytesRead
        val bySize = reportedSize?.let { it - from }
        val limit = if (bySize == null) byBudget else minOf(byBudget, bySize)
        if (limit < 0) throw ThumbFetchException(OVER_BUDGET)
        val input = streamAt(from)
        val buf = ByteArray(chunk)
        var total = 0L
        var stalls = 0
        while (true) {
            checkActive()
            // Ask for one byte past the limit so an over-sending server is caught.
            val ask = minOf(chunk.toLong(), limit + 1 - total).toInt()
            val n = guarded { input.read(buf, 0, ask) }
            if (n < 0) break
            stalls = if (n == 0) stall(stalls) else 0
            total += n
            advance(n)
            if (total > limit) {
                throw ThumbFetchException(if (bySize != null && total > bySize) OVER_REPORTED else OVER_BUDGET)
            }
            out.write(buf, 0, n)
        }
        if (bySize != null && total < bySize) throw ThumbFetchException(SHORT)
        return total
    }

    /** Stops the reader from any thread: later reads throw and a blocked read is unblocked. */
    fun abort() {
        aborted = true
        stream?.let { runCatching { it.close() } }
    }

    override fun close() {
        val s = stream
        stream = null
        position = -1
        s?.let { runCatching { it.close() } }
    }

    /** A stream that keeps returning 0 for a non-empty read would spin this thread. */
    private fun stall(count: Int): Int {
        if (count + 1 >= MAX_EMPTY_READS) throw ThumbFetchException(STALLED)
        return count + 1
    }

    private fun advance(n: Int) {
        bytesRead += n
        position += n
    }

    private fun streamAt(offset: Long): InputStream {
        stream?.let { if (position == offset) return it }
        close()
        checkActive()
        val opened = guarded { opener.open(offset) }
        stream = opened
        position = offset
        // abort() may have run between the check and publishing the stream.
        if (aborted) { close(); throw CancellationException(CANCELLED) }
        return opened
    }

    private fun checkActive() {
        if (aborted) throw CancellationException(CANCELLED)
    }

    /** I/O errors caused by [abort] closing the stream are cancellation, not failure. */
    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        if (aborted) throw CancellationException(CANCELLED).apply { initCause(e) }
        throw e
    }

    /**
     * Runs blocking [block] on the IO dispatcher. Coroutine cancellation aborts the reader
     * (closing its stream), and the reader is closed afterwards in every case.
     */
    suspend fun <T> cancellable(block: (CappedReader) -> T): T {
        val caller = currentCoroutineContext().job
        try {
            return coroutineScope {
                val work = async(Dispatchers.IO) {
                    try {
                        block(this@CappedReader)
                    } catch (e: Throwable) {
                        // Errors from a stream or session torn down by cancellation are not failures.
                        if (e !is CancellationException && (aborted || !caller.isActive)) {
                            throw CancellationException(CANCELLED).apply { initCause(e) }
                        }
                        throw e
                    }
                }
                try {
                    work.await()
                } catch (e: CancellationException) {
                    abort()
                    throw e
                }
            }
        } finally {
            close()
        }
    }

    companion object {
        const val CHUNK = 64 * 1024
        const val OVER_BUDGET = "Over the 25 MB thumbnail read limit"
        const val OVER_REPORTED = "Server sent more than the reported size"
        const val SHORT = "Server sent less than the reported size"
        const val CANCELLED = "Thumbnail fetch cancelled"
        const val STALLED = "Server stopped sending data"
        const val MAX_EMPTY_READS = 8
    }
}
