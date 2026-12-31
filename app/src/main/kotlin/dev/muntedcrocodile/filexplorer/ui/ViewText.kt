// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.editor.EditorSettings
import dev.muntedcrocodile.filexplorer.workspace.Format
import dev.muntedcrocodile.filexplorer.workspace.SizeFormat
import dev.muntedcrocodile.filexplorer.workspace.SortKey
import dev.muntedcrocodile.filexplorer.workspace.ViewSettings

// What the Settings page decides and says, apart from the drawing in SettingsScreen.kt.

/** A tap on a sort key: the present one turns round, another starts with A first, or the largest or latest first. */
internal fun ViewSettings.sortedBy(key: SortKey): ViewSettings =
    if (key == sortKey) copy(ascending = !ascending)
    else copy(sortKey = key, ascending = key in setOf(SortKey.NAME, SortKey.TYPE, SortKey.EXTENSION, SortKey.OWNER, SortKey.GROUP))

/** Spoken label of a sort button. */
internal fun sortDescription(key: SortKey, settings: ViewSettings): String = "Sort by ${key.label}" + when {
    key != settings.sortKey -> ""
    settings.ascending -> ", ascending"
    else -> ", descending"
}

internal val maxEditLimitMiB = EditorSettings.MAX_EDIT_LIMIT shr 20

/** Why the digits typed as the edit limit cannot be used, or null. */
internal fun editLimitProblem(text: String): String? {
    if (text.isEmpty()) return null
    val limit = text.toLongOrNull() ?: Long.MAX_VALUE
    return when {
        limit < 1 -> "Enter at least 1 MiB."
        limit > maxEditLimitMiB -> "The largest edit limit is $maxEditLimitMiB MiB."
        else -> null
    }
}

internal const val CLEAR_FAILED = "Could not clear the cache. Try again."

/** Said after a cache of [before] bytes was cleared down to [after]. [kept] of those cannot go yet, for the reason [why]. */
internal fun clearedMessage(before: Long, after: Long, kept: Long, why: String, format: SizeFormat): String {
    if (after >= before) return "Nothing to clear yet."
    val cleared = "Cleared ${Format.size(before - after, format)}."
    return if (kept > 0) "$cleared ${Format.size(kept, format)} is still $why." else cleared
}
