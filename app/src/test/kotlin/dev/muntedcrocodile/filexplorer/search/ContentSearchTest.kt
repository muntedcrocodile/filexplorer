// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.search

import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Test

class ContentSearchTest {
    @Test fun splitUtf8AndEof() {
        val text = "naïve café 🚀"
        val bytes = text.toByteArray()
        val input = object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 1))
        }
        assertEquals(text to bytes.size.toLong(), Search.grep(input, { it == text }, 8192))
        assertEquals("a�" to 2L, Search.grep("aé".byteInputStream(), { true }, 2))
    }

    @Test fun binaryAndEmptyInputNeverMatch() {
        assertNull(Search.grep("match\n\u0000".byteInputStream(), { true }, 100).first)
        assertEquals(null to 0L, Search.grep("match".byteInputStream(), { true }, 0))
    }

    @Test fun longLinesUseOverlappingWindowsForLiterals() {
        val text = "x".repeat(16383) + "abcd" + "y".repeat(49148) + "é"
        fun find(overlap: Int?, test: (String) -> Boolean) = Search.grep(text.byteInputStream(), test, 100_000, overlap).first
        // "xabcd" straddles the first 16,384-char window boundary.
        assertNotNull(find(4) { it.contains("xabcd") })
        assertNull(find(0) { it.contains("xabcd") })
        assertNotNull(find(0) { it.contains("yé") })
        assertNull(Search.grep(text.byteInputStream(), { it.contains("abcd") }, 16384, 3).first)
    }

    @Test fun regexOnlySeesWholeLinesWithinTheCap() {
        val long = "x".repeat(Search.LINE_CAP) + "abc"
        val text = "$long\nstart abc end\r\n"
        val anchored = Regex("^start.*end$")
        assertEquals("start abc end", Search.grep(text.byteInputStream(), { anchored.containsMatchIn(it) }, 100_000).first)
        // The over-long line is never tested as a fragment, so "^x+abc$" cannot match a window.
        assertNull(Search.grep(long.byteInputStream(), { Regex("abc$").containsMatchIn(it) }, 100_000).first)
        assertNull(Search.grep(long.byteInputStream(), { it.endsWith("x") }, 100_000).first)
    }

    @Test fun binaryIsDetectedPerChunk() {
        // A match in the first chunk is reported; a NUL in the chunk holding the match rejects it.
        val first = "hit\n" + "z".repeat(70_000) + "\u0000"
        assertEquals("hit", Search.grep(first.byteInputStream(), { it == "hit" }, 1_000_000).first)
        assertNull(Search.grep("z\u0000hit\n".byteInputStream(), { it == "hit" }, 1_000_000).first)
    }
}
