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

    @Test fun longLinesPreserveBoundariesAndAnchors() {
        val text = "x".repeat(16383) + "abcd" + "y".repeat(49148) + "é"
        fun find(test: (String) -> Boolean) = Search.grep(text.byteInputStream(), test, 100_000).first
        assertNotNull(find { it.contains("xabcd") })
        assertNotNull(find { Regex("abcdy+é$").containsMatchIn(it) })
        assertNull(find { it.endsWith("a") })
        assertNull(Search.grep(text.byteInputStream(), { it.contains("abcd") }, 16384).first)
    }
}
