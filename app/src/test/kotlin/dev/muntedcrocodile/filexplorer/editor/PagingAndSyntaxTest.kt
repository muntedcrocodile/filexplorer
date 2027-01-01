// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PagingAndSyntaxTest {
    private fun pager(bytes: ByteArray, enc: TextEncoding = TextEncoding.UTF8, page: Int = 64, chunk: Int = 2000): TextPager {
        val reads = { off: Long -> bytes.inputStream().apply { skip(off) } }
        return TextPager(reads, bytes.size.toLong(), enc, pageBytes = page, chunkChars = chunk)
    }

    @Test fun pagesCoverTheFileAtLineBoundariesBothWays() {
        val lines = (1..40).map { "line $it" }
        val bytes = lines.joinToString("\n", postfix = "\n").toByteArray()
        val p = pager(bytes)
        val seen = ArrayList<String>()
        val starts = ArrayList<Long>()
        var page = p.pageAt(0)
        while (true) {
            starts.add(page.start)
            seen.addAll(page.rows.map { it.text })
            assertTrue(page.end - page.start <= 64)
            if (page.end >= bytes.size) break
            assertEquals('\n'.code.toByte(), bytes[(page.end - 1).toInt()])
            page = p.pageAt(page.end)
        }
        assertEquals(lines, seen)
        // Every row offset points at its line start.
        p.pageAt(0).rows.forEach { assertEquals("line", String(bytes, it.offset!!.toInt(), 4)) }
        // Walking back from the end ends exactly at each previous start.
        val back = p.pageBefore(starts.last())
        assertEquals(starts.last(), back.end)
        assertTrue(back.rows.first().text.startsWith("line"))
    }

    @Test fun alignedJumpStartsAtNextLine() {
        val bytes = "alpha\nbravo\ncharlie\n".toByteArray()
        val page = pager(bytes).pageAt(2, align = true)
        assertEquals(6L, page.start)
        assertEquals("bravo", page.rows.first().text)
    }

    @Test fun enormousLinesAreChunkedWithoutSplittingCharacters() {
        val line = "ü".repeat(500) // 1000 bytes, one line
        val p = pager(line.toByteArray(), page = 301, chunk = 40)
        val first = p.pageAt(0)
        assertTrue(first.end % 2 == 0L) // never ends mid-character
        assertTrue(first.rows.all { it.text.length <= 40 && !it.text.contains('�') })
        assertEquals(0L, first.rows[0].offset)
        assertNull(first.rows[1].offset)
        val second = p.pageAt(first.end)
        assertTrue(second.rows.none { it.text.contains('�') })
    }

    @Test fun utf16PagesSplitOnCodeUnits() {
        val text = (1..30).joinToString("\n") { "zeile $it" } + "\n"
        val bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE)
        val p = pager(bytes, TextEncoding("UTF-16LE", bom = true), page = 100)
        val all = ArrayList<String>()
        var page = p.pageAt(0)
        assertEquals(2L, page.start)
        while (true) { all.addAll(page.rows.map { it.text }); if (page.end >= bytes.size) break; page = p.pageAt(page.end) }
        assertEquals((1..30).map { "zeile $it" }, all)
    }

    @Test fun hexRows() {
        val bytes = "ABC\u0000ÿ".toByteArray(Charsets.ISO_8859_1)
        assertEquals("00000010  41 42 43 00 ff " + "   ".repeat(3) + " " + "ABC..", HexFormat.row(16, bytes, 0, 5, 8, perRow = 8))
        assertTrue(HexFormat.row(16, bytes, 0, 5, 8, perRow = 8).endsWith(" ABC.."))
        assertEquals(8, HexFormat.offsetDigits(1000))
        assertEquals(9, HexFormat.offsetDigits((1L shl 32) + 1))
    }

    private fun kinds(s: Syntax, line: String, state: Int = 0): List<Pair<String, Tok>> {
        val toks = s.tokenize(line, state).tokens
        return toks.mapIndexed { i, t -> line.substring(t.column, if (i + 1 < toks.size) toks[i + 1].column else line.length) to t.kind }
    }

    @Test fun codeTokens() {
        val k = kinds(Syntax.KOTLIN, "val s = \"x\" // note")
        assertEquals("val" to Tok.KEYWORD, k[0])
        assertTrue(k.contains("\"x\"" to Tok.STRING))
        assertEquals("// note" to Tok.COMMENT, k.last())
        val block = Syntax.C.tokenize("int a; /* open", 0)
        val next = Syntax.C.tokenize("still */ return 1;", block.endState)
        assertEquals(Tok.COMMENT, next.tokens.first().kind)
        assertEquals(0, next.endState)
        assertTrue(kinds(Syntax.C, "#include <stdio.h>").all { it.second == Tok.META })
        val py = Syntax.PYTHON.tokenize("x = \"\"\"doc", 0)
        assertTrue(py.endState != 0)
        assertEquals(0, Syntax.PYTHON.tokenize("end\"\"\"", py.endState).endState)
    }

    @Test fun configTokens() {
        assertEquals("name" to Tok.KEY, kinds(Syntax.YAML, "  name: value # c").first { it.second == Tok.KEY })
        assertEquals("[server]" to Tok.HEADING, kinds(Syntax.INI, "[server]")[0])
        assertEquals("port " to Tok.KEY, kinds(Syntax.INI, "port = 80")[0])
        assertEquals("\"key\"" to Tok.KEY, kinds(Syntax.JSON, "{\"key\": \"v\"}")[1])
        assertEquals("FROM" to Tok.KEYWORD, kinds(Syntax.DOCKERFILE, "FROM alpine")[0])
        assertTrue(kinds(Syntax.SHELL, "echo \$HOME # hi").contains("\$HOME" to Tok.VARIABLE))
        assertTrue(kinds(Syntax.SHELL, "echo \$#").none { it.second == Tok.COMMENT })
        assertTrue(kinds(Syntax.XML, "<a href=\"x\">t</a>").contains("href" to Tok.ATTR))
        assertEquals(Tok.HEADING, kinds(Syntax.MARKDOWN, "# Title")[0].second)
        // Long lines are not tokenized but keep state.
        assertEquals(1, Syntax.C.tokenize("x".repeat(Syntax.MAX_LINE + 1), 1).endState)
    }

    @Test(timeout = 10_000) fun aSlashInsideATagDoesNotStopTheLexer() {
        assertTrue(kinds(Syntax.XML, "<a href=/page>t</a>").contains("page" to Tok.ATTR))
        assertEquals(0, Syntax.XML.tokenize("<a href=/page>", 0).endState)
        // The tag goes on in the next line.
        assertEquals(0, Syntax.XML.tokenize(">", Syntax.XML.tokenize("<br /", 0).endState).endState)
    }

    /** Every text of three characters that mean something to a lexer, from every state that such texts lead to. */
    @Test(timeout = 120_000) fun everySyntaxReachesTheEndOfEveryLine() {
        val chars = "<>/!-&;[]()?\"'`=:#$@{\\*._ a1\t"
        val texts = chars.flatMap { a -> chars.flatMap { b -> chars.map { c -> "$a$b$c" } } } + listOf("<!--", "<![CDATA[", "\"\"\"", "\'\'\'", "```")
        val names = listOf(
            "a.txt", "a.c", "a.cpp", "a.java", "a.kt", "a.py", "a.js", "a.ts", "a.json", "a.sh", "a.xml", "a.html", "a.yaml", "a.toml",
            "a.ini", "a.css", "a.md", "a.go", "a.rs", "a.sql", "Makefile", "Dockerfile",
        )
        for (syntax in names.map { Syntax.detect(it) }.distinct()) {
            val states = mutableListOf(0)
            var next = 0
            while (next < states.size) {
                val state = states[next++]
                for (text in texts) {
                    val end = syntax.tokenize(text, state).endState
                    if (end !in states) states.add(end)
                }
            }
        }
    }

    @Test fun detection() {
        assertEquals(Syntax.KOTLIN, Syntax.detect("Main.kt"))
        assertEquals(Syntax.DOCKERFILE, Syntax.detect("Dockerfile"))
        assertEquals(Syntax.MAKEFILE, Syntax.detect("Makefile"))
        assertEquals(Syntax.YAML, Syntax.detect("ci.YML"))
        assertEquals(Syntax.SHELL, Syntax.detect("deploy", "#!/usr/bin/env bash"))
        assertEquals(Syntax.PYTHON, Syntax.detect("tool", "#!/usr/bin/python3"))
        assertEquals(Syntax.SHELL, Syntax.detect(".bashrc"))
        assertEquals(Syntax.PLAIN, Syntax.detect("README"))
    }
}
