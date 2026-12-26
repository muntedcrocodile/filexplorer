// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.workspace.WorkspaceState

// A pane's selection is a set of locations. A tap must not cost work for the whole folder, so the set
// is checked against the entries only when the listing changes, and becomes entries only for an action.

/**
 * What the rows and the count show. A failed listing shows no entries, so it shows no selection
 * either, although the selection is kept for the next listing. Actions use [effectiveSelection].
 */
internal fun shownSelection(entries: List<Entry>, selected: Set<Location>): Set<Location> =
    if (entries.isEmpty()) emptySet() else selected

/**
 * Whether selecting [now] in the tab [tabId] makes its folder the active one, which the bar belongs to.
 * Only for what the user adds to [before]: a changed selection alone must not move the next Paste elsewhere.
 */
internal fun activatesPane(ws: WorkspaceState, tabId: String, before: Set<Location>, now: Set<Location>) =
    ws.split == tabId && now.any { it !in before }

/** The entries an action gets: those that are both selected and in [entries], the list on screen now. */
internal fun effectiveSelection(entries: List<Entry>, selected: Set<Location>) =
    if (selected.isEmpty()) emptyList() else entries.filter { it.location in selected }

/**
 * [selected] without what this listing no longer shows; the same set when nothing goes. A failed
 * listing proves nothing about which entries exist, so it changes nothing.
 */
internal fun SortedListing.keepListed(selected: Set<Location>): Set<Location> {
    if (failed || selected.isEmpty()) return selected
    val kept = LinkedHashSet<Location>()
    for (e in entries) if (e.location in selected) kept.add(e.location)
    return if (kept.size == selected.size) selected else kept
}
