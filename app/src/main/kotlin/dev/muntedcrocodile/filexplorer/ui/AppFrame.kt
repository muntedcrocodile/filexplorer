// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.visibleName

// What the frame around every screen says and where it puts messages, apart from the drawing in AppRoot.

/** Spoken name of an explorer pane; it changes with the folder, so opening one is announced. */
internal fun folderPaneTitle(location: Location) = "Folder ${visibleName(location.name)}"

/** Spoken name of a full-screen view. */
internal fun overlayPaneTitle(overlay: Overlay): String = when (overlay) {
    is Overlay.Editor -> "File ${visibleName(overlay.location.name)}"
    is Overlay.Search -> "Search"
    is Overlay.Connections -> "Connections"
    is Overlay.Drafts -> "Unsaved changes"
    is Overlay.About -> "About FileXplorer"
}

/** Spoken label of a bottom-bar item: the text, plus what only its colour or glyph shows. */
internal fun navDescription(label: String, needsChoice: Boolean, enabled: Boolean, disabledReason: String?) = buildString {
    append(label)
    if (needsChoice) append(", needs your choice")
    if (!enabled) append(", unavailable: ").append(disabledReason ?: "no shell for this location")
}

/** Spoken label of a row in the tabs drawer, without the marker glyphs; [tabState] says what those mean. */
internal fun tabDescription(position: Int, name: String, address: String, unavailable: Boolean, shells: List<String>) =
    listOfNotNull("$position. ${visibleName(name)}", visibleName(address), "Unavailable".takeIf { unavailable })
        .plus(shells.map { if (it == "Shell in $address") "Shell here" else visibleName(it) }).joinToString(", ")

/** What a tab's row says about its shells. [local] is the state of its local one. */
internal fun shellLines(local: String?, live: LiveShells): List<String> = listOfNotNull(local, "SSH shell running".takeIf { live.ssh })

/** The active tab is already spoken as selected. */
internal fun tabState(active: Boolean, split: Boolean): String? = if (split && !active) "Shown beside the active tab" else null

/**
 * Shown when the explorer waited for the shell to go to [path] and the shell did not. It does not say
 * where the explorer is: a `cd` typed meanwhile moves both. [reason] is the shell's, which can start with the path.
 */
internal fun shellStayedMessage(path: String?, reason: String? = null) = "The shell did not change to " +
    (path?.let { "\"${visibleName(it)}\"" } ?: "the new location") +
    (reason?.let { ": " + visibleName(it.removePrefix("$path: ")) } ?: "") + "."

/**
 * Lets a bottom-bar label shrink rather than be cut once the user's font is larger than the default.
 * Even the smallest step is drawn larger at 2x than the label is at 1x.
 */
internal fun navLabelAutoSize(fontScale: Float): TextAutoSize? =
    if (fontScale > 1f) TextAutoSize.StepBased(minFontSize = 6.sp, maxFontSize = 9.sp) else null

/**
 * Whether the terminal page leaves out the bottom bar and the line above the terminal, because the open keyboard
 * leaves only [height] for the page, as on a phone on its side. Null while the height is not known.
 */
internal fun lowTerminal(page: Page, keyboard: Boolean, height: Dp?): Boolean =
    page == Page.TERMINAL && keyboard && height != null && height < 240.dp

/** Whether the app's [window] is wider than high, as on a phone on its side. */
internal fun onItsSide(window: IntSize): Boolean = window.width > window.height

/**
 * Whether the page is laid out at once for where the keyboard will stop, not along with it. A terminal on its side
 * changes its layout with the keyboard, and the shell should hear of one new size, not of one for every frame.
 */
internal fun laidOutAhead(page: Page, covered: Boolean, window: IntSize): Boolean =
    page == Page.TERMINAL && !covered && onItsSide(window)

/** The layout of a page that is [laidOutAhead]: the space it leaves free at the edges, and whether it is a [lowTerminal]. */
internal class AheadLayout(val insets: WindowInsets, val low: Boolean)

/**
 * The layout for the space that [end] takes in [window] once the keyboard, which then takes [keyboard], has stopped.
 * The insets are copied: Android's own change in the layout step already, a frame before the bars and the keys follow, and
 * the terminal would get the new height with the old keys for that frame. The shell would hear of that size too.
 */
internal fun aheadLayout(page: Page, window: IntSize, end: WindowInsets, keyboard: WindowInsets, density: Density): AheadLayout {
    val top = end.getTop(density)
    val bottom = end.getBottom(density)
    val height = (window.height - top - bottom).takeIf { it > 0 }
    return AheadLayout(
        WindowInsets(end.getLeft(density, LayoutDirection.Ltr), top, end.getRight(density, LayoutDirection.Ltr), bottom),
        lowTerminal(page, keyboard.getBottom(density) > 0, height?.let { with(density) { it.toDp() } }),
    )
}

/**
 * Space to leave below a message so that it does not cover the bars: the measured heights of the
 * [bottomBar] and of the [folderBar] above it. Both are 0 behind a full-screen view.
 */
internal fun messageLift(bottomBar: Dp, folderBar: Dp): Dp =
    (bottomBar + folderBar - 12.dp).coerceAtLeast(48.dp) // The message keeps a 12 dp margin of its own.

/** Shown after a saved connection changed or was deleted, which ends the shells in [tabs]. */
internal fun endedShellsMessage(tabs: List<String>): String {
    val names = tabs.joinToString(", ") { "\"${visibleName(it)}\"" }
    return if (tabs.size == 1) "The shell in $names was ended because its connection changed."
        else "The shells in $names were ended because their connection changed."
}
