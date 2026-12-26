// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties

/** Set inside a dialog that scrolls as a whole. [list] is the most height for a list with a scroll of its own. */
internal class ScrollingDialog(private val scroll: ScrollState, val list: Dp) {
    /** For a new question in the same dialog. Its buttons must not be on screen before its text was, also during a drag. */
    suspend fun toTop() = scroll.scroll(MutatePriority.PreventUserInput) { scrollBy(-scroll.value.toFloat()) }
}

internal val LocalScrollingDialog = compositionLocalOf<ScrollingDialog?> { null }

/**
 * Whether a title and two rows of buttons would leave the text between them too little room to read
 * or scroll it, as in landscape at a large font size.
 */
internal fun lowForText(windowHeight: Dp, fontScale: Float): Boolean = windowHeight < 300.dp * fontScale

/** Under half of what a low window shows, so that there is always something beside the list to drag the dialog by. */
internal fun listHeight(windowHeight: Dp): Dp = windowHeight * 0.35f

/**
 * The frame of every dialog. It is Material's [AlertDialog], but in a window that is too low for the text
 * size, the title, the text and the buttons scroll together. The buttons then come after everything they are
 * about. Inside [text], use [dialogScroll] and [dialogList] instead of a scroll or a list height of your own.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun AppDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    shape: Shape = AlertDialogDefaults.shape,
    containerColor: Color = AlertDialogDefaults.containerColor,
    properties: DialogProperties = DialogProperties(),
) {
    val density = LocalDensity.current
    val height = with(density) { LocalWindowInfo.current.containerSize.height.toDp() }
    if (!lowForText(height, density.fontScale)) {
        CompositionLocalProvider(LocalScrollingDialog provides null) {
            AlertDialog(onDismissRequest, confirmButton, dismissButton = dismissButton, title = title, text = text, shape = shape,
                containerColor = containerColor, properties = properties)
        }
        return
    }
    BasicAlertDialog(onDismissRequest, properties = properties) {
        val scroll = rememberScrollState()
        CompositionLocalProvider(LocalScrollingDialog provides ScrollingDialog(scroll, listHeight(height))) {
            Surface(shape = shape, color = containerColor, tonalElevation = AlertDialogDefaults.TonalElevation) {
                Column(Modifier.verticalScroll(scroll).padding(horizontal = 24.dp, vertical = 16.dp)) {
                    title?.let { Part(AlertDialogDefaults.titleContentColor, MaterialTheme.typography.headlineSmall, 8.dp, it) }
                    text?.let { Part(AlertDialogDefaults.textContentColor, MaterialTheme.typography.bodyMedium, 12.dp, it) }
                    Part(MaterialTheme.colorScheme.primary, MaterialTheme.typography.labelLarge, 0.dp) {
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                            dismissButton?.invoke()
                            confirmButton()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Part(color: Color, style: TextStyle, below: Dp, content: @Composable () -> Unit) =
    CompositionLocalProvider(LocalContentColor provides color) {
        ProvideTextStyle(style) { Box(Modifier.padding(bottom = below)) { content() } }
    }

/** Lets the text of an [AppDialog] scroll, unless the whole dialog does. */
@Composable
internal fun Modifier.dialogScroll(): Modifier = if (LocalScrollingDialog.current != null) this else verticalScroll(rememberScrollState())

/** The height of a lazy list in an [AppDialog]: at most [max], and less when the whole dialog scrolls. */
@Composable
internal fun Modifier.dialogList(max: Dp = Dp.Infinity): Modifier = heightIn(max = minOf(max, LocalScrollingDialog.current?.list ?: max))
