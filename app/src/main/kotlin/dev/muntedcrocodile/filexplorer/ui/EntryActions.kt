// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.Location

// What can be done with listed entries, and what each action is called.

/** What holding a row, or its accessibility action, does to the selection. */
internal fun toggleLabel(selected: Boolean) = if (selected) "Deselect" else "Select"

/** What tapping a row does. */
internal fun tapLabel(selecting: Boolean, selected: Boolean) = if (selecting) toggleLabel(selected) else "Open"

/** Said where something that changes an archive would otherwise be offered. */
internal const val ARCHIVE_READ_ONLY = "Archives are read-only. Extract the items to change them."

/** Actions that write into the folder that holds the item. [DetailAction.EXTRACT] does too: it extracts beside the archive. */
private val writesHere = setOf(DetailAction.RENAME, DetailAction.CUT, DetailAction.DELETE, DetailAction.EXTRACT,
    DetailAction.CHMOD, DetailAction.CHOWN, DetailAction.SYMLINK, DetailAction.HARD_LINK)

/** False for what can never work on an item at [location]. */
internal fun DetailAction.worksAt(location: Location) = location !is Location.Archive || this !in writesHere

/** The selection bar's More menu for [items] listed in [dir], in display order and with the names used in Details. */
internal fun moreActions(dir: Location, items: List<Entry>): List<DetailAction> = listOf(
    DetailAction.RENAME, DetailAction.SHA256, DetailAction.SHA512, DetailAction.CHMOD, DetailAction.CHOWN,
    DetailAction.SYMLINK, DetailAction.HARD_LINK, DetailAction.SHARE,
).filter {
    items.isNotEmpty() && it.worksAt(dir) && when (it) {
        DetailAction.RENAME, DetailAction.SYMLINK -> items.size == 1
        DetailAction.HARD_LINK -> items.size == 1 && !items[0].isDirectory
        else -> true
    }
}
