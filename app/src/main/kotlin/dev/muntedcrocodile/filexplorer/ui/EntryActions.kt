// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

// What can be done with listed entries, and what each action is called.

/** What holding a row, or its accessibility action, does to the selection. */
internal fun toggleLabel(selected: Boolean) = if (selected) "Deselect" else "Select"

/** What tapping a row does. */
internal fun tapLabel(selecting: Boolean, selected: Boolean) = if (selecting) toggleLabel(selected) else "Open"
