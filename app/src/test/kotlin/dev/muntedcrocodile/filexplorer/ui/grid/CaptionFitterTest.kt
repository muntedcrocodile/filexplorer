// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui.grid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionFitterTest {
    /** Lines [text] takes in a column of [width] characters, breaking after spaces and hyphens and inside long words. */
    private fun lines(text: String, width: Int): Int {
        var lines = 1
        var used = 0
        for (word in text.split(Regex("(?<=[ -])"))) {
            val visible = word.trimEnd().length
            if (used > 0 && used + visible > width) { lines++; used = 0 }
            if (visible > width) { lines += (visible - 1) / width; used = (visible - 1) % width + 1 } else used += word.length
        }
        return lines
    }

    private val names = listOf(
        "a.txt", "IMG_1234.jpg", "IMG_20240101_123456.jpg", "PXL_20240101_123456789.PORTRAIT.jpg", "x".repeat(200) + ".tar",
        "Quarterly report for the archive, revision 12 (final).pdf", "a-b-c-d-e-f-g-h-i-j-k-l-m-n-o-p-q-r-s-t.md",
        "日本語のとても長いファイル名です、とても長いファイル名です.txt", ".hidden_configuration_directory_name", "no extension at all here, really",
    )

    @Test fun estimateDoesNotChangeWhatATightCaptionIs() {
        for (width in 6..40) for (name in names) for (directory in listOf(false, true)) for (columns in listOf(0, width - 2, width, width + 9)) {
            val fits = { s: String -> lines(s, width) <= 2 }
            val out = CaptionFitter(2, { columns.coerceAtMost(width) }) { s, _ -> fits(s) }.caption(name, directory)
            val full = if (directory) "$name/" else name
            assertTrue("$out in $width", fits(out))
            if (fits(full)) { assertEquals(full, out); continue }
            assertTrue(out, NameTruncation.ELLIPSIS in out)
            assertTrue("$out keeps the tail of $name", out == NameTruncation.ELLIPSIS || out.endsWith(NameTruncation.protectedTail(name, directory)))
        }
    }

    /** With a plain character budget the search has one right answer, whatever the estimate. */
    @Test fun anyBudgetGivesThePlainSearchResult() {
        for (name in names) for (real in 0..60) {
            val fits = { s: String -> s.length <= real }
            val expected = NameTruncation.truncate(name, false, fits = fits)
            for (budget in listOf(-5, 0, 1, real - 7, real - 1, real, real + 1, real + 20, 500)) {
                assertEquals("budget $budget for $real", expected, NameTruncation.truncate(name, false, budget, fits))
            }
        }
    }

    @Test fun shortNamesNeedNoLayoutAndLongOnesThree() {
        var layouts = 0
        val fitter = CaptionFitter(2, { 13 }) { s, _ -> layouts++; s.length <= 26 }
        assertEquals("IMG_1234.jpg", fitter.caption("IMG_1234.jpg", false))
        assertEquals("Camera/", fitter.caption("Camera", true))
        assertEquals(0, layouts)
        val long = "PXL_20240101_123456789.PORTRAIT.jpg"
        val caption = fitter.caption(long, false)
        assertEquals(26, caption.length)
        assertEquals(3, layouts)
        assertEquals(caption, fitter.caption(long, false))
        assertEquals("remembered", 3, layouts)
    }

    @Test fun controlCharactersAreShownEscapedAndMemoryIsBounded() {
        var layouts = 0
        val fitter = CaptionFitter(2, { 5 }, limit = 2) { s, _ -> layouts++; s.length <= 10 }
        assertEquals("a\\nbcd", fitter.caption("a\nbcd", false))
        assertEquals(1, layouts)
        fitter.caption("one", false); fitter.caption("two", false)
        fitter.caption("a\nbcd", false)
        assertEquals("evicted, so laid out again", 2, layouts)
    }
}
