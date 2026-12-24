// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class CountTest {
    @Test fun onlyOneIsSingular() {
        assertEquals(listOf("0 items", "1 item", "2 items"), (0..2).map { count(it, "item") })
        assertEquals(listOf("0 entries", "1 entry", "2 entries"), (0..2).map { count(it, "entry", "entries") })
    }
}
