// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp

/** Ledger dark/green tokens from the approved Wrap reference. */
object Fx {
    val bg = Color(0xFF0F1418)
    val panel = Color(0xFF161D23)
    val panel2 = Color(0xFF1C242C)
    val fg = Color(0xFFE2E8EE)
    val muted = Color(0xFF83929E)
    val border = Color(0xFF28333D)
    /** Edges of unchecked and unfocused controls, 3:1 on [bg], [panel] and [panel2]. [border] is for dividers. */
    val outline = Color(0xFF576F85)
    val accent = Color(0xFF059669)
    /** [accent] as text, readable on every surface including the active tab. [accent] is for fills. */
    val accentText = Color(0xFF05A473)
    val accentFg = Color(0xFF04281C)
    val focus = Color(0xFF34D399)
    val warn = Color(0xFFF59E0B)
    val danger = Color(0xFFEF4444)
    /** [danger] as text, readable on [bg], [panel] and [panel2] but not on the [selection] tint. */
    val dangerText = Color(0xFFF05252)
    val selection = Color(0x24059669)
    val rowLine = Color(0x8C28333D)
    /** Comments in the code editor, on [bg] and, for the current line, on [panel]. */
    val codeComment = Color(0xFF768693)
    val mono = FontFamily.Monospace
}

internal val fxColorScheme = darkColorScheme(
    primary = Fx.accent, onPrimary = Color.White, secondary = Fx.focus, onSecondary = Fx.accentFg,
    background = Fx.bg, onBackground = Fx.fg, surface = Fx.panel, onSurface = Fx.fg,
    surfaceVariant = Fx.panel2, onSurfaceVariant = Fx.muted,
    outline = Fx.outline,
    surfaceContainer = Fx.panel, surfaceContainerHigh = Fx.panel2, surfaceContainerHighest = Fx.panel2,
    surfaceContainerLow = Fx.panel, surfaceContainerLowest = Fx.bg,
    error = Fx.dangerText,
)

private val typography = Typography().let { t ->
    val mono: (TextStyle) -> TextStyle = { it.copy(fontFamily = Fx.mono) }
    Typography(
        bodyLarge = mono(t.bodyLarge).copy(fontSize = 14.sp), bodyMedium = mono(t.bodyMedium).copy(fontSize = 12.sp),
        bodySmall = mono(t.bodySmall).copy(fontSize = 10.sp), labelLarge = mono(t.labelLarge).copy(fontSize = 12.sp),
        labelMedium = mono(t.labelMedium).copy(fontSize = 11.sp), labelSmall = mono(t.labelSmall).copy(fontSize = 9.sp),
        titleMedium = mono(t.titleMedium).copy(fontSize = 14.sp), titleSmall = mono(t.titleSmall).copy(fontSize = 12.sp),
        titleLarge = mono(t.titleLarge).copy(fontSize = 16.sp), headlineSmall = mono(t.headlineSmall).copy(fontSize = 18.sp),
    )
}

@Composable
fun FxTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = fxColorScheme, typography = typography) {
        CompositionLocalProvider(
            LocalTextSelectionColors provides TextSelectionColors(Fx.focus, Fx.selection),
            androidx.compose.material3.LocalContentColor provides Fx.fg,
            content = content,
        )
    }
}
