// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui.grid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ThumbStatusTest {
    @Test fun countsReadAsText() {
        assertEquals("1 thumbnail loading", ThumbStatus.loading(1))
        assertEquals("12 thumbnails loading", ThumbStatus.loading(12))
        assertEquals("1 thumbnail failed", ThumbStatus.failed(1))
        assertEquals("3 thumbnails failed", ThumbStatus.failed(3))
    }

    @Test fun nothingIsShownAtZero() {
        assertNull(ThumbStatus.loading(0))
        assertNull(ThumbStatus.failed(0))
    }
}
