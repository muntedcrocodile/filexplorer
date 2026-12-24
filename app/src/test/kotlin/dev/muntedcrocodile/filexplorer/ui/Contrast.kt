// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import kotlin.math.pow
import kotlin.math.roundToInt
import org.junit.Assert.assertTrue

internal const val TEXT_CONTRAST = 4.5
internal const val OUTLINE_CONTRAST = 3.0

private fun channels(argb: Int): List<Int> = listOf((argb shr 16) and 0xff, (argb shr 8) and 0xff, argb and 0xff)

/** [top] blended over an opaque [base], as the screen shows it. */
internal fun over(top: Color, base: Color): Color {
    val alpha = (top.toArgb() ushr 24) / 255.0
    val (r, g, b) = channels(top.toArgb()).zip(channels(base.toArgb())) { t, u -> (t * alpha + u * (1 - alpha)).roundToInt() }
    return Color(r, g, b)
}

private fun luminance(color: Color): Double {
    val (r, g, b) = channels(color.toArgb()).map { channel ->
        val s = channel / 255.0
        if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
    }
    return 0.2126 * r + 0.7152 * g + 0.0722 * b
}

/** WCAG 2 contrast ratio of two opaque colours. */
internal fun contrast(a: Color, b: Color): Double {
    val (dark, light) = listOf(luminance(a), luminance(b)).sorted()
    return (light + 0.05) / (dark + 0.05)
}

internal fun assertContrast(minimum: Double, name: String, color: Color, surfaces: Map<String, Color>) {
    surfaces.forEach { (surface, base) ->
        val ratio = contrast(color, base)
        assertTrue("$name on $surface is $ratio, needs $minimum", ratio >= minimum)
    }
}

/** The surfaces the app draws on. The selection tint covers list rows on `bg` and the active tab on `panel`. */
internal val plainSurfaces = mapOf("bg" to Fx.bg, "panel" to Fx.panel, "panel2" to Fx.panel2)
internal val selectedSurfaces = mapOf(
    "selected row" to over(Fx.selection, Fx.bg),
    "active tab" to over(Fx.selection, Fx.panel),
)
