// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import com.termux.terminal.TerminalColors
import java.util.Properties

/** FileXplorer "Ledger" design tokens used by the terminal views. */
object TerminalTheme {
    const val BG = 0xFF0F1418.toInt()
    const val PANEL = 0xFF161D23.toInt()
    const val PANEL2 = 0xFF1C242C.toInt()
    const val FG = 0xFFE2E8EE.toInt()
    const val MUTED = 0xFF83929E.toInt()
    const val BORDER = 0xFF28333D.toInt()
    const val ACCENT = 0xFF059669.toInt()
    const val ACCENT_TEXT = 0xFF05A473.toInt()
    const val FOCUS = 0xFF34D399.toInt()
    const val WARN = 0xFFF59E0B.toInt()
    /** Used for text only, so it matches the app's `Fx.dangerText`. */
    const val DANGER = 0xFFF05252.toInt()
    /** Selected-key fill (accent at low alpha over the panel). */
    const val SELECTED = 0x33059669
    // The xterm shades that are too dark on BG, lightened. Black stays: programs use it as a background.
    // Red and magenta backgrounds occur too. Light text on them loses contrast (white on red 4.6 to 3.3), because
    // no red reaches 4.5:1 both on BG and under the default text. Coloured text is far more common.
    const val ANSI_RED = "#fb0000"
    const val ANSI_MAGENTA = "#dd00dd"
    const val ANSI_BRIGHT_BLUE = "#6a6aff"

    @Volatile private var installed = false

    /** Sets the emulator's default palette (programs may still change colours via OSC). */
    @Synchronized
    fun install() {
        if (installed) return
        TerminalColors.COLOR_SCHEME.updateWith(Properties().apply {
            setProperty("background", "#0f1418")
            setProperty("foreground", "#e2e8ee")
            setProperty("cursor", "#34d399")
            setProperty("color1", ANSI_RED)
            setProperty("color5", ANSI_MAGENTA)
            setProperty("color12", ANSI_BRIGHT_BLUE)
        })
        installed = true
    }
}
