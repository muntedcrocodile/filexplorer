// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class EntryActionsTest {
    @Test fun rowActionsAreNamedAfterWhatTheyWillDo() {
        assertEquals("Open", tapLabel(selecting = false, selected = false))
        assertEquals("Select", tapLabel(selecting = true, selected = false))
        assertEquals("Deselect", tapLabel(selecting = true, selected = true))
        assertEquals("Deselect", toggleLabel(selected = true))
    }
}
