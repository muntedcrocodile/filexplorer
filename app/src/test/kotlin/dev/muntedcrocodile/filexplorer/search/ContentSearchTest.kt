// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.search

import java.io.ByteArrayInputStream
import dev.muntedcrocodile.filexplorer.editor.SearchPatternException
import java.io.InputStream
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class ContentSearchTest {
    // Close to the largest pattern accepted: a thousand steps or more per char of text.
    private val SLOW = "(?:a?b?c?d?e?){350}="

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
        assertEquals(Search.Grep(null, 2L, truncated = true), grep("aé", regex("^a.$"), limit = 2))
    }

    @Test fun aByteLimitDoesNotMakeTheEndOfALine() {
        val ends = regex("ERROR$")
        assertEquals(Search.Grep(null, 5, truncated = true), grep("ERRORS", ends, limit = 5))
        assertEquals("ERROR", grep("ERROR", ends, limit = 5).hit)
        assertEquals("ERROR", grep("ERRORS", literal("ERROR"), limit = 5).hit)
        assertEquals("ERROR", grep("ERRORS", regex("ERROR"), limit = 5).hit)
        assertEquals("ERROR", grep("ERROR\nmore", ends, limit = 5).hit)
    }

    @Test fun binaryAndEmptyInputNeverMatch() {
        assertNull(grep("match\n\u0000", literal("match")).hit)
        assertEquals(Search.Grep(null, 0L, truncated = true), grep("match", literal("match"), limit = 0))
    }

    @Test fun textAfterTheLimitIsReportedAsNotSearched() {
        val text = "x\n".repeat(50_000) + "needle\n"
        assertEquals(Search.Grep(null, 100_000L, truncated = true), grep(text, literal("needle"), limit = 100_000))
        // Found, or read to its end: nothing to report.
        assertFalse(grep(text, literal("x"), limit = 100_000).truncated)
        assertEquals(Search.Grep(null, 100_000L), grep("x\n".repeat(50_000), literal("needle"), limit = 100_000))
        // Binary files are left out whatever their size.
        assertFalse(grep("\u0000$text", literal("needle"), limit = 100_000).truncated)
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

    @Test fun largeRepeatsAreRefused() {
        for (bad in listOf("a{1001}", "a{2,1001}", "a{1001,}", "((a{100}){100})b", "(?:(?:a{100}b){100})c", "(?:a?b?c?d?e?){1000}",
            "a{1000}\\Q\\E{1000}", "a{100}\\Q\\E{10}\\Q\\E{10}", "(".repeat(20_000) + "a" + ")".repeat(20_000),
            // An empty \Q\E hid these from the cap while java.util.regex ran them.
            "(?:(?=)){1\\Q\\E000000000}b", "(?:(?:(?=)){1\\Q\\E000}){1\\Q\\E000000}b", "(?\\Q\\Ex)(?:(?=)){2000 000 000}b", "(\\Q\\E?x)")) {
            assertThrows(bad.take(60), SearchPatternException::class.java) { regex(bad) }
        }
        for (ok in listOf("a{1000}", "(?:a{10}){100}", ".{0,1000}b", "\\{5000}", "[{]{2}", "\\Q{5000}\\E", "a{2,}b", "[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}",
            // Not comments mode.
            "\\(?x", "[(?x]", "\\Q(?x\\E", "\\Qunclosed")) regex(ok)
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
        assertNotNull(grep("x".repeat(Search.LINE_CAP) + "y".repeat(100), regex("\\By")).hit)
        // Whole lines (with CRLF) keep normal anchors.
        assertEquals("start abc end", grep("${"x".repeat(Search.LINE_CAP)}\nstart abc end\r\n", regex("^start.*end$")).hit)
    }

    @Test fun stopAndTheBudgetFireInsideOneMatch() {
        // One line in one window, so only the engine reading it can reach these checks.
        val line = "a".repeat(Search.LINE_CAP)
        var checks = 0
        assertThrows(CancellationException::class.java) {
            grep(line, regex(SLOW), guard = Search.Guard(isActive = { ++checks < 100 }, budgetNanos = Long.MAX_VALUE / 2))
        }
        assertEquals(100, checks)
        assertEquals(Search.Grep(null, line.length.toLong(), timedOut = true),
            grep(line, regex(SLOW), guard = Search.Guard(budgetNanos = 5_000_000)))
        // And on a very long line.
        assertTrue(grep("a".repeat(900_000), regex(SLOW), guard = Search.Guard(budgetNanos = 200_000_000)).timedOut)
    }

    @Test fun backtrackingPatternsAreLinear() {
        assertEquals(Search.Grep(null, 5_001L), grep("a".repeat(5_000) + "!", regex(".*.*.*.*.*.*=")))
    }

    @Test fun edgesOfAWindowAreNotEdgesOfTheLine() {
        // Around window cuts and the places where the next window starts.
        for (edge in listOf(8_128, 8_192, 16_384, 24_512)) for (pad in edge - 6..edge + 6) {
            for (tail in listOf("\r", "\u0085", "\u2028", "\u2029", "a", "_", "🚀")) {
                val line = "-".repeat(pad) + "foo" + tail + "z".repeat(40_000)
                for (anchor in listOf("$", "\\z")) assertNull("$pad $anchor", grep(line, regex("foo$anchor")).hit)
                for (anchor in listOf("^", "\\A")) assertNull("$pad $anchor", grep(line, regex("$anchor(?:foo|oo|o)")).hit)
                assertEquals("$pad $tail", tail !in "a_", grep(line, regex("foo\\b")).hit != null)
                assertEquals("$pad $tail", tail in "a_", grep(line, regex("foo\\B")).hit != null)
                assertNull("$pad", grep(line, regex("\\boo")).hit)
            }
            // A \r cut off from its \n belongs to the line ending, not to the text.
            for (m in listOf(regex("foo\r"), regex("foo[^x]"), literal("foo\r"))) assertNull("$pad", grep("x".repeat(pad) + "foo\r\nz", m).hit)
            assertNotNull("$pad", grep("x".repeat(pad) + "foo\r\nz", regex("foo$")).hit)
            // Half of a surrogate pair is not a char.
            assertNull("$pad", grep("🚀" + "x".repeat(pad) + "🚀" + "x".repeat(30_000), regex("[^🚀x]")).hit)
        }
    }

    /** Short random pieces placed around the edges of every window, compared with RE2/J on the whole line. */
    @Test fun windowedMatchingEqualsWholeLineMatching() {
        val random = java.util.Random(20261225)
        fun pick(options: List<String>) = options[random.nextInt(options.size)]
        val edges = (0..6).flatMap { k -> listOf(8_128, 8_192, 16_384).map { it + 8_128 * k } }.distinct().sorted()
        val pieces = listOf("a", "b", "aa", "ab", "foo", "bar", " ", "\r", "\u0085", "\u2028", "é", "e\u0301", "🚀", "_")
        val atoms = listOf("a", "b", "foo", "bar", "[ab]", "[^a]", ".", "\\w", "\\W", "\\s", "a+", "a+?", "b*", "o{1,2}", "(?:a|ab)", "(a|b)?", "🚀", "é", "\\r")
        val anchors = listOf("$", "^", "\\z", "\\A", "\\b", "\\B", "(?m:$)", "(?m:^)")
        var hits = 0
        var misses = 0
        repeat(1_500) { round ->
            val filler = pick(listOf("x", "_", "-", "a"))
            val line = StringBuilder()
            // From a random edge on, so most first matches are not in the first window.
            for (edge in edges.drop(random.nextInt(6)).take(4)) {
                val at = edge - random.nextInt(16)
                while (line.length < at) line.append(filler)
                repeat(1 + random.nextInt(8)) { line.append(pick(pieces)) }
            }
            val text = line.append("-".repeat(random.nextInt(9_000))).toString().trimEnd('\r')
            val pattern = (0..1 + random.nextInt(4)).joinToString("") { if (random.nextInt(3) == 0) pick(anchors) else pick(atoms) }
            val whole = Patterns.compile(pattern, caseSensitive = true).matcher(text)
            val expected = if (whole.find()) whole.start() else -1
            // Runs of filler can exceed the documented length; those are not promised.
            if (expected >= 0 && whole.end() - expected > ContentMatch.MAX_REGEX) return@repeat
            val hit = Search.grep(text.byteInputStream(), regex(pattern), Long.MAX_VALUE).hit
            val at = "round $round: /$pattern/ expected $expected, got $hit"
            assertEquals(at, expected >= 0, hit != null)
            if (expected < 0) { misses++; return@repeat }
            hits++
            // The snippet starts 60 chars before the match, so it also shows where that was.
            val from = maxOf(0, expected - 60)
            assertTrue(at, text.substring(from, minOf(text.length, from + 200)).trimStart().startsWith(hit!!))
        }
        assertTrue("$hits hits, $misses misses", hits > 200 && misses > 200)
    }

    @Test fun literalWindowsEqualWholeLineSearch() {
        val random = java.util.Random(13)
        repeat(600) { round ->
            val needle = "ab" + "c".repeat(if (round % 10 == 0) random.nextInt(ContentMatch.MAX_LITERAL - 3) else random.nextInt(4)) + "🚀"
            val before = random.nextInt(40_000)
            val text = "x".repeat(before) + (if (random.nextInt(4) == 0) needle.dropLast(2) else needle) + "z".repeat(random.nextInt(30_000))
            for (sensitive in listOf(true, false)) {
                val hit = Search.grep(text.byteInputStream(), ContentMatch.of(needle, regex = false, caseSensitive = sensitive), Long.MAX_VALUE).hit
                assertEquals("round $round at $before", text.contains(needle), hit != null)
            }
        }
    }
}
