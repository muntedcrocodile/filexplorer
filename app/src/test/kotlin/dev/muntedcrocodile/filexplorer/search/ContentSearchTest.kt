// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.search

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class ContentSearchTest {
    // Polynomial backtracking that runs for hours on 5,000 chars. (\w+\s?)+$ is slow on Android's
    // ICU engine but the desktop JDK finishes it, so it would not exercise Stop here.
    private val CATASTROPHIC = ".*.*.*.*.*.*="

    private fun literal(text: String) = ContentMatch.of(text, regex = false, caseSensitive = true)
    private fun regex(text: String) = ContentMatch.of(text, regex = true, caseSensitive = true)
    private fun grep(text: String, m: ContentMatch, limit: Long = 1_000_000, guard: Search.Guard = Search.Guard()) =
        Search.grep(text.byteInputStream(), m, limit, guard)

    private fun oneByteReads(bytes: ByteArray): InputStream = object : ByteArrayInputStream(bytes) {
        override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 1))
    }

    @Test fun splitUtf8AndEof() {
        val text = "naïve café 🚀"
        val bytes = text.toByteArray()
        assertEquals(Search.Grep(text, bytes.size.toLong()), Search.grep(oneByteReads(bytes), regex("^naïve café 🚀$"), 8192))
        assertEquals(Search.Grep("a�", 2L), grep("aé", regex("^a.$"), limit = 2))
    }

    @Test fun binaryAndEmptyInputNeverMatch() {
        assertNull(grep("match\n\u0000", literal("match")).hit)
        assertEquals(Search.Grep(null, 0L), grep("match", literal("match"), limit = 0))
    }

    @Test fun binaryIsDecidedByPrefixWhateverTheReadSizes() {
        val early = ("hit\n" + "z".repeat(4_000) + "\u0000").toByteArray()
        assertNull(Search.grep(oneByteReads(early), literal("hit"), 1_000_000).hit)
        assertNull(Search.grep(ByteArrayInputStream(early), literal("hit"), 1_000_000).hit)
        val late = ("hit\n" + "z".repeat(9_000) + "\u0000").toByteArray()
        assertEquals("hit", Search.grep(oneByteReads(late), literal("hit"), 1_000_000).hit)
        assertEquals("hit", Search.grep(ByteArrayInputStream(late), literal("hit"), 1_000_000).hit)
    }

    @Test fun longLinesUseOverlappingWindowsForLiterals() {
        val text = "x".repeat(16383) + "abcd" + "y".repeat(49148) + "é"
        // "xabcd" straddles the first 16,384-char window boundary.
        assertTrue(grep(text, literal("xabcd"), limit = 100_000).hit!!.contains("xabcd"))
        assertTrue(grep(text, literal("yé"), limit = 100_000).hit!!.contains("yé"))
        assertNull(grep(text, literal("abcd"), limit = 16384).hit)
        // The snippet shows the match, not the start of its window.
        val far = "q".repeat(30_000) + "needle" + "q".repeat(30_000)
        assertTrue(grep(far, literal("needle")).hit!!.contains("needle"))
        // Longest allowed literal, straddling a window edge.
        val long = "L".repeat(ContentMatch.MAX_LITERAL)
        assertNotNull(grep("x".repeat(12_000) + long + "x".repeat(20_000), literal(long)).hit)
        assertThrows(IllegalArgumentException::class.java) { literal("L".repeat(ContentMatch.MAX_LITERAL + 1)) }
    }

    @Test fun countedRepetitionIsCapped() {
        // Zero-width repetition never reads text, so Stop and the time budget could not end it.
        for (bad in listOf("(?:(?=)){2000000000}b", "a{1001}", "a{2,1001}", "a{1001,}", "(?:(?:a{100}b){100})c", "a{99999999999999999999}")) {
            assertThrows(bad, IllegalArgumentException::class.java) { regex(bad) }
        }
        for (ok in listOf("a{1000}", "(?:a{10}){100}", "\\{5000}", "[{]{2}", "\\Q{5000}\\E", "a{2,}b")) regex(ok)
    }

    @Test fun repeatCapCannotBeBypassed() {
        // Comments mode lets spaces or comments sit inside {n, m}; it is refused outright.
        for (bad in listOf("(?x)a{2000, 2000}", "(?x)(?:(?=)){2000000000 }b", "(?ix)a", "(?x:a{ 2 })b", "(?x)a{2#c\n}")) {
            val e = assertThrows(bad, IllegalArgumentException::class.java) { regex(bad) }
            assertTrue(e.message!!.contains("(?x)"))
        }
        // Class tracking follows Java: \Q…\E quotes inside a class, a leading ] is literal, [ nests,
        // and \x{h…h} is one character.
        for (bad in listOf("[\\Q[\\E]a{2000}", "[\\Q[\\E](?:(?=)){2000000000}b", "[^]a]{2000}", "[a[]b]]{2000}",
            "\\x{2014}{2000}", "(?:[\\Q]\\E]{100}){100}")) {
            assertThrows(bad, IllegalArgumentException::class.java) { regex(bad) }
        }
        for (ok in listOf("(?-x)a{10}", "(?i)a{3}", "\\x{2014}{2}", "[\\Q[\\E]{2}", "[]a]{2}", "[\\Q{5000}\\E]")) regex(ok)
    }

    @Test fun regexMatchesLongLinesWithRealAnchorsOnly() {
        val minified = "x".repeat(50_000) + "TODO" + "y".repeat(100)
        assertTrue(grep(minified, regex("TO+DO")).hit!!.contains("TODO"))
        // Across the first window edge.
        assertNotNull(grep("x".repeat(16383) + "abcd" + "y".repeat(40_000), regex("x{5}abcd")).hit)
        // $ and ^ match at the real line edges, never at a window cut.
        assertNotNull(grep("x".repeat(Search.LINE_CAP) + "abc", regex("abc$")).hit)
        assertNull(grep("x".repeat(Search.LINE_CAP * 2) + "y", regex("x$")).hit)
        assertNull(grep("x".repeat(Search.LINE_CAP) + "y".repeat(100), regex("^y")).hit)
        assertNotNull(grep("x".repeat(Search.LINE_CAP) + "y".repeat(100), regex("(?<=x)y")).hit)
        // Whole lines (with CRLF) keep normal anchors.
        assertEquals("start abc end", grep("${"x".repeat(Search.LINE_CAP)}\nstart abc end\r\n", regex("^start.*end$")).hit)
    }

    @Test fun stopEndsACatastrophicRegexQuickly() {
        val text = "a".repeat(5_000) + "!"
        val stopAt = System.nanoTime() + 200_000_000
        val started = System.nanoTime()
        assertThrows(CancellationException::class.java) {
            grep(text, regex(CATASTROPHIC), guard = Search.Guard(isActive = { System.nanoTime() < stopAt }, budgetNanos = Long.MAX_VALUE / 2))
        }
        assertTrue(System.nanoTime() - started < 3_000_000_000)
    }

    @Test fun regexOverBudgetIsReportedAndSkipped() {
        val started = System.nanoTime()
        val result = grep("a".repeat(5_000) + "!", regex(CATASTROPHIC), guard = Search.Guard(budgetNanos = 200_000_000))
        assertTrue(result.timedOut)
        assertNull(result.hit)
        assertTrue(System.nanoTime() - started < 3_000_000_000)
    }
}
