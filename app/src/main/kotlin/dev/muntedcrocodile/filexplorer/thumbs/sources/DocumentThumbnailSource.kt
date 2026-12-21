// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Point
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.thumbs.LifoLimiter
import dev.muntedcrocodile.filexplorer.thumbs.SelfLimitingThumbnailSource
import dev.muntedcrocodile.filexplorer.thumbs.SourcePlan
import dev.muntedcrocodile.filexplorer.thumbs.ThumbKey
import java.io.FileDescriptor
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Provider access for [DocumentThumbnailSource]; a seam so selection and fallback are JVM-testable. */
interface DocumentAccess {
    /** The provider's own thumbnail at about [px], or null when it has none. May throw. */
    fun providerThumbnail(doc: Location.Document, px: Int, signal: CancellationSignal): Bitmap?

    /** The document as a verified regular-file descriptor, or null when the provider hands out a pipe or other stream. */
    fun openRegular(doc: Location.Document, signal: CancellationSignal): OpenedFile?

    /** At most [max] bytes from the start of the document (regular file or provider pipe). */
    fun readHead(doc: Location.Document, max: Int, signal: CancellationSignal): ByteArray
}

/**
 * [DocumentAccess] over a [ContentResolver]; document URIs are built as fs/DocumentFileSystem
 * does. Every provider call carries the [CancellationSignal]; pipes are read non-blocking with a
 * deadline, polling the signal, into bounded buffers.
 */
class ResolverDocumentAccess(private val resolver: ContentResolver) : DocumentAccess {
    /**
     * What DocumentsContract.getDocumentThumbnail does, but with reads we can stop: the signal
     * only reaches the provider during the open, so a streamed thumbnail is read here through
     * the polling reader rather than by a blocking native decoder.
     */
    override fun providerThumbnail(doc: Location.Document, px: Int, signal: CancellationSignal): Bitmap? {
        val opts = Bundle().apply { putParcelable(ContentResolver.EXTRA_SIZE, Point(px, px)) }
        val afd = try {
            resolver.openTypedAssetFileDescriptor(doc.documentUri(), "image/*", opts, signal)
        } catch (_: FileNotFoundException) {
            return null // the provider has no thumbnail for this document
        } ?: return null
        return afd.use {
            val orientation = afd.extras?.getInt(DocumentsContract.EXTRA_ORIENTATION, 0) ?: 0
            val fd = afd.fileDescriptor
            val decoded = when {
                FdIo.isRegular(fd) -> Sampling.decode(fd, afd.startOffset, afd.declaredLength, px)
                FdIo.isStream(fd) -> {
                    val bytes = FdIo.readUpTo(fd, MAX_PROVIDER_THUMBNAIL_BYTES + 1) { signal.isCanceled }
                    if (bytes.size > MAX_PROVIDER_THUMBNAIL_BYTES) null else Sampling.decode(ByteBuffer.wrap(bytes), px)
                }
                else -> null
            }
            decoded?.let { Sampling.rotate(it, orientation) }
        }
    }

    override fun openRegular(doc: Location.Document, signal: CancellationSignal): OpenedFile? {
        val pfd = open(doc, signal)
        val regular = closingOnFailure(pfd) { FdIo.isRegular(pfd.fileDescriptor) }
        if (!regular) { pfd.close(); return null }
        return PfdFile(pfd, signal)
    }

    override fun readHead(doc: Location.Document, max: Int, signal: CancellationSignal): ByteArray = open(doc, signal).use { pfd ->
        val fd = pfd.fileDescriptor
        // Files and provider pipes only: never read a device node a provider might expose.
        if (!FdIo.isRegular(fd) && !FdIo.isStream(fd)) throw IOException("The provider returned an unsupported descriptor")
        FdIo.readHead(fd, max) { signal.isCanceled }
    }

    private fun open(doc: Location.Document, signal: CancellationSignal): ParcelFileDescriptor =
        resolver.openFileDescriptor(doc.documentUri(), "r", signal)
            ?: throw IOException("The provider returned no descriptor")

    private class PfdFile(private val pfd: ParcelFileDescriptor, private val signal: CancellationSignal) : OpenedFile {
        override val fd: FileDescriptor get() = pfd.fileDescriptor
        override fun readHead(max: Int): ByteArray = FdIo.readHead(fd, max) { signal.isCanceled }
        override fun close() = pfd.close()
    }

    companion object {
        /** A provider thumbnail stream longer than this is not a thumbnail; it is dropped. */
        const val MAX_PROVIDER_THUMBNAIL_BYTES = 4 * 1024 * 1024
    }
}

/**
 * Thumbnails for [Location.Document] entries. Media and PDFs ask the provider first (cancelled
 * with the coroutine) and fall back to decoding a verified regular-file descriptor; text heads
 * come from a bounded read; APKs are skipped (package parsing needs a local path).
 *
 * Self-limiting: document loads run under their own small [LifoLimiter], never the core's shared
 * one. A provider descriptor that ignores cancellation (an appfuse proxy blocking in the
 * provider's read callback) can then hold up only other document tiles, never local ones.
 */
class DocumentThumbnailSource(
    private val access: DocumentAccess,
    private val decoders: ThumbDecoders,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val newSignal: () -> CancellationSignal = ::CancellationSignal,
    parallelism: Int = PARALLELISM,
) : SelfLimitingThumbnailSource {
    private val limiter = LifoLimiter(parallelism)

    override fun plan(entry: Entry): SourcePlan {
        if (entry.location !is Location.Document) return SourcePlan.NotMine
        regularFilePlan(entry)?.let { return it }
        return when (ThumbKinds.classify(entry.name, entry.mimeType)) {
            null -> SourcePlan.Skip(ThumbKinds.NO_THUMBNAIL)
            ThumbKind.APK -> SourcePlan.Skip(SkipReasons.APK_ON_PROVIDER)
            else -> SourcePlan.Try
        }
    }

    override fun keyOf(entry: Entry, px: Int): ThumbKey = keyFor(ThumbKey.SCOPE_DOCUMENT, entry, px)

    override suspend fun load(entry: Entry, px: Int): Bitmap? {
        require(px > 0) { "px must be positive" }
        if (plan(entry) != SourcePlan.Try) return null
        val doc = entry.location as Location.Document
        val kind = ThumbKinds.classify(entry.name, entry.mimeType) ?: return null
        return limiter.withPermit { loadPermitted(doc, kind, px) }
    }

    private suspend fun loadPermitted(doc: Location.Document, kind: ThumbKind, px: Int): Bitmap? {
        val signal = newSignal()
        if (kind == ThumbKind.TEXT) {
            return blockingCancellable(dispatcher, signal::cancel) {
                val lines = TextHead.lines(access.readHead(doc, TextHead.MAX_BYTES, signal))
                if (lines.all { it.isBlank() }) null else decoders.textTile(lines, px)
            }
        }
        val provided = try {
            blockingCancellable(dispatcher, signal::cancel) { access.providerThumbnail(doc, px, signal) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            null // provider has no thumbnail support, failed or timed out: decode ourselves
        }
        if (provided != null) return decoders.fit(provided, px)
        return blockingCancellable(dispatcher, signal::cancel) {
            access.openRegular(doc, signal)?.use { file -> decoders.decode(kind, file.fd, px) }
        }
    }

    companion object {
        /** Document loads at once, separate from the core's shared local limiter. */
        const val PARALLELISM = 2
    }
}
