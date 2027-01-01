// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.os.ParcelFileDescriptor
import dev.muntedcrocodile.filexplorer.thumbs.sources.AndroidThumbDecoders
import dev.muntedcrocodile.filexplorer.thumbs.sources.Sampling
import dev.muntedcrocodile.filexplorer.thumbs.sources.ThumbKind
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Platform decoders behind a seam so the remote pipeline is JVM-testable with fakes ([B] is the
 * bitmap type). Every decode obeys [Sampling]'s plan and pixel budget, as local decodes do.
 */
interface RemoteDecoders<B : Any> {
    /** (width, height) of an encoded image without decoding pixels; null when unreadable. */
    fun imageSize(bytes: ByteArray): Pair<Int, Int>?

    /** Decodes an in-memory image; [orientation] is an EXIF orientation (1-8) to apply. Null when it is broken. */
    fun decodeImage(bytes: ByteArray, px: Int, orientation: Int = 1): B?

    /**
     * Decodes an image or the first page of a PDF, staged in a private temp file. Null when there is none to show,
     * or for a broken image; throws for a broken PDF.
     */
    fun decodeFile(kind: ThumbKind, file: File, px: Int): B?

    /**
     * One representative frame, reading through [source] (ranged, capped). Null when there is none to show;
     * throws for media the platform cannot read, and possibly after a read that [source] refused.
     */
    fun videoFrame(source: BlockReader, px: Int): B?
}

/** What an EXIF orientation asks for: a clockwise turn, then a mirroring left to right. */
data class Orientation(val degrees: Int, val mirrored: Boolean) {
    companion object {
        /** [exif] is 1 to 8; anything else means upright. */
        fun of(exif: Int) = when (exif) {
            2 -> Orientation(0, true)
            3 -> Orientation(180, false)
            4 -> Orientation(180, true)
            5 -> Orientation(90, true)
            6 -> Orientation(90, false)
            7 -> Orientation(270, true)
            8 -> Orientation(270, false)
            else -> Orientation(0, false)
        }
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

    /** Deletes leftovers from a process that died mid-fetch (call once at start); spares files a fetch may be using now. */
    fun purge(olderThanMillis: Long = 10 * 60_000L) {
        val cutoff = System.currentTimeMillis() - olderThanMillis
        dir.listFiles()?.forEach { if (it.lastModified() < cutoff) it.delete() }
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
        Orientation.of(orientation).let { Sampling.turn(Sampling.decode(ByteBuffer.wrap(bytes), px), it.degrees, it.mirrored) }
    } catch (e: ImageDecoder.DecodeException) {
        null
    }

    override fun decodeFile(kind: ThumbKind, file: File, px: Int): Bitmap? = try {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { local.decode(kind, it.fileDescriptor, px) }
    } catch (e: ImageDecoder.DecodeException) {
        null
    }

    override fun videoFrame(source: BlockReader, px: Int): Bitmap? =
        AndroidThumbDecoders.videoFrame(px) { it.setDataSource(CappedMediaDataSource(source)) }

    private object HeaderOnly : RuntimeException(null, null, false, false)
}
