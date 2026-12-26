// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EntryActionsTest {
    private val dir = Location.Local("/dir")
    private val zip = Location.Archive(Location.Local("/dir/a.zip"), "")
    private fun file(at: Location, type: EntryType = EntryType.FILE) = Entry(at, "x", type)

    @Test fun nothingInAnArchiveCanBeChanged() {
        val nested = file(Location.Archive(zip.container, "b.zip"))
        assertEquals(listOf(DetailAction.OPEN, DetailAction.EDIT, DetailAction.OPEN_WITH, DetailAction.COPY, DetailAction.SHA256,
            DetailAction.SHA512, DetailAction.SHARE, DetailAction.COPY_ADDRESS), detailActions(nested, archive = true))
        val folder = file(Location.Archive(zip.container, "d"), EntryType.DIRECTORY)
        assertEquals(listOf(DetailAction.NEW_TAB, DetailAction.COPY, DetailAction.COPY_ADDRESS), detailActions(folder, archive = false))
        assertEquals(listOf(DetailAction.SHA256, DetailAction.SHA512, DetailAction.SHARE), moreActions(zip, listOf(nested)))
    }

    @Test fun anArchiveFileInAFolderKeepsEveryAction() {
        val actions = detailActions(file(zip.container), archive = true)
        for (action in listOf(DetailAction.RENAME, DetailAction.CUT, DetailAction.DELETE, DetailAction.EXTRACT)) assertTrue(action.name, action in actions)
    }

    @Test fun moreOffersSingleItemActionsForOneItemOnly() {
        val one = file(Location.Local("/dir/x"))
        val single = setOf(DetailAction.RENAME, DetailAction.SYMLINK, DetailAction.HARD_LINK)
        assertTrue(moreActions(dir, listOf(one)).containsAll(single))
        assertTrue(moreActions(dir, listOf(one, file(Location.Local("/dir/y")))).none { it in single })
        assertEquals(listOf(DetailAction.RENAME, DetailAction.SYMLINK),
            moreActions(dir, listOf(file(Location.Local("/dir/x"), EntryType.DIRECTORY))).filter { it in single })
    }

    @Test fun withNothingSelectedMoreHasOnlySelectAll() {
        assertEquals(emptyList<DetailAction>(), moreActions(dir, emptyList()))
        assertEquals(emptyList<DetailAction>(), moreActions(zip, emptyList()))
    }

    @Test fun rowActionsAreNamedAfterWhatTheyWillDo() {
        assertEquals("Open", tapLabel(selecting = false, selected = false))
        assertEquals("Select", tapLabel(selecting = true, selected = false))
        assertEquals("Deselect", tapLabel(selecting = true, selected = true))
        assertEquals("Deselect", toggleLabel(selected = true))
    }
}
