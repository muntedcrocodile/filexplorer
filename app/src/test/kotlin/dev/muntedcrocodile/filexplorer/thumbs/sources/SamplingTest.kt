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
    private fun assertBounds(w: Int, h: Int, px: Int) {
        val p = Sampling.plan(w, h, px)
        val shorter = min(p.cropWidth, p.cropHeight)
        val longer = max(p.cropWidth, p.cropHeight)
        assertTrue("$w x $h @ $px: shorter $shorter", shorter >= min(px, min(w, h)))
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
        val p = Sampling.plan(10000, 500, 256)
        assertEquals(5120, p.scaledWidth)
        assertEquals(256, p.scaledHeight)
        assertEquals(1024, p.cropWidth)
        assertEquals(256, p.cropHeight)
        assertEquals((5120 - 1024) / 2, p.cropLeft)
        assertTrue(p.cropped)
        val tall = Sampling.plan(300, 9000, 128)
        assertEquals(512, tall.cropHeight)
        assertEquals(128, tall.cropWidth)
        assertEquals((3840 - 512) / 2, tall.cropTop)
    }

    @Test fun tinyImagesAreNotUpscaled() {
        assertEquals(Sampling.DecodePlan(16, 16, 0, 0, 16, 16), Sampling.plan(16, 16, 256))
        // ...but a tiny, extremely long strip is still bounded.
        val strip = Sampling.plan(10000, 1, 256)
        assertEquals(1, strip.cropHeight)
        assertEquals(1024, strip.cropWidth)
    }

    @Test fun vectorContentMayUpscale() {
        assertEquals(Sampling.DecodePlan(256, 331, 0, 0, 256, 331), Sampling.plan(612, 792, 256, allowUpscale = true))
        assertEquals(Sampling.DecodePlan(256, 256, 0, 0, 256, 256), Sampling.plan(100, 100, 256, allowUpscale = true))
        assertEquals(Sampling.DecodePlan(100, 100, 0, 0, 100, 100), Sampling.plan(100, 100, 256))
    }

    @Test fun hugeImagesDoNotOverflow() {
        assertEquals(Sampling.DecodePlan(512, 512, 0, 0, 512, 512), Sampling.plan(Int.MAX_VALUE, Int.MAX_VALUE, 512))
        val p = Sampling.plan(Int.MAX_VALUE, 3, 2)
        assertEquals(8, p.cropWidth)
        assertEquals(2, p.cropHeight)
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
                for (px in listOf(1, 48, 96, 256, 512)) assertBounds(w, h, px)
    }

    @Test fun sampleSizeKeepsShorterEdgeAtLeastPx() {
        assertEquals(8, Sampling.sampleSize(4000, 3000, 256)) // 3000/8 = 375, /16 = 187
        assertEquals(1, Sampling.sampleSize(16, 16, 256))
        assertEquals(1, Sampling.sampleSize(256, 256, 256))
        assertEquals(2, Sampling.sampleSize(512, 512, 256))
        assertEquals(1, Sampling.sampleSize(511, 9000, 256))
        assertEquals(1 shl 30, Sampling.sampleSize(Int.MAX_VALUE, Int.MAX_VALUE, 1))
        for (s in listOf(100, 999, 4096, 12345)) for (px in listOf(1, 50, 256)) {
            val n = Sampling.sampleSize(s, s * 2, px)
            assertTrue(s / n >= min(px, s))
            assertTrue(n == 1 || s / (n * 2) < px)
        }
        assertThrows(IllegalArgumentException::class.java) { Sampling.sampleSize(10, 10, 0) }
    }
}
