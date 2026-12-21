// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min

class SamplingTest {
    private fun assertBounds(w: Int, h: Int, px: Int, allowUpscale: Boolean = false) {
        val p = Sampling.plan(w, h, px, allowUpscale)
        val shorter = min(p.cropWidth, p.cropHeight)
        val longer = max(p.cropWidth, p.cropHeight)
        // The decode allocation itself, not just the crop, stays inside the budget.
        assertTrue("$w x $h @ $px: decoded ${p.scaledWidth} x ${p.scaledHeight}",
            p.scaledWidth.toLong() * p.scaledHeight <= Sampling.pixelBudget(px))
        // Up to 2 x MAX_RATIO aspect the shorter edge still covers the tile.
        if (max(w, h).toLong() <= 2L * Sampling.MAX_RATIO * min(w, h)) {
            assertTrue("$w x $h @ $px: shorter $shorter", shorter >= min(px, min(w, h)))
        }
        assertTrue(shorter >= 1)
        assertTrue("$w x $h @ $px: longer $longer", longer <= Sampling.MAX_RATIO * px)
        assertTrue(p.cropLeft >= 0 && p.cropTop >= 0)
        assertTrue(p.cropLeft + p.cropWidth <= p.scaledWidth && p.cropTop + p.cropHeight <= p.scaledHeight)
    }

    @Test fun landscapePhotoScalesShorterEdgeToPx() {
        val p = Sampling.plan(4000, 3000, 256)
        assertEquals(Sampling.DecodePlan(341, 256, 0, 0, 341, 256), p)
        assertFalse(p.cropped)
    }

    @Test fun portraitPhotoScalesShorterEdgeToPx() {
        assertEquals(Sampling.DecodePlan(256, 455, 0, 0, 256, 455), Sampling.plan(2250, 4000, 256))
    }

    @Test fun panoramaIsCentreCroppedToFourTimesPx() {
        // 8:1 still decodes with the full shorter edge.
        assertEquals(Sampling.DecodePlan(2048, 256, 512, 0, 1024, 256), Sampling.plan(8000, 1000, 256))
        // Beyond 8:1 the decode budget shrinks the scale; the crop stays centred.
        assertEquals(Sampling.DecodePlan(3236, 162, 1106, 0, 1024, 162), Sampling.plan(10000, 500, 256))
        assertEquals(Sampling.DecodePlan(66, 1983, 0, 735, 66, 512), Sampling.plan(300, 9000, 128))
    }

    @Test fun decodeBombStripsStayInsideThePixelBudget() {
        // 64 x 1,000,000 PNG: decoding at full size would allocate 64 Mpx before cropping.
        val strip = Sampling.plan(64, 1_000_000, 256)
        assertEquals(Sampling.DecodePlan(6, 87381, 0, 43178, 6, 1024), strip)
        assertTrue(strip.scaledWidth.toLong() * strip.scaledHeight <= Sampling.pixelBudget(256))
        assertEquals(524_288L, Sampling.pixelBudget(256))
        assertEquals(Sampling.DecodePlan(23, 22795, 0, 10885, 23, 1024), Sampling.plan(1000, 1_000_000, 256))
        assertEquals(Sampling.DecodePlan(10000, 1, 4488, 0, 1024, 1), Sampling.plan(10000, 1, 256))
        assertEquals(Sampling.DecodePlan(1, 2048, 0, 992, 1, 64), Sampling.plan(1, Int.MAX_VALUE, 16))
    }

    @Test fun tinyImagesAreNotUpscaled() {
        assertEquals(Sampling.DecodePlan(16, 16, 0, 0, 16, 16), Sampling.plan(16, 16, 256))
    }

    @Test fun vectorContentMayUpscale() {
        assertEquals(Sampling.DecodePlan(256, 331, 0, 0, 256, 331), Sampling.plan(612, 792, 256, allowUpscale = true))
        assertEquals(Sampling.DecodePlan(256, 256, 0, 0, 256, 256), Sampling.plan(100, 100, 256, allowUpscale = true))
        assertEquals(Sampling.DecodePlan(100, 100, 0, 0, 100, 100), Sampling.plan(100, 100, 256))
    }

    @Test fun hugeImagesDoNotOverflow() {
        assertEquals(Sampling.DecodePlan(512, 512, 0, 0, 512, 512), Sampling.plan(Int.MAX_VALUE, Int.MAX_VALUE, 512))
        assertEquals(Sampling.DecodePlan(32, 1, 12, 0, 8, 1), Sampling.plan(Int.MAX_VALUE, 3, 2))
        assertBounds(100_000, 100_000, 1024)
    }

    @Test fun pxEdgeCases() {
        assertEquals(Sampling.DecodePlan(1, 1, 0, 0, 1, 1), Sampling.plan(1, 1, 1))
        assertEquals(Sampling.DecodePlan(4, 1, 0, 0, 4, 1), Sampling.plan(4000, 1000, 1))
        assertEquals(Sampling.DecodePlan(256, 256, 0, 0, 256, 256), Sampling.plan(256, 256, 256))
        assertThrows(IllegalArgumentException::class.java) { Sampling.plan(100, 100, 0) }
        assertThrows(IllegalArgumentException::class.java) { Sampling.plan(100, 100, -5) }
        assertThrows(IllegalArgumentException::class.java) { Sampling.plan(0, 100, 64) }
        assertThrows(IllegalArgumentException::class.java) { Sampling.plan(100, -1, 64) }
    }

    @Test fun boundsHoldAcrossShapes() {
        for (w in listOf(1, 7, 64, 255, 256, 257, 1000, 4032, 12000, 65535))
            for (h in listOf(1, 3, 100, 256, 3024, 9000, 40000))
                for (px in listOf(1, 48, 96, 256, 512)) {
                    assertBounds(w, h, px)
                    assertBounds(w, h, px, allowUpscale = true)
                }
    }

    @Test fun sampleSizeKeepsShorterEdgeAtLeastPx() {
        assertEquals(8, Sampling.sampleSize(4000, 3000, 256)) // 3000/8 = 375, /16 = 187
        assertEquals(1, Sampling.sampleSize(16, 16, 256))
        assertEquals(1, Sampling.sampleSize(256, 256, 256))
        assertEquals(2, Sampling.sampleSize(512, 512, 256))
        assertEquals(1, Sampling.sampleSize(511, 1000, 256))
        assertEquals(4, Sampling.sampleSize(511, 9000, 256)) // 4.6 Mpx is over budget
        assertEquals(1 shl 30, Sampling.sampleSize(Int.MAX_VALUE, Int.MAX_VALUE, 1))
        for (s in listOf(100, 999, 4096, 12345)) for (px in listOf(1, 50, 256)) {
            val n = Sampling.sampleSize(s, s * 2, px)
            assertTrue(s / n >= min(px, s))
            assertTrue(n == 1 || s / (n * 2) < px)
        }
        assertThrows(IllegalArgumentException::class.java) { Sampling.sampleSize(10, 10, 0) }
    }

    @Test fun sampleSizeAlsoRespectsThePixelBudget() {
        // Shorter edge 64 < px would sample by 1: 64 Mpx. The budget forces 16 (4 x 62,500).
        assertEquals(16, Sampling.sampleSize(64, 1_000_000, 256))
        for ((w, h) in listOf(64 to 1_000_000, 1000 to 1_000_000, 1 to Int.MAX_VALUE, 40000 to 40000)) {
            val s = Sampling.sampleSize(w, h, 256)
            val sampled = ((w + s - 1L) / s) * ((h + s - 1L) / s)
            assertTrue("$w x $h / $s", sampled <= Sampling.pixelBudget(256))
        }
    }
}
