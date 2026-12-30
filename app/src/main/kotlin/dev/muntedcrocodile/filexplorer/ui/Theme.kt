// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.Typography
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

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
    /** The sign of the Linux shell. It has its own red, so that it does not look like an error. */
    val linux = Color(0xFFEE5A78)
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
    // Material draws text buttons and focused labels in primary, so it has to be readable as text.
    primary = Fx.accentText, onPrimary = Color.White, secondary = Fx.focus, onSecondary = Fx.accentFg,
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

/** The focus outline, and the line just inside it that shows where a control is filled with a colour like the outline. */
internal val focusOutline = Fx.focus
internal val focusInnerLine = Fx.bg

/** Material's ripple, plus an outline on the control that a keyboard or D-pad has focused. */
private object FocusIndication : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = FocusIndicationNode(interactionSource)
    override fun hashCode() = -1
    override fun equals(other: Any?) = other === this
}

private class FocusIndicationNode(source: InteractionSource) : DelegatingNode() {
    init {
        // Delegates draw in this order: the inner line lies on the fill but under the content, the outline on top.
        delegate(FocusInnerLineNode(source))
        delegate(ripple().create(source))
        delegate(FocusOutlineNode(source))
    }
}

private abstract class FocusLineNode(private val source: InteractionSource) :
    Modifier.Node(), DrawModifierNode, CompositionLocalConsumerModifierNode {
    private var focused = false

    override fun onAttach() {
        coroutineScope.launch {
            var count = 0
            source.interactions.collect { interaction ->
                when (interaction) {
                    is FocusInteraction.Focus -> count++
                    is FocusInteraction.Unfocus -> count--
                }
                if (focused != (count > 0)) {
                    focused = count > 0
                    invalidateDraw()
                }
            }
        }
    }

    /** A 2 dp line along the edges, [inset] line widths inside them. */
    protected fun ContentDrawScope.drawFocusLine(color: Color, inset: Int) {
        if (!focused || currentValueOf(LocalInputModeManager).inputMode == InputMode.Touch) return
        val width = 2.dp.toPx()
        val start = width * (inset + 0.5f)
        if (size.minDimension <= 2 * start) return
        drawRect(color, Offset(start, start), Size(size.width - 2 * start, size.height - 2 * start), style = Stroke(width))
    }
}

/** Leaves the content to the nodes after it. */
private class FocusInnerLineNode(source: InteractionSource) : FocusLineNode(source) {
    override fun ContentDrawScope.draw() = drawFocusLine(focusInnerLine, inset = 1)
}

private class FocusOutlineNode(source: InteractionSource) : FocusLineNode(source) {
    override fun ContentDrawScope.draw() {
        // The ripple node draws the content, and drawing it again would cover the ripple.
        // Without a ripple configuration there is no such node.
        if (currentValueOf(LocalRippleConfiguration) == null) drawContent()
        drawFocusLine(focusOutline, inset = 0)
    }
}

@Composable
fun FxTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = fxColorScheme, typography = typography) {
        // Inside MaterialTheme, which provides its own indication and selection colours.
        CompositionLocalProvider(
            LocalIndication provides FocusIndication,
            LocalTextSelectionColors provides TextSelectionColors(Fx.focus, Fx.selection),
            androidx.compose.material3.LocalContentColor provides Fx.fg,
            content = content,
        )
    }
}
