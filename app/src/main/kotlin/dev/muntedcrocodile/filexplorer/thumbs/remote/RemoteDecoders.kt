// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/**
 * Platform decoders behind a seam so the remote pipeline is JVM-testable with fakes ([B] is the
 * bitmap type). Each call decodes at thumbnail size, never full resolution; null = no preview.
 */
interface RemoteDecoders<B : Any> {
    /** (width, height) of an encoded image without decoding pixels; null when unreadable. */
    fun imageSize(bytes: ByteArray): Pair<Int, Int>?

    /** Decodes an in-memory image; [orientation] is an EXIF orientation (1-8) to apply. */
    fun decodeImage(bytes: ByteArray, px: Int, orientation: Int = 1): B?

    /** Decodes a whole image staged in a private temp file (EXIF orientation applied by the platform). */
    fun decodeImageFile(file: File, px: Int): B?

    /** One representative frame, reading through [source] (ranged, capped). */
    fun videoFrame(source: BlockReader, px: Int): B?

    /** First page of a PDF staged in a private temp file. */
    fun pdfPage(file: File, px: Int): B?
}

/** Thumbnail target sizes: shorter edge [px] where possible, longer edge at most [MAX_ASPECT] × px. */
object RemoteThumbSizing {
    const val MAX_ASPECT = 3

    fun target(width: Int, height: Int, px: Int, upscale: Boolean = false): Pair<Int, Int> {
        require(width > 0 && height > 0 && px > 0)
        var scale = px.toDouble() / minOf(width, height)
        scale = minOf(scale, px.toDouble() * MAX_ASPECT / maxOf(width, height))
        if (!upscale) scale = minOf(scale, 1.0)
        return maxOf(1, (width * scale).roundToInt()) to maxOf(1, (height * scale).roundToInt())
    }
}

/** Private, short-lived staging files under cacheDir/thumbs-tmp. Remote bytes never outlive [use]. */
class PrivateTempFiles(val dir: File) {
    fun <T> use(block: (File) -> T): T {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("Cannot create the thumbnail staging folder")
        val file = File.createTempFile("thumb", ".tmp", dir)
        try {
            return block(file)
        } finally {
            file.delete()
        }
    }

    /** Deletes leftovers from a process that died mid-fetch (call once at start). */
    fun purge() {
        dir.listFiles()?.forEach { it.delete() }
    }

    companion object {
        fun under(cacheDir: File) = PrivateTempFiles(File(cacheDir, "thumbs-tmp"))
    }
}

/** Android implementation: ImageDecoder, MediaMetadataRetriever and PdfRenderer. Device-checked only. */
class AndroidRemoteDecoders : RemoteDecoders<Bitmap> {

    override fun imageSize(bytes: ByteArray): Pair<Int, Int>? = runCatching {
        var size: Pair<Int, Int>? = null
        val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
        // Throwing from the header listener stops before any pixels are decoded.
        runCatching {
            ImageDecoder.decodeBitmap(source) { _, info, _ ->
                size = info.size.width to info.size.height
                throw HeaderOnly
            }
        }
        size
    }.getOrNull()

    override fun decodeImage(bytes: ByteArray, px: Int, orientation: Int): Bitmap? =
        decode(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), px)?.let { oriented(it, orientation) }

    override fun decodeImageFile(file: File, px: Int): Bitmap? = decode(ImageDecoder.createSource(file), px)

    private fun decode(source: ImageDecoder.Source, px: Int): Bitmap? = try {
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val (w, h) = RemoteThumbSizing.target(info.size.width, info.size.height, px)
            decoder.setTargetSize(w, h)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.memorySizePolicy = ImageDecoder.MEMORY_POLICY_LOW_RAM
        }
    } catch (e: ImageDecoder.DecodeException) {
        null
    }

    private fun oriented(bitmap: Bitmap, orientation: Int): Bitmap {
        val m = Matrix()
        when (orientation) {
            2 -> m.setScale(-1f, 1f)
            3 -> m.setRotate(180f)
            4 -> m.setScale(1f, -1f)
            5 -> { m.setRotate(90f); m.postScale(-1f, 1f) }
            6 -> m.setRotate(90f)
            7 -> { m.setRotate(-90f); m.postScale(-1f, 1f) }
            8 -> m.setRotate(-90f)
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true).also {
            if (it !== bitmap) bitmap.recycle()
        }
    }

    override fun videoFrame(source: BlockReader, px: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(CappedMediaDataSource(source))
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            if (w == null || h == null || w <= 0 || h <= 0) return null
            val (tw, th) = RemoteThumbSizing.target(w, h, px)
            // A square box of the longer edge fits the frame whatever its rotation.
            val edge = maxOf(tw, th)
            return retriever.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, edge, edge)
        } catch (e: RuntimeException) {
            // setDataSource/getFrame report unreadable media as IllegalArgument/RuntimeException.
            return null
        } finally {
            runCatching { retriever.release() }
        }
    }

    override fun pdfPage(file: File, px: Int): Bitmap? {
        val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        try {
            val renderer = try { PdfRenderer(fd) } catch (e: SecurityException) { return null } // password protected
            renderer.use {
                if (it.pageCount < 1) return null
                it.openPage(0).use { page ->
                    if (page.width <= 0 || page.height <= 0) return null
                    val (w, h) = RemoteThumbSizing.target(page.width, page.height, px, upscale = true)
                    val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    return bitmap
                }
            }
        } finally {
            runCatching { fd.close() }
        }
    }

    private object HeaderOnly : RuntimeException(null, null, false, false)
}
