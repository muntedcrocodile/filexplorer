// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import android.util.TypedValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class IconGuardTest {
    @Test fun densityTracksPxWithinLdpiToXxxhdpi() {
        assertEquals(320, IconGuard.density(96)) // 48 dp at xhdpi = 96 px
        assertEquals(480, IconGuard.density(144))
        assertEquals(640, IconGuard.density(192))
        assertEquals(640, IconGuard.density(256)) // capped at xxxhdpi
        assertEquals(120, IconGuard.density(1)) // floored at ldpi
        assertEquals(640, IconGuard.density(Int.MAX_VALUE))
        assertThrows(IllegalArgumentException::class.java) { IconGuard.density(0) }
    }

    @Test fun budgetHasAFloorAndGrowsWithPx() {
        assertEquals(IconGuard.PIXEL_FLOOR, IconGuard.budget(48))
        assertEquals(IconGuard.PIXEL_FLOOR, IconGuard.budget(256))
        assertEquals(Sampling.pixelBudget(512), IconGuard.budget(512))
    }

    @Test fun densityScalingMatchesTheFramework() {
        assertEquals(96L, IconGuard.scaledEdge(192, 640, 320))
        assertEquals(432L, IconGuard.scaledEdge(108, 160, 640))
        assertEquals(432L, IconGuard.scaledEdge(108, TypedValue.DENSITY_DEFAULT, 640)) // unspecified = mdpi
        assertEquals(30_000L, IconGuard.scaledEdge(30_000, TypedValue.DENSITY_NONE, 120)) // nodpi never scales
        assertEquals(37L, IconGuard.scaledEdge(55, 480, 320)) // rounds half up
        assertEquals((Int.MAX_VALUE.toLong() * 640 + 60) / 120, IconGuard.scaledEdge(Int.MAX_VALUE, 120, 640)) // no overflow
    }

    @Test fun ordinaryIconsFit() {
        for (px in listOf(48, 96, 256, 512)) {
            assertTrue(IconGuard.fits(192, 192, 640, px)) // legacy xxxhdpi launcher icon
            assertTrue(IconGuard.fits(432, 432, 640, px)) // adaptive layer at xxxhdpi
            assertTrue(IconGuard.fits(108, 108, 160, px)) // adaptive layer at mdpi, scaled up
            assertTrue(IconGuard.fits(512, 512, TypedValue.DENSITY_NONE, px)) // nodpi Play-store size
        }
    }

    @Test fun hostileIconsDoNotFit() {
        // Huge nodpi bitmap: never scaled down, far over budget.
        assertFalse(IconGuard.fits(30_000, 30_000, TypedValue.DENSITY_NONE, 96))
        // Modest raw size declared ldpi, scaled 5.3x up at xxxhdpi: 3,200 x 3,200 decoded.
        assertFalse(IconGuard.fits(600, 600, 120, 256))
        // Over the raw cap even though density scaling would shrink it.
        assertFalse(IconGuard.fits(8000, 8000, 640, 48))
        // Extreme strip within the raw cap but over budget after scaling.
        assertFalse(IconGuard.fits(4, 4_000_000, TypedValue.DENSITY_NONE, 96))
        // Unreadable headers.
        assertFalse(IconGuard.fits(-1, -1, 640, 96))
        assertFalse(IconGuard.fits(0, 100, 640, 96))
    }

    @Test fun boundaryIsInclusive() {
        // 1024 x 1024 nodpi is exactly the floor budget.
        assertTrue(IconGuard.fits(1024, 1024, TypedValue.DENSITY_NONE, 96))
        assertFalse(IconGuard.fits(1025, 1024, TypedValue.DENSITY_NONE, 96))
        // Raw cap: 4096 x 4096 is allowed by the raw check, then judged after scaling.
        assertTrue(IconGuard.fits(4096, 4096, 640, 1)) // scaled to 768 x 768 at ldpi
        assertFalse(IconGuard.fits(4097, 4096, 640, 1))
    }
}
