// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile

/**
 * Seam between the thumbnail caches and the platform bitmap APIs, so the caches are
 * testable on the JVM with fakes.
 */
interface ThumbCodec {
    /** Bytes the bitmap occupies in memory (`Bitmap.allocationByteCount`). */
    fun byteCount(bitmap: Bitmap): Int

    /** Disk extension for [bitmap]: lossy for opaque content, lossless when it has alpha. */
    fun extensionFor(bitmap: Bitmap): String

    /** Every extension [extensionFor] can return. */
    val extensions: List<String>

    /** Encodes [bitmap] as [extension]; false when the platform refuses. */
    fun encode(bitmap: Bitmap, extension: String, out: OutputStream): Boolean

    /** Decodes a cache file; null (or a throw) means the file is corrupt. */
    fun decode(file: File, extension: String): Bitmap?
}

/** Platform codec: WebP-lossy for opaque thumbnails, PNG when alpha matters (APK icons). */
object AndroidThumbCodec : ThumbCodec {
    private const val OPAQUE = "webp"
    private const val ALPHA = "png"
    private const val LOSSY_QUALITY = 80

    override val extensions = listOf(OPAQUE, ALPHA)

    override fun byteCount(bitmap: Bitmap): Int = bitmap.allocationByteCount

    override fun extensionFor(bitmap: Bitmap): String = if (bitmap.hasAlpha()) ALPHA else OPAQUE

    override fun encode(bitmap: Bitmap, extension: String, out: OutputStream): Boolean {
        val software = if (bitmap.config == Bitmap.Config.HARDWARE) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return false
        } else bitmap
        return if (extension == ALPHA) software.compress(Bitmap.CompressFormat.PNG, 100, out)
        else software.compress(Bitmap.CompressFormat.WEBP_LOSSY, LOSSY_QUALITY, out)
    }

    override fun decode(file: File, extension: String): Bitmap? {
        // A file cut short by power loss would decode "successfully" with blank rows.
        if (!EncodedImages.isComplete(file, extension)) return null
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = if (extension == OPAQUE) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(file.path, options)
    }
}

/**
 * Cheap completeness check for cache files, instead of an fsync per write: a WebP's RIFF size
 * must cover the whole file and a PNG must end with its IEND chunk.
 */
object EncodedImages {
    private val PNG_END = byteArrayOf(0, 0, 0, 0, 'I'.code.toByte(), 'E'.code.toByte(), 'N'.code.toByte(), 'D'.code.toByte(), 0xAE.toByte(), 0x42, 0x60, 0x82.toByte())

    fun isComplete(file: File, extension: String): Boolean = try {
        RandomAccessFile(file, "r").use { raf ->
            val length = raf.length()
            if (length < 12) return false
            val head = ByteArray(12).also { raf.readFully(it) }
            raf.seek(length - 12)
            val tail = ByteArray(12).also { raf.readFully(it) }
            isComplete(head, tail, length, extension)
        }
    } catch (_: Exception) {
        false
    }

    /** [head] and [tail] are the first and last 12 bytes of a file of [length] bytes. */
    fun isComplete(head: ByteArray, tail: ByteArray, length: Long, extension: String): Boolean = when (extension) {
        "webp" -> String(head, 0, 4, Charsets.ISO_8859_1) == "RIFF" &&
            String(head, 8, 4, Charsets.ISO_8859_1) == "WEBP" &&
            littleEndianInt(head, 4) + 8 == length
        "png" -> tail.contentEquals(PNG_END)
        else -> false
    }

    private fun littleEndianInt(bytes: ByteArray, at: Int): Long =
        (0 until 4).fold(0L) { acc, i -> acc or ((bytes[at + i].toLong() and 0xFF) shl (8 * i)) }
}
