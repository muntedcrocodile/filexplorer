// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.OutputStream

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

    /** Decodes the first [length] of [bytes], as [encode] wrote them; null (or a throw) means corrupt. */
    fun decode(bytes: ByteArray, length: Int, extension: String): Bitmap?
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

    override fun decode(bytes: ByteArray, length: Int, extension: String): Bitmap? {
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = if (extension == OPAQUE) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, length, options)
    }
}
