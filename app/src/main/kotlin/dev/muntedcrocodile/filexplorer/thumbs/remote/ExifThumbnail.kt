// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Finds the JPEG thumbnail embedded in a JPEG's EXIF block from a bounded head read:
 * SOI -> APP1 "Exif\0\0" -> TIFF header (II/MM) -> IFD0 -> IFD1 JPEGInterchangeFormat/Length.
 *
 * The thumbnail must lie inside the APP1 segment (at most 64 KiB), so every allocation is
 * bounded by the segment size. Malformed input yields [Result.None]; no exception escapes.
 */
object ExifThumbnail {
    /** First read: the file head. */
    const val HEAD_BYTES = 64 * 1024

    private const val MAX_SEGMENTS = 32
    private const val MAX_IFD_ENTRIES = 1024
    private const val TAG_JPEG_OFFSET = 0x0201
    private const val TAG_JPEG_LENGTH = 0x0202
    private const val TAG_ORIENTATION = 0x0112
    private const val SHORT = 3
    private const val LONG = 4
    private const val SOI = 0xFFD8
    private val EXIF_HEADER = "Exif\u0000\u0000".toByteArray()

    sealed interface Result {
        /**
         * The embedded JPEG (starts with SOI) and the main image's EXIF orientation (1-8, 1 when
         * absent), which the thumbnail itself does not carry.
         */
        class Found(val jpeg: ByteArray, val orientation: Int = 1) : Result

        /** Look again, with the first [size] bytes of the file. */
        data class NeedMore(val size: Int) : Result

        /** No usable embedded thumbnail. */
        data object None : Result
    }

    /** Looks in [bytes], the start of the file. With [last] it never answers [Result.NeedMore]. */
    fun find(bytes: ByteArray, last: Boolean = false): Result {
        val exif = try { exifBlock(ByteBuffer.wrap(bytes)) } catch (_: IndexOutOfBoundsException) { null } ?: return Result.None
        val wanted = try {
            val (start, length) = exif.thumbnail() ?: return Result.None
            if (start + length <= bytes.size) {
                if (ByteBuffer.wrap(bytes).u16(start) != SOI) return Result.None
                return Result.Found(bytes.copyOfRange(start, start + length), exif.orientation())
            }
            start + length
        } catch (_: IndexOutOfBoundsException) {
            exif.end // the structure runs past what we have
        }
        return if (last || wanted <= bytes.size) Result.None else Result.NeedMore(wanted)
    }

    private fun ByteBuffer.u8(at: Int) = get(at).toInt() and 0xff
    private fun ByteBuffer.u16(at: Int) = getShort(at).toInt() and 0xffff

    /** The first Exif APP1, or null. */
    private fun exifBlock(file: ByteBuffer): ExifBlock? {
        if (file.u16(0) != SOI) return null
        var pos = 2
        repeat(MAX_SEGMENTS) {
            if (file.u8(pos) != 0xFF) return null
            var p = pos + 1
            while (file.u8(p) == 0xFF) if (++p - pos > 16) return null
            val marker = file.u8(p)
            val lengthAt = p + 1
            when (marker) {
                0x01, 0xD8, in 0xD0..0xD7 -> { pos = lengthAt; return@repeat }
                0xDA, 0xD9 -> return null
            }
            val length = file.u16(lengthAt)
            if (length < 2) return null
            val payload = lengthAt + 2
            pos = lengthAt + length
            if (marker == 0xE1 && length >= 2 + 6 + 8 && EXIF_HEADER.indices.all { file.get(payload + it) == EXIF_HEADER[it] }) {
                return ExifBlock(file.duplicate(), payload + EXIF_HEADER.size, pos)
            }
        }
        return null
    }

    /** The TIFF structure in [file] from [tiff] to [end]. Reading past the bytes at hand throws [IndexOutOfBoundsException]. */
    private class ExifBlock(private val file: ByteBuffer, private val tiff: Int, val end: Int) {
        private class Field(val type: Int, val value: Long)

        /** A directory's single numbers by tag, and the offset of the next directory. */
        private class Directory(val fields: Map<Int, Field>, val next: Long)

        private fun u32(at: Int) = file.getInt(at).toLong() and 0xffffffffL

        /** Offsets are relative to the TIFF header and must stay inside the APP1 segment. */
        private fun inside(offset: Long, length: Long) = offset >= 8 && tiff + offset + length <= end

        private fun directory(offset: Long, hasNext: Boolean): Directory? {
            if (!inside(offset, 2)) return null
            val at = tiff + offset.toInt()
            val count = file.u16(at)
            val next = at + 2 + 12 * count
            if (count !in 1..MAX_IFD_ENTRIES || !inside(offset, 2L + 12 * count + if (hasNext) 4 else 0)) return null
            val fields = HashMap<Int, Field>()
            for (entry in at + 2 until next step 12) {
                if (u32(entry + 4) != 1L) continue
                when (val type = file.u16(entry + 2)) {
                    SHORT -> fields[file.u16(entry)] = Field(type, file.u16(entry + 8).toLong())
                    LONG -> fields[file.u16(entry)] = Field(type, u32(entry + 8))
                }
            }
            // A directory that points to itself is damaged: it has no next one.
            return Directory(fields, if (hasNext) u32(next).takeIf { it != offset } ?: 0 else 0)
        }

        private fun first(): Directory? {
            file.order(when (file.order(ByteOrder.BIG_ENDIAN).u16(tiff)) {
                0x4949 -> ByteOrder.LITTLE_ENDIAN
                0x4D4D -> ByteOrder.BIG_ENDIAN
                else -> return null
            })
            return if (file.u16(tiff + 2) == 42) directory(u32(tiff + 4), hasNext = true) else null
        }

        fun orientation(): Int =
            first()?.fields?.get(TAG_ORIENTATION)?.takeIf { it.type == SHORT && it.value in 1..8 }?.value?.toInt() ?: 1

        /** Where the thumbnail starts in the file, and its length. Null when there is none. */
        fun thumbnail(): Pair<Int, Int>? {
            val second = directory(first()?.next ?: return null, hasNext = false) ?: return null
            val offset = second.fields[TAG_JPEG_OFFSET]?.value ?: return null
            val length = second.fields[TAG_JPEG_LENGTH]?.value ?: return null
            return if (length >= 4 && inside(offset, length)) (tiff + offset.toInt()) to length.toInt() else null
        }
    }
}
