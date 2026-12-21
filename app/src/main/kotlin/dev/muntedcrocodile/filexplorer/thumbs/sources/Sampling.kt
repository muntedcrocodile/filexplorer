// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import java.io.FileDescriptor
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Size maths and input-agnostic decode helpers shared by the local, document and remote
 * sources. Output: the shorter edge is at least `px` (callers crop to fill) and the longer
 * edge is at most [MAX_RATIO] × `px` (a centred crop bounds extreme panoramas). The decoded
 * size itself is bounded by [pixelBudget], because decoders allocate the full target before
 * cropping: for sources more than 2 × [MAX_RATIO] times longer than wide, the shorter edge
 * gives way (drops below `px`) so a long strip can never become a decode bomb.
 */
object Sampling {
    const val MAX_RATIO = 4

    /** Most pixels any decode may allocate for a [px] request: 2 × [MAX_RATIO] × px². */
    fun pixelBudget(px: Int): Long = 2L * MAX_RATIO * px * px

    /** Scaled (decoded) size, then a centred crop inside it. All values are pixels of the scaled image. */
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
     * [allowUpscale] (vector content such as PDF pages). If that would decode more than
     * [pixelBudget] pixels the scale shrinks until it fits. The longer edge is then cropped
     * (centred) to at most [MAX_RATIO] × [px].
     */
    fun plan(width: Int, height: Int, px: Int, allowUpscale: Boolean = false): DecodePlan {
        require(px > 0) { "px must be positive" }
        require(width > 0 && height > 0) { "Source size must be positive" }
        val shorter = min(width, height)
        val longer = max(width, height)
        val area = width.toDouble() * height
        val budget = pixelBudget(px)
        var scale = if (shorter > px || (allowUpscale && shorter < px)) px.toDouble() / shorter else 1.0
        if (area * scale * scale > budget) scale = sqrt(budget / area)
        val scaledShorter = (shorter * scale).roundToLong().coerceIn(1L, px.toLong()).toInt()
        // Long math throughout: a 2^31 edge times a large px must not overflow. Rounding may not
        // push the decoded area over the budget.
        val scaledLonger = (longer * scale).roundToLong()
            .coerceAtLeast(scaledShorter.toLong())
            .coerceAtMost(budget / scaledShorter)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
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
     * Power-of-two subsampling for decoders that only sample (such as BitmapFactory): the
     * largest that keeps the shorter edge at least [px], raised further until the sampled
     * size fits [pixelBudget]. 1 for small sources.
     */
    fun sampleSize(width: Int, height: Int, px: Int): Int {
        require(px > 0) { "px must be positive" }
        require(width > 0 && height > 0) { "Source size must be positive" }
        val shorter = min(width, height)
        val budget = pixelBudget(px)
        var s = 1
        while (s < (1 shl 30) && shorter / (s * 2) >= px) s *= 2
        while (s < (1 shl 30) && ceilDiv(width, s) * ceilDiv(height, s) > budget) s *= 2
        return s
    }

    private fun ceilDiv(a: Int, b: Int): Long = (a.toLong() + b - 1) / b

    /** Decodes an image from an in-memory buffer (remote heads, embedded art) at size. */
    fun decode(buffer: ByteBuffer, px: Int): Bitmap = decode(ImageDecoder.createSource(buffer), px)

    /**
     * Decodes an image from an already-opened, already-verified descriptor at size. The decoder
     * gets its own dup of [fd]; nothing is re-opened by path.
     */
    fun decode(fd: FileDescriptor, px: Int): Bitmap = decode(fd, 0, AssetFileDescriptor.UNKNOWN_LENGTH, px)

    /** As [decode] for a slice of [fd] (a provider's asset descriptor may point into a larger file). */
    fun decode(fd: FileDescriptor, offset: Long, length: Long, px: Int): Bitmap = decode(
        ImageDecoder.createSource { AssetFileDescriptor(ParcelFileDescriptor.dup(fd), offset, length) },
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

    /** Rotates [bitmap] clockwise by [degrees] (a provider's EXTRA_ORIENTATION); recycles the input when it changes. */
    fun rotate(bitmap: Bitmap, degrees: Int): Bitmap {
        if (degrees % 360 == 0) return bitmap
        val m = Matrix().apply { postRotate(degrees.toFloat()) }
        val out = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true)
        if (out !== bitmap) bitmap.recycle()
        return out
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
