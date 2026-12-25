// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.platform.app.InstrumentationRegistry
import dev.muntedcrocodile.filexplorer.test.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [ApkIcons] against a real APK: this test APK, whose resources hold small fixture icons. In the
 * debug-only test source set because it calls app internals, which the minified smoke app renames.
 */
class ApkIconsTest {
    private val context = InstrumentationRegistry.getInstrumentation().context

    private fun load(icon: Int, px: Int): Bitmap? =
        ApkIcons.load(context.packageManager, ApplicationInfo(context.applicationInfo).apply { this.icon = icon }, px)

    private fun colour(icon: Int, px: Int): Int = checkNotNull(load(icon, px)).getPixel(px / 2, px / 2)

    /** `icon_density` is red at xhdpi and blue at xxxhdpi: the colour shows which file was decoded. */
    @Test fun childrenDecodeAtTheDensityThatWasChecked() {
        for (icon in listOf(R.drawable.icon_density, R.drawable.icon_inset, R.drawable.icon_selector)) {
            assertEquals(Color.RED, colour(icon, 96)) // 320 dpi, whatever the device density is
            assertEquals(Color.BLUE, colour(icon, 192)) // 640 dpi
        }
    }

    @Test fun layersShareOneBudget() {
        assertNotNull(load(R.drawable.icon_layers_within, 96))
        assertNull(load(R.drawable.icon_layers_over, 96))
    }

    @Test fun anOversizedNodpiBitmapIsRefused() {
        assertNull(load(R.drawable.icon_huge, 96))
        assertNull(load(R.drawable.icon_inset_huge, 96))
    }

    @Test fun noIconMeansNoPreview() {
        assertNull(load(0, 96))
    }
}
