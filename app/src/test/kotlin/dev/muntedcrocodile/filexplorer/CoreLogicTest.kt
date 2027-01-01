// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.parentPath
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.search.Guard
import dev.muntedcrocodile.filexplorer.search.MatchMode
import dev.muntedcrocodile.filexplorer.search.Search
import dev.muntedcrocodile.filexplorer.search.SearchQuery
import dev.muntedcrocodile.filexplorer.workspace.Format
import dev.muntedcrocodile.filexplorer.workspace.Grouping
import dev.muntedcrocodile.filexplorer.workspace.SizeFormat
import dev.muntedcrocodile.filexplorer.workspace.SortKey
import dev.muntedcrocodile.filexplorer.workspace.Sorting
import dev.muntedcrocodile.filexplorer.workspace.Strftime
import dev.muntedcrocodile.filexplorer.workspace.ViewSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreLogicTest {
    @Test fun decimalSizesUseTwoSignificantFigures() {
        assertEquals("1.5 MB", Format.size(1_500_000, SizeFormat.DECIMAL))
        assertEquals("999 B", Format.size(999, SizeFormat.DECIMAL))
        assertEquals("1.0 kB", Format.size(1000, SizeFormat.DECIMAL))
        assertEquals("15 kB", Format.size(15_400, SizeFormat.DECIMAL))
        assertEquals("150 kB", Format.size(151_000, SizeFormat.DECIMAL))
        assertEquals("1.0 MB", Format.size(999_600, SizeFormat.DECIMAL))
        assertEquals("4.3 GB", Format.size(4_294_967_296, SizeFormat.DECIMAL))
        assertEquals("2.0 MiB", Format.size(2_097_152, SizeFormat.BINARY))
        assertEquals("?", Format.size(null, SizeFormat.DECIMAL))
    }

    @Test fun modeStringIncludesSpecialBits() {
        assertEquals("drwxr-xr-x", Format.mode(EntryType.DIRECTORY, 0b111_101_101))
        assertEquals("-rwsr-xr-x", Format.mode(EntryType.FILE, 0x800 or 0b111_101_101))
        assertEquals("drwxrwxrwt", Format.mode(EntryType.DIRECTORY, 0x200 or 0x1ff))
        assertEquals("-rw-r-Sr--", Format.mode(EntryType.FILE, 0x400 or 0b110_100_100))
        assertEquals("l?????????", Format.mode(EntryType.SYMLINK, null))
    }

    @Test fun strftimeValidatesAndFormats() {
        assertNull(Strftime.validate(Strftime.DEFAULT))
        assertNotNull(Strftime.validate("%Q"))
        assertNotNull(Strftime.validate("abc %"))
        assertNotNull(Strftime.validate(""))
        // 2026-11-14 09:05:03 UTC
        val t = java.time.Instant.parse("2026-11-14T09:05:03Z").toEpochMilli()
        assertEquals("14/11/2026 - 09:05:03", Strftime.format(t, Strftime.DEFAULT, utc = true))
        assertEquals("2026-11-14T09:05:03+0000", Strftime.format(t, "%Y-%m-%dT%H:%M:%S%z", utc = true))
        assertEquals("Nov 14 09:05", Strftime.format(t, "%b %e %H:%M", utc = true))
        assertEquals("9", Strftime.format(t, "%-H", utc = true))
        assertEquals("?", Strftime.format(null, Strftime.DEFAULT, utc = true))
    }

    private fun e(name: String, type: EntryType = EntryType.FILE, size: Long? = null) =
        Entry(Location.Local("/x/$name"), name, type, size = size)

    @Test fun sortingUsesRawValuesAndGroups() {
        val list = listOf(e("b", size = 1_500_000), e("a", size = 1_400_000), e("dir", EntryType.DIRECTORY), e("file10"), e("file2"), e(".h"))
        val byName = Sorting.sort(list, ViewSettings())
        assertEquals(listOf("dir", ".h", "a", "b", "file2", "file10"), byName.map { it.name })
        val bySizeDesc = Sorting.sort(list, ViewSettings(sortKey = SortKey.SIZE, ascending = false, grouping = Grouping.MIXED))
        assertEquals("b", bySizeDesc.first().name)
        val filesFirst = Sorting.sort(list, ViewSettings(grouping = Grouping.FILES_FIRST, showHidden = false))
        assertEquals("dir", filesFirst.last().name)
        assertTrue(filesFirst.none { it.name == ".h" })
    }

    private fun matcher(q: SearchQuery): (String) -> Boolean = Search.nameMatch(q).let { m -> { name -> m.matches(name, Guard()) } }

    @Test fun globAndRegexMatching() {
        val glob = matcher(SearchQuery(Location.Local("/"), "*.t?t", MatchMode.GLOB))
        assertTrue(glob("notes.txt")); assertTrue(glob("A.TXT"))
        assertTrue(!glob("notes.txt.bak"))
        val cls = matcher(SearchQuery(Location.Local("/"), "file[0-9].log", MatchMode.GLOB, caseSensitive = true))
        assertTrue(cls("file3.log")); assertTrue(!cls("fileA.log"))
        val re = matcher(SearchQuery(Location.Local("/"), "^img_\\d+", MatchMode.REGEX))
        assertTrue(re("IMG_2024.jpg"))
    }

    @Test fun pathHelpersAndEscaping() {
        assertEquals("/a", parentPath("/a/b"))
        assertEquals("/", parentPath("/a"))
        assertNull(parentPath("/"))
        assertEquals("a\\nb\\u0007", visibleName("a\nb\u0007"))
        assertEquals("plain name", visibleName("plain name"))
    }
}
