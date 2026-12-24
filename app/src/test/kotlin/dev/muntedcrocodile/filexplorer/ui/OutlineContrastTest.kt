// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class OutlineContrastTest {
    @Test fun controlOutlinesAreVisible() = assertContrast(OUTLINE_CONTRAST, "outline", Fx.outline, plainSurfaces)

    @Test fun materialDrawsControlsWithTheOutline() = assertEquals(Fx.outline, fxColorScheme.outline)
}
