// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.thumbs.LifoLimiter
import dev.muntedcrocodile.filexplorer.thumbs.NoThumbnailYet
import dev.muntedcrocodile.filexplorer.thumbs.ThumbLoad
import dev.muntedcrocodile.filexplorer.thumbs.sources.ThumbKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One remote thumbnail load, platform-independent ([B] is the bitmap type).
 *
 * Order: wait while user jobs pressure the connection -> borrow a session (the borrower
 * serialises fetches per connection; never prompts) -> take one of [MAX_PARALLEL] permits ->
 * bounded fetch and decode within [deadlineMillis]. A fetch waiting for its connection holds no
 * permit, so the second permit can serve another connection. The deadline covers connect,
 * sign-in, open and reads ([RemoteReader.attempt] aborts them), not a decoder stuck in one call. If a job starts needing the
 * connection, or its session settings change, the fetch is abandoned, the permit released, and
 * the load waits again: it stays Loading (suspended), never Failed, and re-queues.
 *
 * Outcomes: a bitmap; null when there is no preview after all; [NoThumbnailYet] when no session is
 * usable without prompting (Icon, never Failed: nothing was attempted); another exception for a real
 * failure, including [ThumbFetchTimeout] (Failed). Cancellation propagates as is.
 */
class RemoteThumbFetcher<B : Any>(
    private val borrower: IdleSessionBorrower,
    private val pressure: JobPressure,
    private val decoders: RemoteDecoders<B>,
    private val temp: PrivateTempFiles,
    /** Overall bound per fetch attempt (transport timeouts only bound the gap between bytes). */
    private val deadlineMillis: Long = DEADLINE_MILLIS,
    /** App-wide, newest first: the tiles the user just scrolled to load before ones that have scrolled away. */
    private val limiter: LifoLimiter = LifoLimiter(MAX_PARALLEL),
) {
    private sealed interface Attempt<out T> {
        data class Done<T>(val value: T) : Attempt<T>
        data object NoSession : Attempt<Nothing>
        data object Preempted : Attempt<Nothing>
    }

    /** Holds a possibly-null decode result so null from the borrower means "no session". */
    private class Box<B>(val value: B?)

    suspend fun fetch(load: ThumbLoad): B? = try {
        fetchOnce(load)
    } catch (e: Throwable) {
        // A cancelled caller never sees a failure (it would be recorded as Failed).
        if (e !is CancellationException && !currentCoroutineContext().isActive) {
            throw CancellationException("Thumbnail fetch cancelled").apply { initCause(e) }
        }
        throw e
    }

    private suspend fun fetchOnce(load: ThumbLoad): B? {
        val target = load.location as Location.Remote
        val connection = target.connectionId
        while (true) {
            pressure.pressure(connection).first { !it }
            val attempt = unlessPressured<B?>(connection) {
                val box = borrower.withIdleSession(target) { reader ->
                    limiter.withPermit { Box(withDeadline { reader.attempt { decode(reader, target.path, load) } }) }
                }
                when {
                    box != null -> Attempt.Done(box.value)
                    // The borrower refused because a job wants the session: wait, don't show Icon.
                    pressure.pressure(connection).first() -> Attempt.Preempted
                    else -> Attempt.NoSession
                }
            }
            when (attempt) {
                is Attempt.Done -> return attempt.value
                Attempt.NoSession -> throw NoThumbnailYet()
                Attempt.Preempted -> continue
            }
        }
    }

    /** Runs [block], cancelling it as soon as a user job pressures [connection]. */
    private suspend fun <T> unlessPressured(connection: String, block: suspend () -> Attempt<T>): Attempt<T> = coroutineScope {
        val preempted = AtomicBoolean()
        val work = async {
            try {
                block()
            } catch (e: SessionChanged) {
                Attempt.Preempted
            } catch (e: Throwable) {
                // Errors caused by abandoning the session are not failures.
                if (preempted.get() && e !is CancellationException) throw CancellationException("Preempted").apply { initCause(e) }
                throw e
            }
        }
        val watcher = launch {
            pressure.pressure(connection).first { it }
            preempted.set(true)
            work.cancel(CancellationException("A job needs this connection"))
        }
        try {
            work.await()
        } catch (e: CancellationException) {
            ensureActive()
            if (preempted.get()) Attempt.Preempted else throw e
        } finally {
            watcher.cancel()
        }
    }

    private suspend fun <T> withDeadline(block: suspend () -> T): T = try {
        withTimeout(deadlineMillis) { block() }
    } catch (e: TimeoutCancellationException) {
        throw ThumbFetchTimeout(e)
    }

    private suspend fun decode(reader: RemoteReader, path: String, load: ThumbLoad): B? {
        val size = checkNotNull(load.key.size) // thumbPlan skips remote files of unknown size
        val px = load.px
        val capped = CappedReader({ offset -> reader.openInput(path, offset) }, size)
        return when (load.kind) {
            ThumbKind.IMAGE -> capped.cancellable { image(it, size, px) }
            ThumbKind.VIDEO -> capped.cancellable { r ->
                val blocks = BlockReader(r, size)
                val frame = try {
                    decoders.videoFrame(blocks, px)
                } catch (e: RuntimeException) {
                    blocks.rethrow() // the read error that made the decoder give up, if there was one
                    throw e
                }
                frame ?: run { blocks.rethrow(); null }
            }
            ThumbKind.PDF -> capped.cancellable { r ->
                temp.use { file ->
                    file.outputStream().use { r.copyTo(it) }
                    decoders.decodeFile(load.kind, file, px)
                }
            }
            else -> null // thumbPlan skips remote files of other kinds
        }
    }

    /** Embedded EXIF thumbnail from the head when it is big enough, else the whole (capped) file. */
    private fun image(r: CappedReader, size: Long, px: Int): B? {
        val head = r.read(0, minOf(size, ExifThumbnail.HEAD_BYTES.toLong()).toInt())
        // Bytes [0, known.size) already read; reused so no range counts twice against the budget.
        var known = head
        var exif = ExifThumbnail.find(head)
        if (exif is ExifThumbnail.Result.NeedRange) {
            val extra = r.read(exif.offset, exif.length)
            if (exif.offset == head.size.toLong()) known = head + extra
            exif = ExifThumbnail.complete(head, exif.offset, extra)
        }
        if (exif is ExifThumbnail.Result.Found && bigEnough(exif.jpeg, px)) {
            decoders.decodeImage(exif.jpeg, px, exif.orientation)?.let { return it }
        }
        if (known.size.toLong() >= size) return decoders.decodeImage(known, px) ?: throw ThumbFetchException(BROKEN)
        return temp.use { file ->
            file.outputStream().use { out ->
                out.write(known)
                r.copyTo(out, from = known.size.toLong())
            }
            decoders.decodeFile(ThumbKind.IMAGE, file, px) ?: throw ThumbFetchException(BROKEN)
        }
    }

    private fun bigEnough(jpeg: ByteArray, px: Int): Boolean {
        val (w, h) = decoders.imageSize(jpeg) ?: return false
        return minOf(w, h) >= px * EXIF_MIN_EDGE_FRACTION
    }

    companion object {
        /** Remote fetches at once. */
        const val MAX_PARALLEL = 2

        /** Per-attempt deadline. The full 25 MiB still fits at about 0.5 MB/s; a dripping server does not. */
        const val DEADLINE_MILLIS = 60_000L

        /**
         * An embedded EXIF thumbnail is used when its shorter edge reaches this fraction of the
         * requested px (the contract asks for at least px). Typical EXIF thumbnails are 160 px.
         */
        const val EXIF_MIN_EDGE_FRACTION = 1.0
        const val BROKEN = "The picture could not be read"
    }
}
