// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.ops.Noted
import dev.muntedcrocodile.filexplorer.ops.PasteCheck
import dev.muntedcrocodile.filexplorer.ops.Pasted
import dev.muntedcrocodile.filexplorer.ops.pasteProblem

// What the bar below the files can do, and what Copy, Cut and Paste say, apart from the drawing.

/** The bar's buttons, in order. */
internal enum class BarAction(val label: String) {
    SELECTION("Selection"), COPY("Copy"), CUT("Cut"), PASTE("Paste"), DELETE("Delete"), MORE("More"), INFO("Info"),
}

/** What the bar has to know about the folder of the active pane. */
internal data class BarFacts(
    val selected: Int,
    /** Entries on screen, for Select all. */
    val listed: Int,
    /** From [readOnlyReason]. */
    val readOnly: String?,
    /** From [pasteReason]. */
    val paste: String?,
)

/** Why nothing in [folder] can be changed, as far as it is known without trying, or null. */
internal fun readOnlyReason(folder: Location, unavailable: Boolean, error: FsError?, accessOff: Boolean, writable: Boolean?): String? = when {
    folder is Location.Archive -> ARCHIVE_READ_ONLY
    unavailable -> "The connection was changed or deleted."
    error == FsError.NOT_FOUND -> "This folder no longer exists."
    error != null -> "This folder can't be opened."
    accessOff -> "All-files access is off, so nothing can be changed here."
    writable == false -> "This folder is read-only."
    else -> null
}

/** Why Paste can't be used in [dest], or null. */
internal fun pasteReason(noted: Noted?, dest: Location, readOnly: String?, matches: (Location.Remote) -> Boolean): String? =
    if (noted == null) pasteProblem(null, dest, matches = matches) else readOnly ?: pasteProblem(noted, dest, matches = matches)

/** For every button null, or why it is grey. A grey button does nothing, so only the line above the bar gives a reason. */
internal fun barState(facts: BarFacts): Map<BarAction, String?> = BarAction.entries.associateWith {
    val none = if (facts.selected == 0) "Nothing is selected." else null
    when (it) {
        BarAction.SELECTION, BarAction.COPY -> none
        BarAction.CUT, BarAction.DELETE -> none ?: facts.readOnly
        BarAction.PASTE -> facts.paste
        BarAction.MORE -> if (facts.selected == 0 && facts.listed == 0) "There is nothing to select here." else null
        BarAction.INFO -> none ?: if (facts.selected > 1) "Info shows one item." else null
    }
}

/** The line above the bar is there until the first paste. */
internal fun showsLine(noted: Noted?) = noted != null && noted.pastes == 0

/** After the first paste a number on Paste takes the place of the line. 0 means none. */
internal fun pasteNumber(noted: Noted?) = if (noted == null || showsLine(noted)) 0 else noted.items.size

/**
 * What TalkBack says for a button. [unavailable] is for a grey Paste that can still be held: marked as
 * disabled, it would refuse its accessibility actions too.
 */
internal fun barDescription(action: BarAction, selected: Int, waiting: Int, unavailable: Boolean = false) = when {
    action == BarAction.SELECTION -> "Selection $selected"
    action == BarAction.PASTE && waiting > 0 -> "Paste, $waiting waiting"
    else -> action.label
} + if (unavailable) ", unavailable" else ""

private fun verb(cut: Boolean) = if (cut) "Cut" else "Copy"

/** For example "Copied 3 items from Photos". */
internal fun waitingText(noted: Noted): String {
    val what = noted.items.singleOrNull()?.let { visibleName(it.name) } ?: count(noted.items.size, "item")
    return "${if (noted.cut) "Cut" else "Copied"} $what from ${visibleName(noted.folder.name)}"
}

internal fun cancelWaitingLabel(cut: Boolean) = if (cut) "Cancel cut" else "Cancel copy"

internal fun waitingTitle(noted: Noted) = "${if (noted.cut) "Cut" else "Copied"}: ${count(noted.items.size, "item")} waiting"

internal fun waitingHint(noted: Noted): String {
    val start = if (noted.cut) "Nothing has moved yet. " else ""
    val pasted = when (noted.pastes) {
        0 -> ""
        1 -> " Paste was started once so far."
        else -> " Paste was started ${noted.pastes} times so far."
    }
    return "${start}Open the folder where these should go and tap Paste.$pasted"
}

/** An item in the question that Paste asks, and what is said about it. */
internal data class CheckedItem(val entry: Entry, val note: String?)

/** The items that need attention come first. */
internal fun checkedItems(check: PasteCheck, cut: Boolean): List<CheckedItem> =
    check.gone.map { CheckedItem(it, "No longer exists. It is left out.") } +
        check.unreadable.map { CheckedItem(it.entry, leftOutText(it, cut)) } +
        check.changed.map { CheckedItem(it, "Changed since ${verb(cut)}. The present version is pasted.") } +
        check.unchanged.map { CheckedItem(it, null) }

internal fun leftOutText(item: PasteCheck.Unreadable, cut: Boolean): String =
    "${item.reason.trimEnd('.')}. It is left out" + if (cut) " and stays where it is." else "."

/** The folder on screen can change while the question is open, so it names the one that Paste was tapped in. */
internal fun pasteTarget(dest: Location) = "Paste into ${visibleName(dest.display)}"

/** How many items Paste would get. */
internal fun pasteCount(check: PasteCheck) = check.unchanged.size + check.changed.size

/** Every item is known to be gone, so nothing is left to wait for. */
internal fun allGone(check: PasteCheck) = pasteCount(check) == 0 && check.unreadable.isEmpty()

internal fun checkTitle(check: PasteCheck, cut: Boolean) = when {
    allGone(check) -> "The items no longer exist"
    pasteCount(check) == 0 -> "The items can't be read now"
    else -> "Some items are different since ${verb(cut)}"
}

/** Said once the job has started. The reasons were in the question. */
internal fun pastedText(pasted: Pasted, cut: Boolean): String {
    val started = "${if (cut) "Move" else "Copy"} started (see Jobs)"
    val left = pasted.leftOut.size
    if (left == 0) return started
    val one = left == 1
    return "$started. ${count(left, "item")} ${if (one) "was" else "were"} left out" +
        if (cut) " and ${if (one) "stays where it is." else "stay where they are."}" else "."
}

/**
 * The two folders side by side, in their order on screen. Making the other one active must not swap
 * them under the finger. [before] is the order until now.
 */
internal fun paneOrder(before: List<String>, active: String, second: String): List<String> {
    val now = listOf(active, second)
    if (before.size != 2) return now
    val (first, last) = before
    return when {
        first in now && last in now -> before
        first in now -> listOf(first, now.first { it != first })
        last in now -> listOf(now.first { it != last }, last)
        else -> now
    }
}
