// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui.grid

import dev.muntedcrocodile.filexplorer.fs.Location
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScrollMemoryTest {
    private val a = Location.Local("/a")
    private val b = Location.Local("/b")

    @Test fun positionsAreKeyedByTabAndLocation() {
        val m = ScrollMemory()
        m.put("t1", a, 40, 12)
        m.put("t2", a, 8, 0)
        assertEquals(40 to 12, m.get("t1", a))
        assertEquals(8 to 0, m.get("t2", a))
        assertNull(m.get("t1", b))
        m.put("t1", a, 44, 3)
        assertEquals(44 to 3, m.get("t1", a))
    }

    @Test fun forgetDropsOnlyThatTab() {
        val m = ScrollMemory()
        m.put("t1", a, 1, 1)
        m.put("t2", a, 2, 2)
        m.forget("t1")
        assertNull(m.get("t1", a))
        assertEquals(2 to 2, m.get("t2", a))
    }

    @Test fun keepsTheMostRecentLocationsPerTab() {
        val m = ScrollMemory(limit = 2)
        m.put("t", a, 1, 0)
        m.put("t", b, 2, 0)
        m.put("t", a, 3, 0) // refreshes a
        m.put("t", Location.Local("/c"), 4, 0)
        assertNull(m.get("t", b))
        assertEquals(3 to 0, m.get("t", a))
    }
}
