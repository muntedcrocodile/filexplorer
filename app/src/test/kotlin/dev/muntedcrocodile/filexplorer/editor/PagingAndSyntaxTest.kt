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

    @Test fun everyLanguageIsKnownByItsNames() {
        for ((language, names) in mapOf(
            "C" to "a.c a.h", "C++" to "a.cc a.cpp a.cxx a.c++ a.hh a.hpp a.hxx a.h++ a.ino", "Java" to "a.java",
            "Kotlin" to "a.kt build.gradle.kts", "Python" to "a.py a.pyw a.pyi",
            "Shell" to "a.sh a.bash a.zsh a.ksh a.mksh a.ash a.dash a.fish a.bashrc a.zshrc a.profile .envrc CMakeLists.txt " +
                ".bashrc .bash_profile .bash_logout .zshrc .zprofile .zshenv .profile .kshrc .mkshrc",
            "JavaScript" to "a.js a.mjs a.cjs a.jsx", "TypeScript" to "a.ts a.mts a.cts a.tsx",
            "JSON" to "a.json a.jsonc a.json5 a.geojson a.webmanifest", "YAML" to "a.yaml a.yml", "TOML" to "a.toml",
            "INI" to "a.ini a.cfg a.conf a.properties a.prop a.desktop a.service a.gitconfig a.editorconfig a.env " +
                ".gitconfig .editorconfig .npmrc .gitmodules .env .env.local .env.sh",
            "XML" to "a.xml a.xsd a.xsl a.xslt a.svg a.plist a.pom a.xaml a.csproj", "HTML" to "a.html a.htm a.xhtml a.vue",
            "CSS" to "a.css a.scss a.less", "Markdown" to "a.md a.markdown a.mdown a.mkd", "Go" to "a.go", "Rust" to "a.rs", "SQL" to "a.sql",
            "Makefile" to "Makefile GNUmakefile BSDmakefile a.mk a.mak",
            "Dockerfile" to "Dockerfile Containerfile Dockerfile.dev Dockerfile.sh a.dockerfile .env.dockerfile",
            "Plain text" to "a.txt kt bashrc env a.zprofile a.npmrc a. README a.kt.bak",
        )) for (name in names.split(' ')) assertEquals(name, language, Syntax.detect(name).name)
        for ((language, interpreter) in listOf("JavaScript" to "env node", "Makefile" to "make -f", "Plain text" to "env perl", "Shell" to "fish")) {
            assertEquals(language, Syntax.detect("tool", "#!/usr/bin/$interpreter").name)
        }
    }

    @Test fun eachScannerSplitsALineAsExpected() {
        fun check(name: String, line: String, vararg expected: Pair<String, Tok>) =
            assertEquals("$name: $line", expected.toList(), kinds(Syntax.detect(name), line))
        check("a.ini", "  [a b] c", "  " to Tok.PLAIN, "[a b]" to Tok.HEADING, " c" to Tok.PLAIN)
        check("a.ini", "[open", "[open" to Tok.HEADING)
        check("a.ini", "; a=1", "; a=1" to Tok.COMMENT)
        check("a.ini", " a'='b: 2", " " to Tok.PLAIN, "a'='b" to Tok.KEY, ": " to Tok.PLAIN, "2" to Tok.NUMBER)
        check("a.ini", "=yes", "=" to Tok.PLAIN, "yes" to Tok.LITERAL)
        check("a.yaml", "- - a: b", "- - " to Tok.PLAIN, "a" to Tok.KEY, ": b" to Tok.PLAIN)
        check("a.yaml", "a:b: no", "a:b" to Tok.KEY, ": " to Tok.PLAIN, "no" to Tok.LITERAL)
        check("a.yaml", "'x: y': 1", "'x: y'" to Tok.KEY, ": " to Tok.PLAIN, "1" to Tok.NUMBER)
        check("a.yaml", "it's: 1", "it's" to Tok.KEY, ": " to Tok.PLAIN, "1" to Tok.NUMBER)
        check("a.yaml", "a # b: c", "a " to Tok.PLAIN, "# b: c" to Tok.COMMENT)
        check("a.yaml", "--- true", "---" to Tok.KEYWORD, " " to Tok.PLAIN, "true" to Tok.LITERAL)
        check("Makefile", "all: x", "all" to Tok.FUNCTION, ": x" to Tok.PLAIN)
        check("Makefile", "A ?= 1", "A " to Tok.KEY, "?= " to Tok.PLAIN, "1" to Tok.NUMBER)
        check("Dockerfile", "  Run x", "  " to Tok.PLAIN, "Run" to Tok.KEYWORD, " x" to Tok.PLAIN)
        check("a.xml", "<?x?>a&lt;b& c", "<?x?>" to Tok.META, "a" to Tok.PLAIN, "&lt;" to Tok.LITERAL, "b& c" to Tok.PLAIN)
        check("a.xml", "<!-- a --><b", "<!-- a -->" to Tok.COMMENT, "<b" to Tok.TAG)
        check("a.xml", "<![CDATA[x]]>y", "<![CDATA[x]]>" to Tok.STRING, "y" to Tok.PLAIN)
        check("a.md", "- a `b` [c](d) **e", "-" to Tok.KEYWORD, " a " to Tok.PLAIN, "`b`" to Tok.STRING, " " to Tok.PLAIN,
            "[c](d)" to Tok.ATTR, " " to Tok.PLAIN, "**" to Tok.KEYWORD, "e" to Tok.PLAIN)
        check("a.rs", "#[a] 'b 'c'", "#[a] 'b 'c'" to Tok.META)
        check("a.rs", "x #[a] 'b 'c'", "x " to Tok.PLAIN, "#[a]" to Tok.META, " " to Tok.PLAIN, "'b" to Tok.META, " " to Tok.PLAIN, "'c'" to Tok.STRING)
        check("a.sh", "a#b \${c\${d}}e '\\'#", "a#b " to Tok.PLAIN, "\${c\${d}}" to Tok.VARIABLE, "e " to Tok.PLAIN, "'\\'" to Tok.STRING, "#" to Tok.PLAIN)
        check("a.js", "f(0x1e+2, 1e+2)", "f" to Tok.FUNCTION, "(" to Tok.PLAIN, "0x1e" to Tok.NUMBER, "+" to Tok.PLAIN, "2" to Tok.NUMBER,
            ", " to Tok.PLAIN, "1e+2" to Tok.NUMBER, ")" to Tok.PLAIN)
        check("a.css", "a-b: c /* d", "a-b" to Tok.KEY, ": c " to Tok.PLAIN, "/* d" to Tok.COMMENT)
        check("a.sql", "SELECT 1 -- x", "SELECT" to Tok.KEYWORD, " " to Tok.PLAIN, "1" to Tok.NUMBER, " " to Tok.PLAIN, "-- x" to Tok.COMMENT)
    }
}
