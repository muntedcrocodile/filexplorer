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
            Jpeg.tiff(ifd0 = 26, afterIfd1 = 26), // the first directory has a thumbnail and points to itself
            Jpeg.tiff(ifd1 = 0x7FFF_FFFFL),
            Jpeg.tiff(thumbOffset = 0xFFFF_FFFFL),
            Jpeg.tiff(thumbOffset = 3),
            Jpeg.tiff(thumbLength = 0xFFFF_FFFFL), // huge: never allocated
            Jpeg.tiff(thumbLength = 2),
            Jpeg.tiff(thumbOffset = 57, thumbLength = 4), // inside the segment, but does not start with SOI
            Jpeg.tiff(thumbLength = Jpeg.THUMB.size + 100L), // runs past the APP1 segment
        )
        for ((i, tiff) in cases.withIndex()) assertEquals("case $i", Result.None, ExifThumbnail.find(headOf(Jpeg.file(tiff))))
    }

    @Test fun truncationAndCorruptionNeverThrow() {
        val file = Jpeg.file()
        for (n in 0..file.size.coerceAtMost(700)) {
            val r = ExifThumbnail.find(file.copyOf(n))
            // A cut inside the Exif block asks for a bounded number of bytes more.
            assertTrue("cut at $n: $r", r !is Result.NeedMore || r.size - n in 1..0x10000)
            if (r is Result.NeedMore) {
                assertArrayEquals("cut at $n", Jpeg.THUMB, (ExifThumbnail.find(file.copyOf(r.size), last = true) as Result.Found).jpeg)
            }
        }
        val random = Random(15)
        repeat(5000) {
            val bad = file.copyOf()
            repeat(1 + random.nextInt(6)) { bad[random.nextInt(minOf(bad.size, 600))] = random.nextInt(256).toByte() }
            when (val r = ExifThumbnail.find(bad)) {
                is Result.NeedMore -> assertTrue(r.size - bad.size in 1..0x10000)
                is Result.Found -> assertTrue(r.jpeg.size <= 0x10000)
                Result.None -> Unit
            }
        }
    }

    @Test fun aThumbnailAcrossTheHeadNeedsTheBytesUpToItsEnd() {
        // APP2 padding pushes APP1 to ~60 KB; the 8 KB thumbnail crosses the 64 KiB head.
        val thumb = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + bytes(8000) + byteArrayOf(0xFF.toByte(), 0xD9.toByte())
        val file = Jpeg.file(Jpeg.tiff(thumb = thumb), padding = 60_000)
        val start = file.indexOfSubsequence(thumb)
        assertTrue(start < head && start + thumb.size > head)
        assertEquals(Result.NeedMore(start + thumb.size), ExifThumbnail.find(headOf(file)))
        val found = ExifThumbnail.find(file.copyOf(start + thumb.size), last = true) as Result.Found
        assertArrayEquals(thumb, found.jpeg)
    }

    @Test fun structureBeyondTheHeadNeedsTheRestOfTheSegment() {
        val file = Jpeg.file(Jpeg.tiff(), padding = 65_490)
        val need = ExifThumbnail.find(headOf(file)) as Result.NeedMore
        assertEquals(file.indexOfSubsequence(Jpeg.THUMB) + Jpeg.THUMB.size, need.size) // the end of the segment
        assertArrayEquals(Jpeg.THUMB, (ExifThumbnail.find(file.copyOf(need.size), last = true) as Result.Found).jpeg)
    }

    @Test fun theSecondLookNeverAsksAgain() {
        val file = Jpeg.file(Jpeg.tiff(), padding = 65_490)
        assertEquals(Result.None, ExifThumbnail.find(file.copyOf(head + 10), last = true))
    }

    private fun ByteArray.indexOfSubsequence(sub: ByteArray): Int {
        outer@ for (i in 0..size - sub.size) {
            for (j in sub.indices) if (this[i + j] != sub[j]) continue@outer
            return i
        }
        return -1
    }
}
