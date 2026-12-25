// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.search.Patterns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TextSearchTest {
    private fun starts(r: SearchResult) = (0 until r.count).map { r.start(it) }

    @Test fun literalSearchTreatsRegexCharactersLiterally() {
        val text = "a.b a*b A.B a.b"
        assertEquals(listOf(0, 8, 12), starts(TextSearch.findAll(text, SearchQuery("a.b"))))
        assertEquals(listOf(0, 12), starts(TextSearch.findAll(text, SearchQuery("a.b", matchCase = true))))
        assertEquals(listOf(4), starts(TextSearch.findAll(text, SearchQuery("a*b"))))
    }

    @Test fun regexAndWholeWord() {
        val text = "val x = 10\nvar y = 200\nvalue = 3"
        assertEquals(listOf(8, 19, 31), starts(TextSearch.findAll(text, SearchQuery("\\d+", regex = true))))
        assertEquals(listOf(0), starts(TextSearch.findAll(text, SearchQuery("val", wholeWord = true, matchCase = true))))
        assertEquals(listOf(0, 11), starts(TextSearch.findAll(text, SearchQuery("^va[lr]\\b", regex = true))))
    }

    @Test fun regexFollowsTheRulesOfFileSearch() {
        val text = "été 12 ٣!"
        fun found(pattern: String) = starts(TextSearch.findAll(text, SearchQuery(pattern, regex = true)))
        assertEquals(listOf(0, 4, 7), found("\\w+"))
        assertEquals(listOf(4, 7), found("\\d+"))
        assertEquals(listOf(0, 6, 8), found("[^\\d]+"))
        assertEquals(listOf(3, 6, 8), found("[\\W]"))
        assertEquals(listOf(0), starts(TextSearch.findAll("\\w é", SearchQuery("\\w"))))
        // Symbols newer than RE2/J's Unicode tables.
        assertEquals("x", TextSearch.replaceAll("100₽", SearchQuery("^[\\W\\d]+$", regex = true), "x").text)
        assertEquals("x₿x🥰", TextSearch.replaceAll("é₿1🥰", SearchQuery("[^\\W_]", regex = true), "x").text)
        for (bad in listOf("(a)\\10", "[a-z&&[^b]]", "[a[b]]")) {
            try { TextSearch.findAll("abc", SearchQuery(bad, regex = true)); fail(bad) } catch (e: SearchPatternException) {
                assertTrue(e.message!!.startsWith("Invalid pattern"))
            }
        }
    }

    @Test fun literalReplaceAllIsVerbatim() {
        val r = TextSearch.replaceAll("x+1 x+1", SearchQuery("x+1"), "\$1\\n")
        assertEquals(2, r.count)
        assertEquals("\$1\\n \$1\\n", r.text)
    }

    @Test fun regexReplacementExpandsGroupsAndEscapes() {
        val q = SearchQuery("(\\w+)=(?P<value>\\d+)", regex = true)
        assertEquals("b:1\n;d:22\n;", TextSearch.replaceAll("b=1;d=22;", q, "$1:\${value}\\n").text)
        assertEquals("1<-b;22<-d;", TextSearch.replaceAll("b=1;d=22;", q, "$2<-$1").text)
        assertEquals("\$b;\$d;", TextSearch.replaceAll("b=1;d=22;", q, "\\$$1").text)
        assertEquals("b\td\t", TextSearch.replaceAll("b=1;d=22;", SearchQuery("=\\d+;", regex = true), "\\t").text)
    }

    @Test fun emptyMatchesReplaceAtEveryLineStart() {
        val r = TextSearch.replaceAll("one\ntwo\nthree", SearchQuery("^", regex = true), "// ")
        assertEquals("// one\n// two\n// three", r.text)
        assertEquals(3, r.count)
        assertEquals("XbXX", TextSearch.replaceAll("baaa", SearchQuery("a*", regex = true), "X").text)
    }

    @Test fun replacementAtChecksTheMatchIsStillThere() {
        val q = SearchQuery("(\\d+)", regex = true)
        assertEquals("[42]", TextSearch.replacementAt("a 42 b", q, 2, 4, "[$1]"))
        assertNull(TextSearch.replacementAt("a 42 b", q, 1, 4, "[$1]"))
    }

    @Test fun invalidPatternsAreUserErrors() {
        try { TextSearch.findAll("abc", SearchQuery("(unclosed", regex = true)); fail() } catch (e: SearchPatternException) {
            assertTrue(e.message!!.startsWith("Invalid pattern"))
        }
        try { TextSearch.findAll("abc", SearchQuery("(?=a)", regex = true)); fail() } catch (e: SearchPatternException) {
            assertTrue(e.message!!.contains("lookaround"))
        }
        try { TextSearch.replaceAll("abc", SearchQuery("b", regex = true), "$3"); fail() } catch (e: SearchPatternException) {
            assertTrue(e.message!!.contains("no group 3"))
        }
    }

    @Test fun pathologicalPatternsStayLinear() {
        // Catastrophic for backtracking engines; RE2 handles it in linear time.
        val text = "a".repeat(50_000) + "!"
        val r = TextSearch.findAll(text, SearchQuery("(a+)+$", regex = true), timeoutMs = 10_000)
        assertEquals(0, r.count)
    }

    /** RE2/J never returns from ignoring the case of U+1C80 to U+1C88, alone or in a range. */
    @Test(timeout = 60_000) fun patternsThatWouldHangAskForMatchCase() {
        fun refused(q: SearchQuery) {
            val e = assertThrows("$q", SearchPatternException::class.java) { TextSearch.findAll("abc", q) }
            assertEquals("$q", Patterns.NEEDS_MATCH_CASE, e.message)
        }
        for (regex in listOf("[À-힣]", "[^a-\\x{ffff}]", "x\\x{1c80}", "\\Q\u1c85\\E", "(a|[\\x80-\u1c80]+)")) {
            refused(SearchQuery(regex, regex = true))
            refused(SearchQuery(regex, regex = true, wholeWord = true))
            refused(SearchQuery("(?i)$regex", regex = true, matchCase = true))
            refused(SearchQuery("(?m-s:a)(?si:$regex)", regex = true, matchCase = true))
            TextSearch.findAll("abc", SearchQuery(regex, regex = true, matchCase = true))
        }
        for (c in 0x1c80..0x1c88) {
            val text = "a${c.toChar()}"
            refused(SearchQuery(text))
            refused(SearchQuery(text, wholeWord = true))
            assertEquals(listOf(1), starts(TextSearch.findAll("b$text", SearchQuery(text, matchCase = true))))
        }
    }

    @Test fun plainTextThatOnlyLooksLikeSuchAPatternIsFound() {
        for (text in listOf("[À-힣]", "a-\uffff", "\\x{1c80}", "(?i)[À-힣]")) {
            assertEquals(text, listOf(1), starts(TextSearch.findAll("b$text", SearchQuery(text))))
        }
        for (regex in listOf("[à-ÿ]", "[а-я]", "[\\x{4e00}-\\x{9fff}]", "[^\\x00-\\x7f]")) {
            TextSearch.findAll("abc", SearchQuery(regex, regex = true))
        }
    }

    @Test fun optionalGroupsWithNoOutputStillObserveTemplateLimitsAndCancellation() {
        val query = SearchQuery("(x)?a", regex = true)
        val optional = "$1".repeat(30_000)
        org.junit.Assert.assertThrows(SearchPatternException::class.java) {
            TextSearch.replaceAll("a", query, optional + optional)
        }
        org.junit.Assert.assertThrows(SearchTimeoutException::class.java) {
            TextSearch.replaceAll("a", query, optional, timeoutMs = 0)
        }
        var checks = 0
        org.junit.Assert.assertThrows(java.util.concurrent.CancellationException::class.java) {
            TextSearch.replaceAll("a", query, optional) {
                if (++checks == 2) throw java.util.concurrent.CancellationException()
            }
        }
    }

    @Test fun matchNavigationHelpers() {
        val r = TextSearch.findAll("ab ab ab", SearchQuery("ab"))
        assertEquals(3, r.count)
        assertEquals(1, r.indexAtOrAfter(1))
        assertEquals(0, r.indexAtOrAfter(7)) // wraps
        assertEquals(5, r.end(1))
    }
}
