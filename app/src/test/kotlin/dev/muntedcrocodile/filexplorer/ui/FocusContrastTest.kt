// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import org.junit.Test

class FocusContrastTest {
    @Test fun focusOutlineIsVisibleOnEverySurface() =
        assertContrast(OUTLINE_CONTRAST, "focus outline", Fx.focus, plainSurfaces + selectedSurfaces)
}
