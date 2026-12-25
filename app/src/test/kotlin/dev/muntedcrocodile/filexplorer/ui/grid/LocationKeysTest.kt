// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui.grid

import dev.muntedcrocodile.filexplorer.fs.Location
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test

class LocationKeysTest {
    @Test fun distinctLocationsHaveDistinctKeys() {
        val local = listOf("/", "/a", "/a/b", "/d3:abc", "/a1:/x").map { Location.Local(it) }
        // Parts that would run together without length prefixes.
        val documents = listOf(
            Location.Document("content://p/tree/a", "bc"),
            Location.Document("content://p/tree/ab", "c"),
            Location.Document("content://p/tree/abc", ""),
        )
        val remotes = listOf(
            Location.Remote("c1", "/x", "label", null),
            Location.Remote("c1", "/x", "label", "-"),
            Location.Remote("c1", "/x", "label", ""),
            Location.Remote("c1", "/x", "label", "f"),
            Location.Remote("c1", "/x", "labelf", null),
            Location.Remote("c1l", "/x", "abel", "f"),
            Location.Remote("c1", "/x/y", "label", "f"),
        )
        val archives = (local + documents + remotes).flatMap { listOf(Location.Archive(it, ""), Location.Archive(it, "a")) } +
            Location.Archive(Location.Archive(Location.Local("/a"), "b"), "c") +
            Location.Archive(Location.Archive(Location.Local("/a"), "bc"), "") +
            Location.Archive(Location.Local("/ab"), "c")
        val all = local + documents + remotes + archives
        assertEquals(all.toSet().size, all.map(::stableKey).toSet().size)
        // The explorer's own items use these keys in the same lazy layouts.
        for (own in listOf("..", "error", "empty")) assertFalse(all.any { stableKey(it) == own })
    }

    @Test fun equalLocationsShareAKeyAndLocalPathsAreNotCopied() {
        val path = "/storage/emulated/0/DCIM/a.jpg"
        assertSame(path, stableKey(Location.Local(path)))
        assertEquals(stableKey(Location.Remote("c", "/p", "l", "f")), stableKey(Location.Remote("c", "/p", "l", "f")))
    }
}
