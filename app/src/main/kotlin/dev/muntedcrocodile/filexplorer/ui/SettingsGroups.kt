// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// What the groups of the Settings page are and how they open, apart from the drawing in SettingsScreen.kt.

/** The groups in the order of the page. [about] is the line on a closed one. */
internal enum class SettingsGroup(val title: String, val about: String) {
    VIEW("View", "Sizes, time, sorting, listing, presets"),
    EDITOR("Editor", "Edit limit, recovery drafts"),
    TERMINAL("Terminal", "Keys beside the terminal"),
    COPY_AND_MOVE("Copy and move", "Modification times, permissions, verifying copies"),
    CACHE("Cache", "Copies for other apps, thumbnails, archives, the Linux system"),
    REMOTE("Remote", "Servers: SFTP, SMB, WebDAV"),
    ABOUT("About", "Version and licences"),
    /** The page shows [accessSummary] instead. */
    ACCESS("Storage access", "All-files access, document folders"),
}

internal val groupsOpenAtStart = setOf(SettingsGroup.VIEW)

/** Kept by name, so that a group which no longer exists is left out. */
internal val openGroupsSaver = Saver<Set<SettingsGroup>, ArrayList<String>>(
    save = { open -> open.mapTo(ArrayList()) { it.name } },
    restore = { saved -> SettingsGroup.entries.filterTo(mutableSetOf()) { it.name in saved } },
)

/** A link opens its [target] and closes View, which is long and comes first. */
internal fun openedByLink(open: Set<SettingsGroup>, target: SettingsGroup): Set<SettingsGroup> = open - SettingsGroup.VIEW + target

// The list is the page's title, then for each group its heading and, while it is open, its content.

internal fun headingIndex(group: SettingsGroup, open: Set<SettingsGroup>): Int =
    1 + SettingsGroup.entries.takeWhile { it != group }.sumOf { if (it in open) 2 else 1 }

internal fun settingsItems(open: Set<SettingsGroup>): Int = 1 + SettingsGroup.entries.size + open.size

/**
 * How far to scroll down so that a group just opened shows as much as fits, but never past its heading.
 * [contentBottom] is null while none of its content is on screen.
 */
internal fun scrollToShow(headingTop: Int, contentBottom: Int?, viewport: Int): Int {
    val most = headingTop.coerceAtLeast(0)
    return if (contentBottom == null) most else (contentBottom - viewport).coerceIn(0, most)
}

/** Whether the heading of a group stays on screen while its content scrolls. On a low screen it would hide too much. */
internal fun pinHeadings(height: Dp, fontScale: Float): Boolean = height >= 240.dp * fontScale

/** The line on the closed "Storage access". [folders] is null until they were read. */
internal fun accessSummary(allFiles: Boolean, folders: Int?): String = listOfNotNull(
    if (allFiles) "All-files access granted" else "All-files access not granted",
    folders?.let { count(it, "document folder") },
).joinToString(" · ")
