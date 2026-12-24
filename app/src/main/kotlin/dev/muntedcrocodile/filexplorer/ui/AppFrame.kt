// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.ui.unit.Dp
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
    is Overlay.Locations -> "Locations & access"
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
internal fun tabDescription(position: Int, name: String, address: String, unavailable: Boolean, shell: String?) =
    listOfNotNull("$position. $name", address, "Unavailable".takeIf { unavailable }, shell).joinToString(", ")

internal fun tabState(active: Boolean, split: Boolean): String? = when {
    active -> "Active tab"
    split -> "Shown beside the active tab"
    else -> null
}

/** Shown when the explorer waited for the shell to follow it to [path] and the shell did not. */
internal fun shellStayedMessage(path: String?) = "The shell did not change to " +
    (path?.let { "\"${visibleName(it)}\"" } ?: "the new location") + ". The explorer stays where it was."

/**
 * Lets a bottom-bar label shrink rather than be cut once the user's font is larger than the default.
 * Even the smallest step is drawn larger at 2x than the label is at 1x.
 */
internal fun navLabelAutoSize(fontScale: Float): TextAutoSize? =
    if (fontScale > 1f) TextAutoSize.StepBased(minFontSize = 6.sp, maxFontSize = 9.sp) else null

/**
 * Space to leave below a message so that it covers neither the bottom bar ([bottomBar] is its measured
 * height, 0 behind a full-screen view) nor the buttons of a selection bar. That bar is drawn inside the
 * explorer pane, so its height is worked out from [line], one line of text at the user's font size:
 * one line in a button, or up to three once a larger font wraps the labels.
 */
internal fun messageLift(bottomBar: Dp, selecting: Boolean, line: Dp, fontScale: Float): Dp {
    // The message keeps a 12 dp margin of its own.
    val aboveBar = (bottomBar - 12.dp).coerceAtLeast(48.dp)
    if (!selecting) return aboveBar
    return aboveBar + line * (if (fontScale <= 1.15f) 1 else 3) + 12.dp
}
