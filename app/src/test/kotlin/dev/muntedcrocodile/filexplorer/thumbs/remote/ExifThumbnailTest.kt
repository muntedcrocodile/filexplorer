// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.thumbs.remote.ExifThumbnail.Result
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ExifThumbnailTest {
    private val head = ExifThumbnail.HEAD_BYTES

    private fun headOf(file: ByteArray) = file.copyOf(minOf(file.size, head))

    @Test fun littleEndianThumbnailFound() {
        val r = ExifThumbnail.find(headOf(Jpeg.file(Jpeg.tiff(little = true, orientation = 6))))
        assertTrue(r is Result.Found)
        assertArrayEquals(Jpeg.THUMB, (r as Result.Found).jpeg)
        assertEquals(6, r.orientation)
    }

    @Test fun bigEndianThumbnailFound() {
        val r = ExifThumbnail.find(headOf(Jpeg.file(Jpeg.tiff(little = false, orientation = 3, lengthAsShort = true))))
        assertArrayEquals(Jpeg.THUMB, (r as Result.Found).jpeg)
        assertEquals(3, r.orientation)
    }

    @Test fun missingIfd1MeansNone() {
        assertEquals(Result.None, ExifThumbnail.find(headOf(Jpeg.file(Jpeg.tiff(withIfd1 = false)))))
    }

    @Test fun nonJpegAndNonExifMeanNone() {
        assertEquals(Result.None, ExifThumbnail.find(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())))
        assertEquals(Result.None, ExifThumbnail.find(ByteArray(0)))
        val noExif = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + Jpeg.segment(0xE0, "JFIF\u0000".toByteArray()) +
            byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0, 2) + bytes(100)
        assertEquals(Result.None, ExifThumbnail.find(noExif))
    }

    @Test fun malformedOffsetsMeanNone() {
        val cases = listOf(
            Jpeg.tiff(ifd0 = 0),
            Jpeg.tiff(ifd0 = 4),
            Jpeg.tiff(ifd0 = 0xFFFF_FFF0L),
            Jpeg.tiff(ifd1 = 8), // loops back to IFD0
            Jpeg.tiff(ifd1 = 0x7FFF_FFFFL),
            Jpeg.tiff(thumbOffset = 0xFFFF_FFFFL),
            Jpeg.tiff(thumbOffset = 3),
            Jpeg.tiff(thumbLength = 0xFFFF_FFFFL), // huge: never allocated
            Jpeg.tiff(thumbLength = 2),
            Jpeg.tiff(thumbOffset = 57), // does not start with SOI
            Jpeg.tiff(thumbLength = Jpeg.THUMB.size + 100L), // runs past the APP1 segment
        )
        for ((i, tiff) in cases.withIndex()) assertEquals("case $i", Result.None, ExifThumbnail.find(headOf(Jpeg.file(tiff))))
    }

    @Test fun truncationAndCorruptionNeverThrow() {
        val file = Jpeg.file()
        for (n in 0..file.size.coerceAtMost(700)) {
            val r = ExifThumbnail.find(file.copyOf(n))
            // A cut inside the Exif block asks for one bounded range, never before the cut.
            assertTrue("cut at $n: $r", r !is Result.NeedRange || r.offset >= n && r.length in 1..0x10000)
            if (r is Result.NeedRange) {
                val extra = file.copyOfRange(r.offset.toInt(), r.offset.toInt() + r.length)
                assertArrayEquals("cut at $n", Jpeg.THUMB, (ExifThumbnail.complete(file.copyOf(n), r.offset, extra) as Result.Found).jpeg)
            }
        }
        val random = Random(15)
        repeat(5000) {
            val bad = file.copyOf()
            repeat(1 + random.nextInt(6)) { bad[random.nextInt(minOf(bad.size, 600))] = random.nextInt(256).toByte() }
            when (val r = ExifThumbnail.find(bad)) {
                is Result.NeedRange -> assertTrue(r.offset >= 0 && r.length in 1..0x10000)
                is Result.Found -> assertTrue(r.jpeg.size <= 0x10000)
                Result.None -> Unit
            }
        }
    }

    @Test fun thumbnailBeyondTheHeadNeedsOneExactRange() {
        // APP2 padding pushes APP1 to ~60 KB; the 8 KB thumbnail crosses the 64 KiB head.
        val thumb = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + bytes(8000) + byteArrayOf(0xFF.toByte(), 0xD9.toByte())
        val file = Jpeg.file(Jpeg.tiff(thumb = thumb), padding = 60_000)
        val start = file.indexOfSubsequence(thumb)
        assertTrue(start < head && start + thumb.size > head)
        val need = ExifThumbnail.find(headOf(file)) as Result.NeedRange
        assertEquals(head.toLong(), need.offset)
        assertEquals(start + thumb.size - head, need.length)
        val extra = file.copyOfRange(need.offset.toInt(), need.offset.toInt() + need.length)
        val found = ExifThumbnail.complete(headOf(file), need.offset, extra) as Result.Found
        assertArrayEquals(thumb, found.jpeg)
    }

    @Test fun structureBeyondTheHeadNeedsTheRestOfTheSegment() {
        val file = Jpeg.file(Jpeg.tiff(), padding = 65_490)
        val need = ExifThumbnail.find(headOf(file)) as Result.NeedRange
        assertEquals(head.toLong(), need.offset)
        assertTrue(need.length in 1..0x10000)
        val extra = file.copyOfRange(head, head + need.length)
        assertArrayEquals(Jpeg.THUMB, (ExifThumbnail.complete(headOf(file), need.offset, extra) as Result.Found).jpeg)
    }

    @Test fun completeNeverAsksAgain() {
        val file = Jpeg.file(Jpeg.tiff(), padding = 65_490)
        assertEquals(Result.None, ExifThumbnail.complete(headOf(file), head.toLong(), ByteArray(10)))
        assertEquals(Result.None, ExifThumbnail.complete(headOf(file), -5, ByteArray(10)))
    }

    private fun ByteArray.indexOfSubsequence(sub: ByteArray): Int {
        outer@ for (i in 0..size - sub.size) {
            for (j in sub.indices) if (this[i + j] != sub[j]) continue@outer
            return i
        }
        return -1
    }
}
