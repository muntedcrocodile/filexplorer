// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteDecodeBudgetTest {
    private val budget = dev.muntedcrocodile.filexplorer.thumbs.sources.Sampling::pixelBudget
    private fun box(w: Int?, h: Int?, px: Int) = dev.muntedcrocodile.filexplorer.thumbs.sources.AndroidThumbDecoders.videoBox(w, h, px)

    @Test fun videoFramesDecodeWithinTheSharedPixelBudgetWhateverTheMetadataSays() {
        val sizes = listOf(3840 to 2160, 1080 to 1920, 100 to 100, 20_000 to 200, 200 to 20_000, 1 to 1,
            1 to 100_000, 65_535 to 1, Int.MAX_VALUE to 1, 1 to Int.MAX_VALUE)
        for (px in listOf(1, 48, 128, 256, 270, 512, 4096)) {
            for ((w, h) in sizes) {
                val b = box(w, h, px).toLong()
                // Any aspect-preserving fit of the real frame into b×b has area ≤ b².
                assertTrue("$w×$h@$px", b * b <= budget(px))
                assertTrue(b >= 1)
            }
            assertTrue(box(null, 10, px).toLong().let { it * it } <= budget(px))
        }
        // Honest metadata still gets the planned size.
        val p = dev.muntedcrocodile.filexplorer.thumbs.sources.Sampling.plan(3840, 2160, 256)
        assertEquals(maxOf(p.scaledWidth, p.scaledHeight), box(3840, 2160, 256))
        assertEquals(724, box(1, 100_000, 256)) // floor(sqrt(8 * 256²))
    }
}
