// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Point
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.thumbs.SourcePlan
import dev.muntedcrocodile.filexplorer.thumbs.ThumbKey
import dev.muntedcrocodile.filexplorer.thumbs.ThumbnailSource
import java.io.FileDescriptor
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Provider access for [DocumentThumbnailSource]; a seam so selection and fallback are JVM-testable. */
interface DocumentAccess {
    /** The provider's own thumbnail, or null when it has none. May throw. */
    fun providerThumbnail(doc: Location.Document, px: Int, signal: CancellationSignal): Bitmap?

    /** The document as a verified regular-file descriptor, or null when the provider hands out a pipe or other stream. */
    fun openRegular(doc: Location.Document, signal: CancellationSignal): OpenedFile?

    /** At most [max] bytes from the start of the document (regular file or provider pipe). */
    fun readHead(doc: Location.Document, max: Int, signal: CancellationSignal): ByteArray
}

/** [DocumentAccess] over a [ContentResolver]; document URIs are built as fs/DocumentFileSystem does. */
class ResolverDocumentAccess(private val resolver: ContentResolver) : DocumentAccess {
    override fun providerThumbnail(doc: Location.Document, px: Int, signal: CancellationSignal): Bitmap? =
        DocumentsContract.getDocumentThumbnail(resolver, doc.documentUri(), Point(px, px), signal)

    override fun openRegular(doc: Location.Document, signal: CancellationSignal): OpenedFile? {
        val pfd = open(doc, signal)
        return try {
            if (FdIo.isRegular(pfd.fileDescriptor)) PfdFile(pfd) else { pfd.close(); null }
        } catch (e: Exception) {
            pfd.close(); throw e
        }
    }

    override fun readHead(doc: Location.Document, max: Int, signal: CancellationSignal): ByteArray = open(doc, signal).use { pfd ->
        val fd = pfd.fileDescriptor
        // Files and provider pipes only: never read a device node a provider might expose.
        if (!FdIo.isRegular(fd) && !FdIo.isStream(fd)) throw IOException("The provider returned an unsupported descriptor")
        FdIo.readHead(fd, max)
    }

    private fun open(doc: Location.Document, signal: CancellationSignal): ParcelFileDescriptor =
        resolver.openFileDescriptor(doc.documentUri(), "r", signal)
            ?: throw IOException("The provider returned no descriptor")

    private class PfdFile(private val pfd: ParcelFileDescriptor) : OpenedFile {
        override val fd: FileDescriptor get() = pfd.fileDescriptor
        override fun readHead(max: Int): ByteArray = FdIo.readHead(fd, max)
        override fun close() = pfd.close()
    }
}

/**
 * Thumbnails for [Location.Document] entries. Media and PDFs ask the provider first
 * (DocumentsContract.getDocumentThumbnail, cancelled with the coroutine) and fall back to
 * decoding a verified regular-file descriptor; text heads come from a bounded read; APKs are
 * skipped (package parsing needs a local path).
 */
class DocumentThumbnailSource(
    private val access: DocumentAccess,
    private val decoders: ThumbDecoders,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val newSignal: () -> CancellationSignal = ::CancellationSignal,
) : ThumbnailSource {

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
            null // provider has no thumbnail support or failed: decode ourselves
        }
        if (provided != null) return decoders.fit(provided, px)
        return blockingCancellable(dispatcher, signal::cancel) {
            access.openRegular(doc, signal)?.use { file -> decoders.decode(kind, file.fd, px) }
        }
    }
}
