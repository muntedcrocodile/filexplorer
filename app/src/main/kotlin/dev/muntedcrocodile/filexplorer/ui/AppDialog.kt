// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
import android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
import android.view.WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider

/** Set inside a dialog that scrolls as a whole. [list] is the most height for a list with a scroll of its own. */
internal class ScrollingDialog(private val scroll: ScrollState, val list: Dp) {
    /** For a new question in the same dialog. Its buttons must not be on screen before its text was, also during a drag. */
    suspend fun toTop() = scroll.scroll(MutatePriority.PreventUserInput) { scrollBy(-scroll.value.toFloat()) }
}

internal val LocalScrollingDialog = compositionLocalOf<ScrollingDialog?> { null }

/**
 * Whether a title and two rows of buttons would leave the text between them too little room to read
 * or scroll it, as in landscape at a large font size or with the [keyboard] open.
 */
internal fun lowForText(windowHeight: Dp, fontScale: Float, keyboard: Dp = 0.dp): Boolean = windowHeight - keyboard < 300.dp * fontScale

/** Under half of what a low window shows, so that there is always something beside the list to drag the dialog by. */
internal fun listHeight(windowHeight: Dp): Dp = windowHeight * 0.35f

/**
 * The frame of every dialog. It looks like Material's AlertDialog, but in a window that is too low for the text
 * size, the title, the text and the buttons scroll together. The buttons then come after everything they are
 * about. Inside [text], use [dialogScroll] and [dialogList] instead of a scroll or a list height of your own.
 *
 * The keyboard can change the layout while a field in [text] has the focus. So both layouts are the same
 * composables with other modifiers: a second frame would start with an empty field and close the keyboard.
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
    val keyboard = with(density) { WindowInsets.ime.getBottom(density).toDp() }
    // Android does not make a dialog's window smaller for the keyboard. The window ends above the navigation bar.
    val covered = with(density) { WindowInsets.ime.exclude(WindowInsets.navigationBars).getBottom(density).toDp() }
    val low = lowForText(height, density.fontScale, keyboard)
    val scroll = rememberScrollState()
    BasicAlertDialog(onDismissRequest, if (low) Modifier.padding(bottom = covered) else Modifier, properties) {
        KeepInPlace(low)
        CompositionLocalProvider(LocalScrollingDialog provides if (low) ScrollingDialog(scroll, listHeight(height - keyboard)) else null) {
            Surface(shape = shape, color = containerColor, tonalElevation = AlertDialogDefaults.TonalElevation) {
                Column(if (low) Modifier.verticalScroll(scroll).padding(horizontal = 24.dp, vertical = 16.dp) else Modifier.padding(24.dp)) {
                    title?.let {
                        Part(AlertDialogDefaults.titleContentColor, MaterialTheme.typography.headlineSmall,
                            Modifier.padding(bottom = if (low) 8.dp else 16.dp), it)
                    }
                    text?.let {
                        Part(AlertDialogDefaults.textContentColor, MaterialTheme.typography.bodyMedium,
                            if (low) Modifier.padding(bottom = 12.dp) else Modifier.weight(1f, fill = false).padding(bottom = 24.dp), it)
                    }
                    Part(MaterialTheme.colorScheme.primary, MaterialTheme.typography.labelLarge, Modifier.align(Alignment.End)) {
                        FlowRow(if (low) Modifier.fillMaxWidth() else Modifier, horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(if (low) 0.dp else 12.dp)) {
                            dismissButton?.invoke()
                            confirmButton()
                        }
                    }
                }
            }
        }
    }
}

/**
 * By default, Android moves a dialog's window up to show what has the focus above the keyboard. When the dialog
 * makes room for the keyboard itself, that moves it too far, or up and down with every letter. Android's
 * default is set by its own name again, because "unspecified" would keep the last mode.
 */
@Composable
private fun KeepInPlace(low: Boolean) {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window ?: return
    LaunchedEffect(window, low) {
        if (low) window.setSoftInputMode(SOFT_INPUT_ADJUST_NOTHING)
        else if (window.attributes.softInputMode and SOFT_INPUT_MASK_ADJUST == SOFT_INPUT_ADJUST_NOTHING) window.setSoftInputMode(SOFT_INPUT_ADJUST_PAN)
    }
}

@Composable
private fun Part(color: Color, style: TextStyle, modifier: Modifier, content: @Composable () -> Unit) =
    CompositionLocalProvider(LocalContentColor provides color) {
        ProvideTextStyle(style) { Box(modifier) { content() } }
    }

/** Lets the text of an [AppDialog] scroll, unless the whole dialog does. */
@Composable
internal fun Modifier.dialogScroll(): Modifier = if (LocalScrollingDialog.current != null) this else verticalScroll(rememberScrollState())

/** The height of a lazy list in an [AppDialog]: at most [max], and less when the whole dialog scrolls. */
@Composable
internal fun Modifier.dialogList(max: Dp = Dp.Infinity): Modifier = heightIn(max = minOf(max, LocalScrollingDialog.current?.list ?: max))
