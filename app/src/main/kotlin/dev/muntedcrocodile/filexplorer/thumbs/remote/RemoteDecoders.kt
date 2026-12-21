// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.os.ParcelFileDescriptor
import dev.muntedcrocodile.filexplorer.thumbs.sources.AndroidThumbDecoders
import dev.muntedcrocodile.filexplorer.thumbs.sources.Sampling
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Platform decoders behind a seam so the remote pipeline is JVM-testable with fakes ([B] is the
 * bitmap type). Every decode obeys [Sampling]'s plan and pixel budget, as local decodes do.
 * Null = no preview.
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
        const val DIR = "thumbs-tmp"
        fun under(cacheDir: File) = PrivateTempFiles(File(cacheDir, DIR))
    }
}

/**
 * Android implementation. Staged files go through the local decoders ([AndroidThumbDecoders]);
 * in-memory images and video frames use [Sampling] directly. Device-checked only.
 */
class AndroidRemoteDecoders(context: Context) : RemoteDecoders<Bitmap> {
    private val local = AndroidThumbDecoders(context)

    override fun imageSize(bytes: ByteArray): Pair<Int, Int>? {
        var size: Pair<Int, Int>? = null
        // Throwing from the header listener stops before any pixels are allocated.
        runCatching {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { _, info, _ ->
                size = info.size.width to info.size.height
                throw HeaderOnly
            }
        }
        return size
    }

    override fun decodeImage(bytes: ByteArray, px: Int, orientation: Int): Bitmap? = try {
        oriented(Sampling.decode(ByteBuffer.wrap(bytes), px), orientation)
    } catch (e: ImageDecoder.DecodeException) {
        null
    }

    override fun decodeImageFile(file: File, px: Int): Bitmap? = try {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { local.image(it.fileDescriptor, px) }
    } catch (e: ImageDecoder.DecodeException) {
        null
    }

    override fun pdfPage(file: File, px: Int): Bitmap? =
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { local.pdf(it.fileDescriptor, px) }

    override fun videoFrame(source: BlockReader, px: Int): Bitmap? {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(CappedMediaDataSource(source))
            val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            // A square box of the planned longer edge fits the frame whichever way it is rotated.
            val box = videoBox(w, h, px)
            val params = MediaMetadataRetriever.BitmapParams().apply { preferredConfig = Bitmap.Config.RGB_565 }
            return r.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, box, box, params)
                ?.let { Sampling.fit(it, px) }
        } catch (e: RuntimeException) {
            // Unreadable media (or a read the BlockReader refused) surfaces as a RuntimeException.
            return null
        } finally {
            runCatching { r.release() }
        }
    }

    /** Applies an EXIF orientation the embedded thumbnail does not carry. Size-neutral. */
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

    private object HeaderOnly : RuntimeException(null, null, false, false)

    companion object {
        /**
         * Bounding square for a scaled video frame: the longer edge of [Sampling.plan], so the
         * aspect-preserving frame decodes within [Sampling.pixelBudget]; then [Sampling.fit] crops.
         */
        fun videoBox(width: Int?, height: Int?, px: Int): Int =
            if (width != null && height != null && width > 0 && height > 0) {
                Sampling.plan(width, height, px).let { maxOf(it.scaledWidth, it.scaledHeight) }
            } else {
                px * 2
            }
    }
}
