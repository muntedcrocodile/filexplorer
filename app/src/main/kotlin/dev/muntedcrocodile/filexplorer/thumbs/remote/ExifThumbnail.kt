// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

/**
 * Finds the JPEG thumbnail embedded in a JPEG's EXIF block from a bounded head read:
 * SOI -> APP1 "Exif\0\0" -> TIFF header (II/MM) -> IFD0 -> IFD1 JPEGInterchangeFormat/Length.
 *
 * The thumbnail must lie inside the APP1 segment (at most 64 KiB), so every allocation is
 * bounded by the segment size. Malformed input yields [Result.None]; no exception escapes.
 * At most one follow-up read: [find] may return [Result.NeedRange]; [complete] never does.
 */
object ExifThumbnail {
    /** First read: the file head. */
    const val HEAD_BYTES = 64 * 1024

    private const val MAX_SEGMENTS = 32
    private const val MAX_IFD_ENTRIES = 1024
    private const val TAG_JPEG_OFFSET = 0x0201
    private const val TAG_JPEG_LENGTH = 0x0202
    private const val TAG_ORIENTATION = 0x0112

    sealed interface Result {
        /**
         * The embedded JPEG (starts with SOI) and the main image's EXIF orientation (1-8, 1 when
         * absent), which the thumbnail itself does not carry.
         */
        class Found(val jpeg: ByteArray, val orientation: Int = 1) : Result

        /** Read file bytes [offset, offset + length) and pass them to [complete]. */
        data class NeedRange(val offset: Long, val length: Int) : Result

        /** No usable embedded thumbnail. */
        data object None : Result
    }

    /** Parses [head], the first bytes of the file. */
    fun find(head: ByteArray): Result = parse(View(head, 0, ByteArray(0)), allowFollowUp = true)

    /** Parses again with [extra], the bytes a previous [Result.NeedRange] asked for (read at [extraOffset]). */
    fun complete(head: ByteArray, extraOffset: Long, extra: ByteArray): Result {
        if (extraOffset < 0) return Result.None
        return parse(View(head, extraOffset, extra), allowFollowUp = false)
    }

    /** File bytes known so far: the head and at most one extra range. */
    private class View(val head: ByteArray, val extraOffset: Long, val extra: ByteArray) {
        fun u8(at: Long): Int {
            if (at < 0) throw Malformed
            if (at < head.size) return head[at.toInt()].toInt() and 0xff
            val rel = at - extraOffset
            if (rel >= 0 && rel < extra.size) return extra[rel.toInt()].toInt() and 0xff
            throw Missing
        }

        fun has(from: Long, length: Int): Boolean {
            for (at in from until from + length) {
                if (at < head.size) continue
                val rel = at - extraOffset
                if (rel < 0 || rel >= extra.size) return false
            }
            return true
        }

        fun copy(from: Long, length: Int) = ByteArray(length) { u8(from + it).toByte() }
    }

    /** Wanted bytes lie outside the view. */
    private object Missing : RuntimeException(null, null, false, false)

    /** Structure is invalid. */
    private object Malformed : RuntimeException(null, null, false, false)

    private fun parse(v: View, allowFollowUp: Boolean): Result = try {
        val app1 = findExifSegment(v) ?: return Result.None
        parseExif(v, app1.first, app1.second, allowFollowUp)
    } catch (e: RuntimeException) {
        Result.None
    }

    /** (TIFF header offset, APP1 segment end) of the first Exif APP1, or null. */
    private fun findExifSegment(v: View): Pair<Long, Long>? {
        if (v.u8(0) != 0xFF || v.u8(1) != 0xD8) return null
        var pos = 2L
        repeat(MAX_SEGMENTS) {
            if (v.u8(pos) != 0xFF) return null
            var p = pos + 1
            var marker = v.u8(p)
            while (marker == 0xFF) {
                p++
                if (p - pos > 16) return null
                marker = v.u8(p)
            }
            val lengthAt = p + 1
            when (marker) {
                0x01, 0xD8, in 0xD0..0xD7 -> { pos = lengthAt; return@repeat }
                0xDA, 0xD9 -> return null
            }
            val length = (v.u8(lengthAt) shl 8) or v.u8(lengthAt + 1)
            if (length < 2) return null
            val segEnd = lengthAt + length
            val payload = lengthAt + 2
            if (marker == 0xE1 && length >= 2 + 6 + 8 && isExifHeader(v, payload)) return (payload + 6) to segEnd
            pos = segEnd
        }
        return null
    }

    private fun isExifHeader(v: View, at: Long): Boolean {
        val sig = intArrayOf('E'.code, 'x'.code, 'i'.code, 'f'.code, 0, 0)
        return sig.indices.all { v.u8(at + it) == sig[it] }
    }

    private fun parseExif(v: View, tiff: Long, segEnd: Long, allowFollowUp: Boolean): Result {
        try {
            val little = when ((v.u8(tiff) shl 8) or v.u8(tiff + 1)) {
                0x4949 -> true
                0x4D4D -> false
                else -> return Result.None
            }
            fun u16(at: Long): Int = if (little) v.u8(at) or (v.u8(at + 1) shl 8) else (v.u8(at) shl 8) or v.u8(at + 1)
            fun u32(at: Long): Long = if (little) u16(at).toLong() or (u16(at + 2).toLong() shl 16)
                else (u16(at).toLong() shl 16) or u16(at + 2).toLong()
            // Offsets are relative to the TIFF header and must stay inside the APP1 segment.
            fun inside(rel: Long, length: Long) = rel >= 8 && tiff + rel + length <= segEnd

            if (u16(tiff + 2) != 42) return Result.None
            val ifd0 = u32(tiff + 4)
            if (!inside(ifd0, 2)) return Result.None
            val n0 = u16(tiff + ifd0)
            if (n0 == 0 || n0 > MAX_IFD_ENTRIES || !inside(ifd0, 2L + 12L * n0 + 4)) return Result.None
            var orientation = 1
            for (i in 0 until n0) {
                val e = tiff + ifd0 + 2 + 12L * i
                if (u16(e) == TAG_ORIENTATION && u16(e + 2) == 3 && u32(e + 4) == 1L) {
                    orientation = u16(e + 8).takeIf { it in 1..8 } ?: 1
                }
            }
            val ifd1 = u32(tiff + ifd0 + 2 + 12L * n0)
            if (ifd1 == 0L || ifd1 == ifd0 || !inside(ifd1, 2)) return Result.None
            val n1 = u16(tiff + ifd1)
            if (n1 == 0 || n1 > MAX_IFD_ENTRIES || !inside(ifd1, 2L + 12L * n1)) return Result.None
            var offset: Long? = null
            var length: Long? = null
            for (i in 0 until n1) {
                val e = tiff + ifd1 + 2 + 12L * i
                val tag = u16(e)
                if (tag != TAG_JPEG_OFFSET && tag != TAG_JPEG_LENGTH) continue
                val value = when (u16(e + 2)) {
                    3 -> u16(e + 8).toLong() // SHORT
                    4 -> u32(e + 8) // LONG
                    else -> continue
                }
                if (u32(e + 4) != 1L) continue
                if (tag == TAG_JPEG_OFFSET) offset = value else length = value
            }
            if (offset == null || length == null || length < 4 || !inside(offset, length)) return Result.None
            val start = tiff + offset
            val size = length.toInt()
            if (!v.has(start, size)) {
                if (!allowFollowUp) return Result.None
                val from = maxOf(start, v.head.size.toLong())
                return Result.NeedRange(from, (start + size - from).toInt())
            }
            val jpeg = v.copy(start, size)
            val soi = (jpeg[0].toInt() and 0xff) == 0xFF && (jpeg[1].toInt() and 0xff) == 0xD8
            return if (soi) Result.Found(jpeg, orientation) else Result.None
        } catch (e: RuntimeException) {
            // Structure ran past what we have: ask once for the rest of the APP1 segment.
            if (e !== Missing || !allowFollowUp) return Result.None
            val from = v.head.size.toLong()
            if (segEnd <= from || tiff >= segEnd) return Result.None
            return Result.NeedRange(from, (segEnd - from).toInt())
        }
    }
}
