// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.ui.graphics.Color
import com.termux.terminal.TerminalColors
import dev.muntedcrocodile.filexplorer.terminal.TerminalTheme
import org.junit.Test

class CodeContrastTest {
    @Test fun editorCommentsAreReadable() =
        assertContrast(TEXT_CONTRAST, "comment", Fx.codeComment, mapOf("background" to Fx.bg, "current line" to Fx.panel))

    @Test fun terminalColoursAreReadable() {
        TerminalTheme.install()
        val background = mapOf("terminal" to Color(TerminalTheme.BG))
        // Colour 0 is black, which programs use as a background.
        for (i in 1..15) {
            assertContrast(TEXT_CONTRAST, "colour $i", Color(TerminalColors.COLOR_SCHEME.mDefaultColors[i]), background)
        }
    }
}
