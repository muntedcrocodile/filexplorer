// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.thumbs.SourcePlan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One remote thumbnail load, platform-independent ([B] is the bitmap type).
 *
 * Order: wait while user jobs pressure the connection -> take a [RemoteThumbLimiter] permit ->
 * borrow an idle session (never prompts) -> bounded fetch and decode. If a job starts needing
 * the connection meanwhile, the fetch is abandoned, the permit released, and the load waits
 * again: it stays Loading (suspended), never Failed, and re-queues when the pressure ends.
 *
 * Outcomes: a bitmap; null when there is no preview after all, including when no session is
 * usable without prompting (shown as Icon, retried on Refresh or revisit, never Failed: nothing
 * was attempted); an exception for a real failure (Failed). Cancellation propagates as is.
 */
class RemoteThumbFetcher<B : Any>(
    val policy: RemoteThumbPolicy,
    private val borrower: IdleSessionBorrower,
    private val limiter: RemoteThumbLimiter,
    private val pressure: JobPressure,
    private val decoders: RemoteDecoders<B>,
    private val temp: PrivateTempFiles,
) {
    private sealed interface Attempt<out T> {
        data class Done<T>(val value: T) : Attempt<T>
        data object Preempted : Attempt<Nothing>
    }

    /** Holds a possibly-null decode result so null from the borrower means "no session". */
    private class Box<B>(val value: B?)

    suspend fun fetch(entry: Entry, px: Int): B? = try {
        fetchOnce(entry, px)
    } catch (e: Throwable) {
        // A cancelled caller never sees a failure (it would be recorded as Failed).
        if (e !is CancellationException && !currentCoroutineContext().isActive) {
            throw CancellationException("Thumbnail fetch cancelled").apply { initCause(e) }
        }
        throw e
    }

    private suspend fun fetchOnce(entry: Entry, px: Int): B? {
        require(px > 0)
        if (policy.plan(entry) != SourcePlan.Try) return null
        val target = entry.location as? Location.Remote ?: return null
        val kind = policy.kindOf(entry) ?: return null
        val size = entry.size ?: return null
        val connection = target.connectionId
        while (true) {
            pressure.pressure(connection).first { !it }
            val attempt = limiter.withPermit {
                unlessPressured<B?>(connection) {
                    val box = borrower.withIdleSession(target) { reader -> Box(decode(reader, target.path, kind, size, px)) }
                    when {
                        box != null -> Attempt.Done(box.value)
                        // The borrower refused because a job wants the session: wait, don't show Icon.
                        pressure.pressure(connection).first() -> Attempt.Preempted
                        else -> Attempt.Done(null)
                    }
                }
            }
            when (attempt) {
                is Attempt.Done -> return attempt.value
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

    private suspend fun decode(reader: RemoteReader, path: String, kind: RemoteThumbKind, size: Long, px: Int): B? {
        val capped = CappedReader({ offset -> reader.openInput(path, offset) }, size)
        return when (kind) {
            RemoteThumbKind.IMAGE -> capped.cancellable { image(it, size, px) }
            RemoteThumbKind.VIDEO -> capped.cancellable { r ->
                val blocks = BlockReader(r, size)
                decoders.videoFrame(blocks, px) ?: run { blocks.rethrow(); null }
            }
            RemoteThumbKind.PDF -> capped.cancellable { r ->
                temp.use { file ->
                    file.outputStream().use { r.copyTo(it) }
                    decoders.pdfPage(file, px)
                }
            }
        }
    }

    /** Embedded EXIF thumbnail from the head when it is big enough, else the whole (capped) file. */
    private fun image(r: CappedReader, size: Long, px: Int): B? {
        val head = r.read(0, minOf(size, ExifThumbnail.HEAD_BYTES.toLong()).toInt())
        var exif = ExifThumbnail.find(head)
        if (exif is ExifThumbnail.Result.NeedRange) {
            exif = ExifThumbnail.complete(head, exif.offset, r.read(exif.offset, exif.length))
        }
        if (exif is ExifThumbnail.Result.Found && bigEnough(exif.jpeg, px)) {
            decoders.decodeImage(exif.jpeg, px, exif.orientation)?.let { return it }
        }
        if (head.size.toLong() >= size) return decoders.decodeImage(head, px)
        return temp.use { file ->
            file.outputStream().use { out ->
                out.write(head)
                r.copyTo(out, from = head.size.toLong())
            }
            decoders.decodeImageFile(file, px)
        }
    }

    private fun bigEnough(jpeg: ByteArray, px: Int): Boolean {
        val (w, h) = decoders.imageSize(jpeg) ?: return false
        return minOf(w, h) >= px * EXIF_MIN_EDGE_FRACTION
    }

    companion object {
        /**
         * An embedded EXIF thumbnail is used when its shorter edge reaches this fraction of the
         * requested px (the contract asks for at least px). Typical EXIF thumbnails are 160 px.
         */
        const val EXIF_MIN_EDGE_FRACTION = 1.0
    }
}
