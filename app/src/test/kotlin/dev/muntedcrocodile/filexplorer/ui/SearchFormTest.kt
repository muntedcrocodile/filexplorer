// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.fs.Location
import org.junit.Assert.*
import org.junit.Test

class SearchFormTest {
    @Test fun sizes() {
        for ((text, bytes) in mapOf("2048" to 2048L, "500 kB" to 500_000L, "10MB" to 10_000_000L, " 4 GiB " to (4L shl 30),
            "1.5 mib" to 1_572_864L, "3k" to 3000L, "7 b" to 7L)) {
            assertEquals(text, bytes, parseSize(text))
            assertNull(text, sizeProblem(text))
        }
    }

    @Test fun aSizeThatCannotBeReadIsAProblemAndNotIgnored() {
        for (text in listOf("10 meg", "MB", "-5", "1,5 MB", "1.5", "NaN kB", "1e3 b", "99999999999999999999")) {
            assertNull(text, parseSize(text))
            assertEquals(text, "Use a size such as 500 kB, 10 MB or 4 GiB", sizeProblem(text))
            assertFalse(text, SearchForm(minSize = text).valid)
            assertFalse(text, SearchForm(maxSize = text).valid)
        }
        assertNull(sizeProblem(" "))
        assertTrue(SearchForm().valid)
    }

    @Test fun theQueryHoldsWhatWasTyped() {
        val root = Location.Local("/data")
        val now = 1_000_000_000_000L
        val q = SearchForm("x", minSize = "1 kB", days = "2", content = "text", hidden = false).query(root, now)
        assertEquals(1000L, q.minSize)
        assertNull(q.maxSize)
        assertEquals(now - 2 * 86_400_000L, q.modifiedAfter)
        assertEquals("text", q.content)
        assertFalse(q.includeHidden)
        assertNull(SearchForm("x").query(root, now).content)
    }
}
