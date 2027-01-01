// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.search

import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.editor.SearchPatternException
import dev.muntedcrocodile.filexplorer.editor.SearchTimeoutException
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CancellationException

class NameSearchTest {
    // Only compiled and matched against names here; nothing is listed.
    private fun query(pattern: String, mode: MatchMode, caseSensitive: Boolean = false) =
        SearchQuery(Location.Local("/unused"), pattern, mode, caseSensitive)
    private fun matcher(q: SearchQuery): (String) -> Boolean = Search.nameMatch(q).let { m -> { name -> m.matches(name, Guard()) } }
    private fun matches(pattern: String, name: String, mode: MatchMode = MatchMode.GLOB, caseSensitive: Boolean = false) =
        matcher(query(pattern, mode, caseSensitive))(name)

    @Test fun backtrackingNamePatternsAreDecidedAndTimeoutsAreReported() {
        FileSystems.register(JavaIoFileSystem)
        val dir = Files.createTempDirectory("names").toFile()
        try {
            File(dir, "a".repeat(200)).writeText("x")
            File(dir, "x=y").writeText("x")
            File(dir, "folder").mkdir()
            val root = Location.Local(dir.absolutePath)
            fun events(q: SearchQuery, budget: Long = Search.NAME_BUDGET_NANOS) = runBlocking {
                withTimeout(30_000) { Search.run(q, nameBudgetNanos = budget).toList() }
            }
            for ((mode, pattern) in listOf(MatchMode.REGEX to ".*.*.*.*.*.*=", MatchMode.GLOB to "*a*a*a*a*a*a*a*a*b")) {
                val all = events(SearchQuery(root, pattern, mode))
                assertEquals(pattern, emptyList<Any>(), all.filterIsInstance<SearchEvent.Problem>())
                assertEquals(pattern, if (mode == MatchMode.REGEX) listOf("x=y") else emptyList<String>(),
                    all.filterIsInstance<SearchEvent.Match>().map { it.entry.name })
            }
            // Skipped, never "no match". An entry the filters exclude is not skipped.
            val late = events(SearchQuery(root, "a", MatchMode.REGEX, type = TypeFilter.DIRECTORIES), budget = 0)
            assertEquals(listOf(Search.TIMED_OUT), late.filterIsInstance<SearchEvent.Problem>().map { it.message })
        } finally { dir.deleteRecursively() }
    }

    @Test fun stopAndTheBudgetFireInsideANameMatch() {
        val match = Search.nameMatch(query("(?:a?b?c?d?e?){350}=", MatchMode.REGEX))
        val name = "a".repeat(5_000)
        var checks = 0
        assertThrows(CancellationException::class.java) { match.matches(name, Guard { if (++checks == 20) throw CancellationException() }) }
        assertEquals(20, checks)
        assertThrows(SearchTimeoutException::class.java) { match.matches(name, Guard(budgetNanos = 5_000_000)) }
    }

    @Test fun unsupportedPatternsAreErrors() {
        for (bad in listOf("(?:(?=)){2000000000}b", "(?x)a{2000, 2000}", "((a{100}){100})b", "a(?!b)", "(?<=a)b", "(a)\\1", "a++", "(")) {
            val e = assertThrows(bad, SearchPatternException::class.java) { matcher(query(bad, MatchMode.REGEX)) }
            assertFalse(e.message.isNullOrBlank())
        }
    }

    /** RE2/J accepts these, but would match something else than java.util.regex did. */
    @Test fun patternsWithAnotherMeaningInRe2jAreErrors() {
        for (bad in listOf(
            // Back-references that RE2/J reads as octal chars.
            "^(.)\\10[.]txt$", "(a)\\11", "(\\d)\\100", "[\\12]",
            // Set operations and nested sets, which it reads as literal chars and an early end.
            "^[a-z&&[^aeiou]]+[.]txt$", "[a-z&&b]", "[^a&&b]", "[a[bc]]", "[\\w--[a]]", "[[]", "[[:a]",
            "\\v", "[\\v]", "(?U)a", "(?i-U:a)", "a\\b{g}", "\\0101",
        )) {
            val e = assertThrows(bad, SearchPatternException::class.java) { matcher(query(bad, MatchMode.REGEX)) }
            assertTrue(e.message, e.message!!.startsWith("Invalid pattern: "))
        }
        val reference = assertThrows(SearchPatternException::class.java) { matcher(query("(a)\\10", MatchMode.REGEX)) }
        assertTrue(reference.message, reference.message!!.endsWith("(lookaround and backreferences aren't supported)"))
        for ((good, name) in listOf("[[:alpha:]]+" to "x", "[^[:digit:]x]" to "a", "[(?x]" to "?", "[(?U]" to "U", "a&&b" to "a&&b", "[a&b]" to "&",
            "\\[a[\\[]\\]" to "[a[]", "[]a]" to "]", "[^]a]" to "b", "\\Q[a[&&\\10]\\E" to "[a[&&\\10]", "\\Q[[" to "[[", "\\012" to "\n", "\\\\1" to "\\1",
            "x\\b[.]" to "x.")) {
            assertTrue(good, matches(good, name, MatchMode.REGEX))
        }
    }

    /** \w, \d and their opposites know every letter and digit, also inside brackets. \s and \b stay ASCII. */
    @Test fun wordAndDigitClassesAreNotAsciiOnly() {
        // The emoji is newer than RE2/J's Unicode tables.
        for ((pattern, yes, no) in listOf(
            Triple("^\\w+[.]jpg$", listOf("été.jpg", "e\u0301te\u0301.jpg", "Снимок_1.jpg", "写真.jpg", "٣.jpg"), listOf("a b.jpg", "🥰.jpg", "².jpg")),
            Triple("^\\W+$", listOf("🥰", " - ", "₽₿"), listOf("é", "_", "٣")),
            Triple("^\\d+$", listOf("12", "٣٤"), listOf("é", "²", "x")),
            Triple("^\\D+$", listOf("é", "🥰"), listOf("1", "٣")),
            Triple("^[\\w-]+$", listOf("été-٣_"), listOf("é.", "🥰")),
            Triple("^[\\w-z]$", listOf("-", "é"), listOf(".")),
            Triple("^[^\\w-]$", listOf(".", "🥰"), listOf("é", "-", "٣")),
            Triple("^[\\W\\d]+$", listOf("100₽", "₺ 5"), listOf("100e", "_")),
            Triple("^[\\W1]$", listOf("🥰", "⏸", "₽", "₺", "₿", "$", " ", "²", "1"), listOf("é", "_", "٣", "2")),
            Triple("^[^\\W_]+$", listOf("é٣写"), listOf("_", "-", "🥰", "⏸", "₽", "₿")),
            Triple("^[\\d.]+$", listOf("٣.1"), listOf("é")),
            Triple("^[^\\d]$", listOf("é", "🥰"), listOf("1", "٣")),
            Triple("^[\\D1]$", listOf("é", "1", "🥰"), listOf("2", "٣")),
            Triple("^[^\\D1]$", listOf("2", "٣"), listOf("é", "1")),
            Triple("^\\s$", listOf(" "), listOf("\u00a0")),
            Triple("\\bt", listOf("t", "ét"), listOf("at")),
            Triple("^\\Q\\w\\E$", listOf("\\w"), listOf("é", "w")),
            Triple("^\\\\w$", listOf("\\w"), listOf("é", "\\é")),
        )) for (sensitive in listOf(true, false)) {
            for (name in yes) assertTrue("$pattern on $name", matches(pattern, name, MatchMode.REGEX, sensitive))
            for (name in no) assertFalse("$pattern on $name", matches(pattern, name, MatchMode.REGEX, sensitive))
        }
    }

    @Test fun oppositeClassesAreExactForEveryCodePoint() {
        // Low surrogates first, so that none follows a high one and makes a pair.
        val order = (0xDC00..0xDFFF) + (0xD800..0xDBFF) + (0 until 0xD800) + (0xE000..Character.MAX_CODE_POINT)
        val all = StringBuilder().apply { order.forEach { appendCodePoint(it) } }.toString()
        for (sensitive in listOf(true, false)) {
            fun members(cls: String) = java.util.BitSet().apply {
                val m = Patterns.compile("$cls+", sensitive).matcher(all)
                while (m.find()) {
                    var i = m.start()
                    while (i < m.end()) { val c = all.codePointAt(i); set(c); i += Character.charCount(c) }
                }
            }
            fun java.util.BitSet.not() = (clone() as java.util.BitSet).apply { flip(0, Character.MAX_CODE_POINT + 1) }
            fun java.util.BitSet.with(chars: String) = (clone() as java.util.BitSet).apply { chars.forEach { set(it.code) } }
            fun check(cls: String, expected: java.util.BitSet) {
                val wrong = members(cls).apply { xor(expected) }
                assertTrue("$cls, match case $sensitive: ${wrong.cardinality()} wrong, first ${wrong.nextSetBit(0).toString(16)}", wrong.isEmpty)
            }
            val word = members("\\w")
            val digit = members("\\d")
            assertTrue(word.cardinality() > 100_000 && digit.cardinality() > 400)
            for (cls in listOf("[\\w]", "[^\\W]", "[^\\W\\W]")) check(cls, word)
            for (cls in listOf("\\W", "[\\W]", "[^\\w]", "[\\W\\W]")) check(cls, word.not())
            for (cls in listOf("[\\d]", "[^\\D]")) check(cls, digit)
            for (cls in listOf("\\D", "[\\D]", "[^\\d]")) check(cls, digit.not())
            check("[\\W\\d]", word.not().apply { or(digit) })
            check("[^\\W\\d]", word.not().apply { or(digit) }.not())
            check("[^\\W_]", word.not().with("_").not())
            // Not the range a-z.
            val az = if (sensitive) "a-z" else "a-zAZ"
            check("[a\\W-z]", word.not().with(az))
            check("[^a\\W-z]", word.not().with(az).not())
        }
    }

    @Test fun globs() {
        assertTrue(matches("*.t?t", "notes.txt")); assertFalse(matches("*.t?t", "notes.txt.bak"))
        // Case, beyond ASCII and beyond simple pairs.
        assertTrue(matches("*Été*", "ÉTÉ.jpg")); assertFalse(matches("*Été*", "ÉTÉ.jpg", caseSensitive = true))
        assertTrue(matches("*istanbul*", "İSTANBUL")); assertTrue(matches("σ?", "ςx")); assertTrue(matches("в", "\u1c80"))
        // ß has no single capital in Java, so it is not a case variant like the others.
        assertTrue(matches("*STRAẞE*", "straße.txt")); assertTrue(matches("[ẞ]", "ß")); assertTrue(matches("ß", "ẞ"))
        assertFalse(matches("ẞ", "ß", caseSensitive = true)); assertFalse(matches("[!ẞ]", "ß"))
        // * and ? stop at a line break in a name; a class does not.
        assertFalse(matches("*", "a\nb")); assertFalse(matches("a?b", "a\nb")); assertTrue(matches("a[!x]b", "a\nb"))
        assertFalse(matches("a", "a\n"))
        assertTrue(matches("[!x]", "y")); assertFalse(matches("[!x]", "X")); assertTrue(matches("[!x]", "X", caseSensitive = true))
        assertTrue(matches("a[b", "a[b")); assertTrue(matches("a[]b", "a[]b")); assertTrue(matches("?", "🚀"))
        assertTrue(matches("{a}(b)\\", "{A}(B)\\"))
    }

    /** The glob matcher this search had before RE2/J, except that it quotes whole code points. It quoted
     * each half of a surrogate pair, so an emoji in a glob never matched. */
    private fun previousGlob(glob: String, caseSensitive: Boolean): java.util.regex.Pattern {
        val sb = StringBuilder("^")
        var i = 0
        while (i < glob.length) {
            when (val c = glob.codePointAt(i).let { String(Character.toChars(it)) }) {
                "*" -> sb.append(".*")
                "?" -> sb.append('.')
                "[" -> {
                    val end = glob.indexOf(']', i + 1)
                    if (end > i + 1) {
                        var cls = glob.substring(i + 1, end)
                        if (cls.startsWith("!")) cls = "^" + cls.substring(1)
                        sb.append('[').append(cls.replace("\\", "\\\\")).append(']')
                        i = end
                    } else sb.append("\\[")
                }
                else -> { sb.append(java.util.regex.Pattern.quote(c)); i += c.length - 1 }
            }
            i++
        }
        val flags = if (caseSensitive) 0 else java.util.regex.Pattern.CASE_INSENSITIVE or java.util.regex.Pattern.UNICODE_CASE
        return java.util.regex.Pattern.compile(sb.append('$').toString(), flags)
    }

    @Test fun globsMatchAsBefore() {
        val random = java.util.Random(20261225)
        fun pick(from: List<String>) = from[random.nextInt(from.size)]
        val chars = listOf("a", "b", "c", "A", "B", "-", "!", "^", "&", "\\", "i", "I", "İ", "ı", "s", "ſ", "k", "\u212a", "é", "É", "ß", "ẞ",
            "σ", "ς", "Σ", "в", "В", "\u1c80", ".", "{", "}", "]", ":", "\n", "\r", "\u0085", "\u2028", "🚀", "𐐀", "𐐨")
        val inClass = chars + listOf("&&", "&&", "-", "-", "a-c", "A-Z", "à-ü", "а-я")
        var valid = 0
        var matched = 0
        repeat(4_000) { round ->
            val glob = (0..random.nextInt(4)).joinToString("") {
                when (random.nextInt(6)) {
                    0 -> "*"
                    1 -> "?"
                    2, 3 -> "[" + pick(listOf("", "", "!", "^")) + (0..random.nextInt(4)).joinToString("") { pick(inClass) } + (if (random.nextInt(20) == 0) "[" else "") + "]"
                    4 -> pick(listOf("[", "]"))
                    else -> pick(chars)
                }
            }
            // Java has no consistent meaning for && without a set on both sides: it may ignore it, unite or crash.
            if (listOf("&&&", "&&]", "[&&", "[!&&", "[^&&").any { it in glob }) return@repeat
            val sensitive = random.nextBoolean()
            val before = try { previousGlob(glob, sensitive) } catch (_: java.util.regex.PatternSyntaxException) { null }
            val now = try { matcher(query(glob, MatchMode.GLOB, sensitive)) } catch (_: SearchPatternException) { null }
            val label = "round $round, case ${if (sensitive) "matched" else "ignored"}: $glob"
            assertEquals(label, before == null, now == null)
            if (before == null || now == null) return@repeat
            valid++
            val names = chars + List(40) { (0..random.nextInt(4)).joinToString("") { pick(chars) } }
            for (name in names) {
                // Java matched ẞ with ß but not the other way round; both ways match now.
                if (!sensitive && "ß" in glob && "ẞ" in name) continue
                val expected = before.matcher(name).matches()
                if (expected) matched++
                assertEquals("$label on ${name.map { it.code.toString(16) }}", expected, now(name))
            }
        }
        assertTrue("$valid valid, $matched matched", valid > 1_500 && matched > 2_000)
    }

    /** RE2/J never returns from ignoring the case of these letters. The smoke test repeats this on Android. */
    @Test fun lettersThatWouldHangAreRefusedAndNoOthers() {
        val listed = File("src/androidTest/assets/refused-folds.txt").readLines().map { it.toInt(16) }
        for (c in 0..Character.MAX_CODE_POINT) {
            if (Character.toLowerCase(c) == c && Character.toUpperCase(c) == c) continue
            val letter = String(Character.toChars(c))
            if (c !in listed) { Patterns.compile(letter, caseSensitive = false); continue }
            for (bad in listOf(letter, "\\x{${c.toString(16)}}", "[a$letter]", "\\Q$letter\\E")) {
                val e = assertThrows(SearchPatternException::class.java) { Patterns.compile(bad, caseSensitive = false) }
                assertEquals(Patterns.NEEDS_MATCH_CASE, e.message)
                assertThrows(SearchPatternException::class.java) { Patterns.compile("(?i)$bad", caseSensitive = true) }
                Patterns.compile(bad, caseSensitive = true)
            }
        }
        for (bad in listOf("[\\x80-\\x{ffff}]", "[--\\x{2000}]", "[\\x{1000}-\u1fff]", "[^a-\u2000]")) {
            assertThrows(bad, SearchPatternException::class.java) { Patterns.compile(bad, caseSensitive = false) }
        }
        for (ok in listOf("[а-я]", "[^\\x00-\\x7f]", "[\\x{4e00}-\\x{9fff}]", "a-b", "-", "\\p{L}+", "[\\w-]")) Patterns.compile(ok, caseSensitive = false)
    }
}
