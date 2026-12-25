// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import org.junit.Assert.assertTrue
import org.junit.Test

/** Compares the colours only. Nothing here shows that a control draws the lines. */
class FocusContrastTest {
    @Test fun focusOutlineIsVisibleOnEverySurface() =
        assertContrast(OUTLINE_CONTRAST, "focus outline", focusOutline, plainSurfaces + selectedSurfaces)

    @Test fun oneOfTheFocusLinesIsVisibleOnEveryFill() {
        val fills = plainSurfaces + selectedSurfaces + mapOf("chosen chip" to Fx.focus, "accent" to Fx.accent, "warn" to Fx.warn)
        for ((name, fill) in fills) {
            val best = maxOf(contrast(focusOutline, fill), contrast(focusInnerLine, fill))
            assertTrue("focus lines on $name reach only $best", best >= OUTLINE_CONTRAST)
        }
    }
}
