// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import java.io.FileDescriptor
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Size maths and input-agnostic decode helpers shared by the local, document and remote
 * sources. Output: the shorter edge is at least `px` (callers crop to fill) and the longer
 * edge is at most [MAX_RATIO] × `px` (a centred crop bounds extreme panoramas).
 */
object Sampling {
    const val MAX_RATIO = 4

    /** Scaled size, then a centred crop inside it. All values are pixels of the scaled image. */
    data class DecodePlan(
        val scaledWidth: Int,
        val scaledHeight: Int,
        val cropLeft: Int,
        val cropTop: Int,
        val cropWidth: Int,
        val cropHeight: Int,
    ) {
        val cropped get() = cropWidth != scaledWidth || cropHeight != scaledHeight
    }

    /**
     * Plans a decode of a [width] × [height] source for a [px] request. Sources whose shorter
     * edge exceeds [px] are scaled down so it equals [px]; smaller ones keep their size unless
     * [allowUpscale] (vector content such as PDF pages). The longer edge is then cropped
     * (centred) to at most [MAX_RATIO] × [px].
     */
    fun plan(width: Int, height: Int, px: Int, allowUpscale: Boolean = false): DecodePlan {
        require(px > 0) { "px must be positive" }
        require(width > 0 && height > 0) { "Source size must be positive" }
        val shorter = min(width, height)
        val longer = max(width, height)
        val scaledShorter: Int
        val scaledLonger: Int
        if (shorter > px || (allowUpscale && shorter < px)) {
            scaledShorter = px
            // Long math: a 100k-pixel edge times a large px must not overflow.
            scaledLonger = max(px.toLong(), (longer.toLong() * px / shorter.toDouble()).roundToLong())
                .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        } else {
            scaledShorter = shorter
            scaledLonger = longer
        }
        val cap = (px.toLong() * MAX_RATIO).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val keptLonger = min(scaledLonger, cap)
        val offset = (scaledLonger - keptLonger) / 2
        val landscape = width >= height
        return if (landscape) {
            DecodePlan(scaledLonger, scaledShorter, offset, 0, keptLonger, scaledShorter)
        } else {
            DecodePlan(scaledShorter, scaledLonger, 0, offset, scaledShorter, keptLonger)
        }
    }

    /**
     * Largest power-of-two subsampling that keeps the shorter edge at least [px]
     * (for decoders that only sample, such as BitmapFactory). 1 for sources at or below [px].
     */
    fun sampleSize(width: Int, height: Int, px: Int): Int {
        require(px > 0) { "px must be positive" }
        require(width > 0 && height > 0) { "Source size must be positive" }
        val shorter = min(width, height)
        var s = 1
        while (s < (1 shl 30) && shorter / (s * 2) >= px) s *= 2
        return s
    }

    /** Decodes an image from an in-memory buffer (remote heads, embedded art) at size. */
    fun decode(buffer: ByteBuffer, px: Int): Bitmap = decode(ImageDecoder.createSource(buffer), px)

    /**
     * Decodes an image from an already-opened, already-verified descriptor at size. The decoder
     * gets its own dup of [fd]; nothing is re-opened by path.
     */
    fun decode(fd: FileDescriptor, px: Int): Bitmap = decode(
        ImageDecoder.createSource { AssetFileDescriptor(ParcelFileDescriptor.dup(fd), 0, AssetFileDescriptor.UNKNOWN_LENGTH) },
        px,
    )

    /** Decodes [source] with target size, centred crop, software allocation and RGB_565 for opaque images. */
    fun decode(source: ImageDecoder.Source, px: Int): Bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val p = plan(info.size.width, info.size.height, px)
        decoder.setTargetSize(p.scaledWidth, p.scaledHeight)
        if (p.cropped) decoder.crop = Rect(p.cropLeft, p.cropTop, p.cropLeft + p.cropWidth, p.cropTop + p.cropHeight)
        // Software so the cache can encode and the UI can crop; LOW_RAM picks RGB_565 for opaque images.
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.memorySizePolicy = ImageDecoder.MEMORY_POLICY_LOW_RAM
        decoder.isMutableRequired = false
    }

    /**
     * Brings an already-decoded bitmap (provider thumbnail, video frame) within the bounds:
     * scales down and crops per [plan]. Returns [bitmap] itself when it already fits;
     * otherwise recycles it.
     */
    fun fit(bitmap: Bitmap, px: Int): Bitmap {
        val p = plan(bitmap.width, bitmap.height, px)
        if (!p.cropped && p.scaledWidth == bitmap.width && p.scaledHeight == bitmap.height) return bitmap
        val scaled = if (p.scaledWidth == bitmap.width && p.scaledHeight == bitmap.height) bitmap
        else Bitmap.createScaledBitmap(bitmap, p.scaledWidth, p.scaledHeight, true)
        val out = if (p.cropped) Bitmap.createBitmap(scaled, p.cropLeft, p.cropTop, p.cropWidth, p.cropHeight) else scaled
        if (scaled !== bitmap && scaled !== out) scaled.recycle()
        if (bitmap !== out) bitmap.recycle()
        return out
    }
}
