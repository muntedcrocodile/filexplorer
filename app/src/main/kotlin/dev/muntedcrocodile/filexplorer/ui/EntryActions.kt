// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.ops.Operations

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

/** Runs what Details and the More menu both offer on [items]. */
internal fun startAction(action: DetailAction, items: List<Entry>, tabId: String, context: Context) {
    val single = items.singleOrNull()
    fun checksum(algorithm: String) = startFileJob("Checksum") { Operations.checksum(items.map { it.location }, algorithm, tabId) }
    when (action) {
        DetailAction.RENAME -> single?.let { AppState.dialog = DialogRequest.Rename(it, tabId) }
        DetailAction.SHA256 -> checksum("SHA-256")
        DetailAction.SHA512 -> checksum("SHA-512")
        DetailAction.CHMOD -> AppState.dialog = DialogRequest.Chmod(items, tabId)
        DetailAction.CHOWN -> AppState.dialog = DialogRequest.Chown(items, tabId)
        DetailAction.SYMLINK, DetailAction.HARD_LINK -> single?.let { AppState.dialog = DialogRequest.Link(it, action == DetailAction.HARD_LINK, tabId) }
        DetailAction.SHARE -> Integration.share(context, items, tabId)
        else -> Unit // Not in [moreActions]. Details does these itself.
    }
}

internal fun copyAddress(context: Context, location: Location) {
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("address", location.display))
    AppState.show("Address copied")
}
