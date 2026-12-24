// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui.grid

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NameTruncationTest {
    /** Budget in code points stands in for "fits in 2 lines at the tile's text width". */
    private fun budget(n: Int): (String) -> Boolean = { it.codePointCount(0, it.length) <= n }

    private fun trunc(name: String, n: Int, dir: Boolean = false) = NameTruncation.truncate(name, dir, budget(n))

    @Test fun namesThatFitAreUntouched() {
        assertEquals("photo.jpg", trunc("photo.jpg", 20))
        assertEquals("photo.jpg", trunc("photo.jpg", 9))
        assertEquals("Camera/", trunc("Camera", 7, dir = true))
    }

    @Test fun extensionIsKeptAndBudgetFilled() {
        assertEquals("IMG_2…6789.jpg", trunc("IMG_20240101_123456789.jpg", 14))
        assertEquals("ab…yz.tar", trunc("abcdefghijklmnopqrstuvwxyz.tar", 9))
    }

    @Test fun eightCharExtensionKeptButLongerTruncatesWholeName() {
        assertEquals(".document", NameTruncation.protectedTail("report.document", false))
        assertEquals("re…v2.document", trunc("report_final_v2.document", 14))
        assertEquals("", NameTruncation.protectedTail("archive.verylongextension", false))
        assertEquals("archiv…nsion", trunc("archive.verylongextension", 12))
    }

    @Test fun dotfilesTruncateTheWholeName() {
        assertEquals("", NameTruncation.protectedTail(".bashrc_extended_config", false))
        assertEquals(".bash…nfig", trunc(".bashrc_extended_config", 10))
    }

    @Test fun namesWithoutExtensionTruncateInTheMiddle() {
        assertEquals("", NameTruncation.protectedTail("Makefile_for_the_whole_project", false))
        assertEquals("", NameTruncation.protectedTail("trailingdot.", false))
        assertEquals("Makef…ject", trunc("Makefile_for_the_whole_project", 10))
    }

    @Test fun foldersKeepTheirSlash() {
        assertEquals("Very…ame/", trunc("Very long folder name", 9, dir = true))
        // A dotted folder name is not an extension.
        assertEquals("pro….v2/", trunc("project.backup.v2", 8, dir = true))
    }

    @Test fun keptTailThatCannotFitFallsBackToWholeNameTruncation() {
        assertEquals("ab…nt", trunc("abc.document", 5))
    }

    @Test fun oneCharBudgetGivesEllipsis() {
        assertEquals("…", trunc("something.txt", 1))
        assertEquals("…", trunc("folder", 1, dir = true))
        assertEquals("…", trunc("x.y", 0))
    }

    @Test fun clustersAreNeverSplit() {
        val family = "👨‍👩‍👧" // man ZWJ woman ZWJ girl, 5 code points
        val thumbs = "👍🏽" // thumbs up + skin tone
        val flags = "🇦🇺🇳🇿" // AU NZ
        val accented = "é"
        assertArrayEquals(intArrayOf(0, 1, 5, 6), NameTruncation.clusterBoundaries("a${thumbs}b"))
        assertArrayEquals(intArrayOf(0, 4, 8), NameTruncation.clusterBoundaries(flags))
        assertArrayEquals(intArrayOf(0, 8), NameTruncation.clusterBoundaries(family))
        assertArrayEquals(intArrayOf(0, 2, 3), NameTruncation.clusterBoundaries("${accented}x"))
        assertArrayEquals(intArrayOf(0, 1, 2, 3), NameTruncation.clusterBoundaries("日本語"))

        val names = listOf(
            "$family$family$family$family.png",
            "$flags$flags$flags$thumbs$thumbs.jpg",
            "caf${accented}_${accented}${accented}${accented}${accented}${accented}${accented}",
            "日本語のとても長いファイル名です.txt",
        )
        for (name in names) for (n in 1..name.length) {
            val out = trunc(name, n)
            if (out == name || out == NameTruncation.ELLIPSIS) continue
            val cut = out.indexOf(NameTruncation.ELLIPSIS)
            assertTrue("$out from $name", cut >= 0)
            val head = out.substring(0, cut)
            val rest = out.substring(cut + 1)
            val bounds = NameTruncation.clusterBoundaries(name).toSet()
            assertTrue("head of $out splits a cluster", name.startsWith(head) && head.length in bounds)
            assertTrue("tail of $out splits a cluster", name.endsWith(rest) && (name.length - rest.length) in bounds)
            assertTrue(budget(n)(out))
        }
    }

    @Test fun fitsPredicateIsOnlyCalledLogarithmically() {
        var calls = 0
        val name = "x".repeat(10_000) + ".jpg"
        NameTruncation.truncate(name, false) { calls++; it.length <= 30 }
        assertTrue("calls=$calls", calls <= 20)
    }
}
