// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.workspace.DirState
import dev.muntedcrocodile.filexplorer.workspace.Format
import dev.muntedcrocodile.filexplorer.workspace.Strftime
import dev.muntedcrocodile.filexplorer.workspace.ViewSettings
import dev.muntedcrocodile.filexplorer.workspace.remoteOrigin

// What the explorer says about a folder that failed to open, is still loading or shows nothing.

/** A way on from a listing that shows nothing. */
internal enum class ListingHelp(val label: String, /** The group of Settings it opens. */ val settings: SettingsGroup? = null) {
    RETRY("Retry"), ACCESS("Storage access…", SettingsGroup.ACCESS), CONNECTION("Connection settings…"), PARENT("Go to parent"), GRANT("Grant")
}

/**
 * Ways on after [location] failed to list with [error]. [needsAnswer] means that an archive waits for
 * a password or a copy, which has its own button, so the error is not about the storage it is on.
 */
internal fun listingHelp(error: FsError, location: Location, hasParent: Boolean, needsAnswer: Boolean): List<ListingHelp> {
    val remote = location.remoteOrigin() != null
    return listOfNotNull(ListingHelp.RETRY, when {
        needsAnswer -> null
        error == FsError.ACCESS_DENIED && !remote -> ListingHelp.ACCESS
        error == FsError.AUTH && remote -> ListingHelp.CONNECTION
        error == FsError.NOT_FOUND && hasParent -> ListingHelp.PARENT
        else -> null
    })
}

/** Why no entry is on screen. Only [EMPTY] claims that the folder holds nothing. */
internal enum class NothingShown(val text: String, val help: ListingHelp?) {
    EMPTY("Empty folder", null),
    HIDDEN("Only hidden entries (hidden entries are turned off in Settings)", null),
    PARTLY_HIDDEN("Only hidden entries were listed (hidden entries are turned off in Settings). This folder may hold more.", ListingHelp.RETRY),
    NO_ACCESS("Nothing is visible without all-files access.", ListingHelp.GRANT),
    UNKNOWN("Nothing could be listed yet. This folder may not be empty.", ListingHelp.RETRY),
}

/** [accessOff] means shared storage without all-files access. Null while loading, after an error or with entries on screen. */
internal fun nothingShown(dir: DirState, shown: Int, accessOff: Boolean): NothingShown? = when {
    dir.loading || dir.error != null || shown > 0 -> null
    dir.entries.isNotEmpty() -> if (dir.complete) NothingShown.HIDDEN else NothingShown.PARTLY_HIDDEN
    accessOff -> NothingShown.NO_ACCESS
    !dir.complete -> NothingShown.UNKNOWN
    else -> NothingShown.EMPTY
}

/** The status line, without thumbnail counts. Counts and a time appear only for a listing that was read. */
internal fun statusParts(dir: DirState, shown: Int, s: ViewSettings): List<String> = when {
    dir.error != null -> listOf("Could not list this folder")
    // A first load, or a retry: a failed listing leaves no entries, but does leave its time.
    dir.loading && dir.entries.isEmpty() -> listOf("Listing…")
    else -> buildList {
        add("$shown shown")
        if (dir.entries.size != shown) add("${dir.entries.size - shown} hidden")
        dir.totalBlocks?.let { add("${Format.size(it * 512, s.sizeFormat)} allocated") }
        if (!dir.complete) add("partial listing")
        dir.note?.let { add(it) }
        if (dir.loadedAt > 0) add("listed " + Strftime.format(dir.loadedAt, "%H:%M:%S", s.utc))
    }
}
