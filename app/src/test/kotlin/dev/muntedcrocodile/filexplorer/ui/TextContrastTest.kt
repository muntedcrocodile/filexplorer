// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.ui.graphics.Color
import dev.muntedcrocodile.filexplorer.terminal.TerminalTheme
import org.junit.Assert.assertEquals
import org.junit.Test

class TextContrastTest {
    private val everySurface = plainSurfaces + selectedSurfaces

    @Test fun textIsReadableOnEverySurfaceItIsUsedOn() {
        assertContrast(TEXT_CONTRAST, "fg", Fx.fg, everySurface)
        assertContrast(TEXT_CONTRAST, "muted", Fx.muted, everySurface)
        assertContrast(TEXT_CONTRAST, "accentText", Fx.accentText, everySurface)
        assertContrast(TEXT_CONTRAST, "focus", Fx.focus, everySurface)
        assertContrast(TEXT_CONTRAST, "warn", Fx.warn, everySurface)
        assertContrast(TEXT_CONTRAST, "dangerText", Fx.dangerText, plainSurfaces)
        assertContrast(TEXT_CONTRAST, "accentFg", Fx.accentFg, mapOf("focus" to Fx.focus, "warn" to Fx.warn))
    }

    @Test fun whiteTickIsVisibleOnTheAccentFill() =
        assertContrast(OUTLINE_CONTRAST, "white", Color.White, mapOf("accent" to Fx.accent, "primary" to fxColorScheme.primary))

    @Test fun materialUsesTheReadableShades() {
        assertContrast(TEXT_CONTRAST, "text button", fxColorScheme.primary, plainSurfaces)
        assertEquals(Fx.muted, fxColorScheme.onSurfaceVariant)
        assertEquals(Fx.dangerText, fxColorScheme.error)
    }

    @Test fun terminalFollowsTheApp() {
        assertEquals(Fx.muted, Color(TerminalTheme.MUTED))
        assertEquals(Fx.dangerText, Color(TerminalTheme.DANGER))
        val banner = over(Fx.dangerText.copy(alpha = 0.09f), Fx.bg)
        assertContrast(TEXT_CONTRAST, "danger", Fx.dangerText, mapOf("terminal banner" to banner))
    }
}
