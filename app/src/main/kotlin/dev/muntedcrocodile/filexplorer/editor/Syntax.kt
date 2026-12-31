// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

/** Keep the complete grammar pattern set enumerable for ICU compatibility tests. */
internal enum class SyntaxPattern(val source: String) {
    SHELL("""\b(ba|z|k|mk|da|a|fi)?sh\b"""),
    CHAR_LITERAL("""'(\\(x[0-9a-fA-F]{2}|u\{[0-9a-fA-F]{1,6}\}|.)|[^'\\])'""");

    val regex by lazy { Regex(source) }
}

/** Highlight classes; the editor maps each to a theme colour. */
enum class Tok { PLAIN, KEYWORD, TYPE, LITERAL, NUMBER, STRING, COMMENT, META, FUNCTION, TAG, ATTR, KEY, HEADING, VARIABLE }

/** A run of [kind] starting at [column] and lasting until the next token. */
data class Token(val column: Int, val kind: Tok)

class LineTokens(val tokens: List<Token>, val endState: Int)

enum class SyntaxMode { CODE, MARKUP, MARKDOWN, INI, YAML, MAKE, DOCKER, PLAIN }

/**
 * A small, line-incremental lexer description. It deliberately covers comments, strings, keywords,
 * numbers and keys well instead of attempting full grammars: highlighting stays fast on large files.
 */
class Syntax(
    val name: String,
    val mode: SyntaxMode = SyntaxMode.CODE,
    keywords: String = "",
    types: String = "",
    literals: String = "true false null",
    val lineComments: List<String> = emptyList(),
    val blockComment: Pair<String, String>? = null,
    val quotes: String = "\"'",
    /** Quotes that may span lines (Python/Kotlin triple quotes, JS template literals). */
    val multiline: List<String> = emptyList(),
    val caseInsensitive: Boolean = false,
    /** '@' for annotations/decorators, '#' for C preprocessor lines. */
    val metaPrefix: Char? = null,
    /** '$' for shell/make variables. */
    val variablePrefix: Char? = null,
    /** JSON-style: a string followed by ':' is a key. */
    val stringKeys: Boolean = false,
    /** Rust: 'a is a lifetime unless it is a one-character literal. */
    val strictCharQuote: Boolean = false,
    /** Shell-like: '#' starts a comment only at line start or after whitespace. */
    val hashNeedsSpace: Boolean = false,
    val identExtra: String = "_",
) {
    private fun words(s: String) = s.split(' ', '\n').filter { it.isNotBlank() }.map { if (caseInsensitive) it.lowercase() else it }.toHashSet()
    val keywords: Set<String> = words(keywords)
    val types: Set<String> = words(types)
    val literals: Set<String> = words(literals)

    fun tokenize(line: CharSequence, state: Int): LineTokens = Lexer(this, line, state).run()

    companion object {
        const val MAX_LINE = 10_000

        private const val C_KW = "auto break case const continue default do else enum extern for goto if inline register restrict return sizeof static struct switch typedef union volatile while"
        private const val C_TYPES = "char double float int long short signed unsigned void bool size_t ssize_t int8_t int16_t int32_t int64_t uint8_t uint16_t uint32_t uint64_t uintptr_t intptr_t FILE"

        val PLAIN = Syntax("Plain text", SyntaxMode.PLAIN, literals = "")
        val C = Syntax("C", keywords = C_KW, types = C_TYPES, literals = "NULL true false", lineComments = listOf("//"), blockComment = "/*" to "*/", metaPrefix = '#')
        val CPP = Syntax("C++", keywords = "$C_KW alignas alignof and asm catch class co_await co_return co_yield concept consteval constexpr constinit decltype delete explicit export friend mutable namespace new noexcept not operator or override final private protected public requires static_assert static_cast dynamic_cast reinterpret_cast const_cast template this throw try typeid typename using virtual",
            types = "$C_TYPES wchar_t char8_t char16_t char32_t std string vector map auto", literals = "true false nullptr NULL", lineComments = listOf("//"), blockComment = "/*" to "*/", metaPrefix = '#')
        val JAVA = Syntax("Java", keywords = "abstract assert break case catch class const continue default do else enum exports extends final finally for goto if implements import instanceof interface module native new non-sealed package permits private protected public record requires return sealed static strictfp super switch synchronized this throw throws transient try var void volatile while yield",
            types = "boolean byte char double float int long short String Object Integer Long List Map Set", lineComments = listOf("//"), blockComment = "/*" to "*/", multiline = listOf("\"\"\""), metaPrefix = '@')
        val KOTLIN = Syntax("Kotlin", keywords = "abstract actual annotation as break by catch class companion const constructor continue crossinline data delegate do dynamic else enum expect external field file final finally for fun get if import in infix init inline inner interface internal is lateinit noinline object open operator out override package param private property protected public receiver reified return sealed set setparam super suspend tailrec this throw try typealias typeof val value var vararg when where while",
            types = "Any Boolean Byte Char Double Float Int Long Nothing Short String Unit Array List Map Set MutableList MutableMap", lineComments = listOf("//"), blockComment = "/*" to "*/", multiline = listOf("\"\"\""), metaPrefix = '@')
        val PYTHON = Syntax("Python", keywords = "and as assert async await break case class continue def del elif else except finally for from global if import in is lambda match nonlocal not or pass raise return try while with yield",
            types = "int float str bytes bool list dict set tuple object type self cls", literals = "True False None", lineComments = listOf("#"), multiline = listOf("\"\"\"", "'''"), metaPrefix = '@')
        val SHELL = Syntax("Shell", keywords = "if then else elif fi for while until do done case esac in function select time return local export readonly declare typeset unset shift exit break continue source alias eval exec trap set",
            literals = "true false", lineComments = listOf("#"), variablePrefix = '$', hashNeedsSpace = true, identExtra = "_-")
        val JS = Syntax("JavaScript", keywords = "async await break case catch class const continue debugger default delete do else export extends finally for from function get if import in instanceof let new of return set static super switch this throw try typeof var void while with yield",
            types = "Array Object String Number Boolean Promise Map Set Symbol BigInt Date RegExp Error JSON Math console window document", literals = "true false null undefined NaN Infinity", lineComments = listOf("//"), blockComment = "/*" to "*/", multiline = listOf("`"), metaPrefix = '@')
        val TS = Syntax("TypeScript", keywords = "${JS_KW} abstract as declare enum implements interface keyof namespace private protected public readonly satisfies type is infer",
            types = "any boolean never number object string symbol unknown void bigint Array Object String Number Boolean Promise Map Set Record Partial", literals = "true false null undefined NaN Infinity", lineComments = listOf("//"), blockComment = "/*" to "*/", multiline = listOf("`"), metaPrefix = '@')
        val JSON = Syntax("JSON", lineComments = listOf("//"), blockComment = "/*" to "*/", quotes = "\"", stringKeys = true)
        val YAML = Syntax("YAML", SyntaxMode.YAML, literals = "true false null yes no on off ~", lineComments = listOf("#"), hashNeedsSpace = true)
        val TOML = Syntax("TOML", SyntaxMode.INI, literals = "true false inf nan", lineComments = listOf("#"), multiline = listOf("\"\"\"", "'''"))
        val INI = Syntax("INI", SyntaxMode.INI, literals = "true false yes no on off", lineComments = listOf(";", "#"))
        val XML = Syntax("XML", SyntaxMode.MARKUP)
        val HTML = Syntax("HTML", SyntaxMode.MARKUP)
        val CSS = Syntax("CSS", keywords = "important inherit initial unset auto none", literals = "", blockComment = "/*" to "*/", metaPrefix = '@', identExtra = "_-")
        val MARKDOWN = Syntax("Markdown", SyntaxMode.MARKDOWN, literals = "")
        val GO = Syntax("Go", keywords = "break case chan const continue default defer else fallthrough for func go goto if import interface map package range return select struct switch type var",
            types = "bool byte complex64 complex128 error float32 float64 int int8 int16 int32 int64 rune string uint uint8 uint16 uint32 uint64 uintptr any", literals = "true false nil iota", lineComments = listOf("//"), blockComment = "/*" to "*/", multiline = listOf("`"))
        val RUST = Syntax("Rust", keywords = "as async await break const continue crate dyn else enum extern fn for if impl in let loop match mod move mut pub ref return self Self static struct super trait type unsafe use where while macro_rules",
            types = "bool char f32 f64 i8 i16 i32 i64 i128 isize str u8 u16 u32 u64 u128 usize String Vec Option Result Box Some None Ok Err", literals = "true false", lineComments = listOf("//"), blockComment = "/*" to "*/", quotes = "\"'", metaPrefix = '#', strictCharQuote = true)
        val SQL = Syntax("SQL", keywords = "select from where and or not insert into values update set delete create table view index drop alter add column primary key foreign references join inner left right outer full on as group by order having limit offset union all distinct case when then else end exists in is like between begin commit rollback transaction with returning default unique check constraint if replace trigger",
            types = "int integer bigint smallint real double float numeric decimal text varchar char boolean blob date time timestamp serial", literals = "true false null", lineComments = listOf("--"), blockComment = "/*" to "*/", quotes = "'\"`", caseInsensitive = true)
        val DOCKERFILE = Syntax("Dockerfile", SyntaxMode.DOCKER, keywords = "from as run cmd label maintainer expose env add copy entrypoint volume user workdir arg onbuild stopsignal healthcheck shell",
            literals = "", lineComments = listOf("#"), variablePrefix = '$', caseInsensitive = true)
        val MAKEFILE = Syntax("Makefile", SyntaxMode.MAKE, keywords = "ifeq ifneq ifdef ifndef else endif include -include sinclude define endef export unexport override vpath",
            literals = "", lineComments = listOf("#"), variablePrefix = '$', identExtra = "_-.")

        private const val JS_KW = "async await break case catch class const continue debugger default delete do else export extends finally for from function get if import in instanceof let new of return set static super switch this throw try typeof var void while with yield"

        val all = listOf(PLAIN, C, CPP, JAVA, KOTLIN, PYTHON, SHELL, JS, TS, JSON, YAML, TOML, INI, XML, HTML, CSS, MARKDOWN, GO, RUST, SQL, DOCKERFILE, MAKEFILE)

        private val byExtension: Map<String, Syntax> = buildMap {
            fun put(s: Syntax, vararg ext: String) = ext.forEach { put(it, s) }
            put(C, "c", "h")
            put(CPP, "cc", "cpp", "cxx", "c++", "hh", "hpp", "hxx", "h++", "ino")
            put(JAVA, "java")
            put(KOTLIN, "kt", "kts")
            put(PYTHON, "py", "pyw", "pyi")
            put(SHELL, "sh", "bash", "zsh", "ksh", "mksh", "ash", "dash", "fish", "bashrc", "zshrc", "profile", "envrc")
            put(JS, "js", "mjs", "cjs", "jsx")
            put(TS, "ts", "mts", "cts", "tsx")
            put(JSON, "json", "jsonc", "json5", "geojson", "webmanifest")
            put(YAML, "yaml", "yml")
            put(TOML, "toml")
            put(INI, "ini", "cfg", "conf", "properties", "prop", "desktop", "service", "gitconfig", "editorconfig", "env")
            put(XML, "xml", "xsd", "xsl", "xslt", "svg", "plist", "pom", "xaml", "csproj")
            put(HTML, "html", "htm", "xhtml", "vue")
            put(CSS, "css", "scss", "less")
            put(MARKDOWN, "md", "markdown", "mdown", "mkd")
            put(GO, "go")
            put(RUST, "rs")
            put(SQL, "sql")
            put(MAKEFILE, "mk", "mak")
        }

        /** Picks a syntax from the file name, falling back to a `#!` interpreter line. */
        fun detect(fileName: String, firstLine: String? = null): Syntax {
            val lower = fileName.lowercase()
            when {
                lower == "dockerfile" || lower == "containerfile" || lower.startsWith("dockerfile.") || lower.endsWith(".dockerfile") -> return DOCKERFILE
                lower == "makefile" || lower == "gnumakefile" || lower == "bsdmakefile" -> return MAKEFILE
                lower == "cmakelists.txt" -> return SHELL
                lower in setOf(".bashrc", ".bash_profile", ".bash_logout", ".zshrc", ".zprofile", ".zshenv", ".profile", ".kshrc", ".mkshrc") -> return SHELL
                lower in setOf(".gitconfig", ".editorconfig", ".npmrc", ".gitmodules") -> return INI
                lower == ".env" || lower.startsWith(".env.") -> return INI
            }
            val ext = lower.substringAfterLast('.', "")
            byExtension[ext]?.let { if (lower.contains('.')) return it }
            val shebang = firstLine?.takeIf { it.startsWith("#!") }?.lowercase() ?: return PLAIN
            return when {
                SyntaxPattern.SHELL.regex.containsMatchIn(shebang) -> SHELL
                "python" in shebang -> PYTHON
                "node" in shebang || "deno" in shebang || "bun" in shebang -> JS
                "make" in shebang -> MAKEFILE
                else -> PLAIN
            }
        }
    }
}

private class Lexer(val s: Syntax, val line: CharSequence, startState: Int) {
    private val out = ArrayList<Token>()
    private var state = startState
    private var i = 0
    private val n = line.length

    private fun emit(column: Int, kind: Tok) {
        if (out.isNotEmpty()) {
            val last = out[out.size - 1]
            if (last.kind == kind) return
            if (last.column == column) { out[out.size - 1] = Token(column, kind); return }
        }
        out.add(Token(column, kind))
    }

    private fun at(text: String, pos: Int = i): Boolean {
        if (pos + text.length > n) return false
        for (k in text.indices) if (line[pos + k] != text[k]) return false
        return true
    }

    private fun identStart(c: Char) = c.isLetter() || c == '_'
    private fun identPart(c: Char) = c.isLetterOrDigit() || s.identExtra.indexOf(c) >= 0

    fun run(): LineTokens {
        if (n > Syntax.MAX_LINE) {
            // Enormous lines are shown plain; the multi-line state is carried through unchanged.
            emit(0, if (state == ST_BLOCK) Tok.COMMENT else if (state >= ST_MULTI) Tok.STRING else Tok.PLAIN)
            return LineTokens(out, state)
        }
        when (s.mode) {
            SyntaxMode.PLAIN -> emit(0, Tok.PLAIN)
            SyntaxMode.MARKUP -> markup()
            SyntaxMode.MARKDOWN -> markdown()
            SyntaxMode.INI -> { lineKey('=', ':'); code() }
            SyntaxMode.YAML -> { yamlKey(); code() }
            SyntaxMode.MAKE -> { makeTarget(); code() }
            SyntaxMode.DOCKER -> { dockerInstruction(); code() }
            SyntaxMode.CODE -> code()
        }
        if (out.isEmpty()) emit(0, Tok.PLAIN)
        return LineTokens(out, state)
    }

    // ---- code ----

    private fun code() {
        if (state == ST_BLOCK) { emit(0, Tok.COMMENT); if (!closeBlock()) return }
        if (state >= ST_MULTI) { emit(0, Tok.STRING); if (!closeMulti(s.multiline[state - ST_MULTI])) return }
        if (s.metaPrefix == '#' && i == 0) {
            val first = (0 until n).firstOrNull { !line[it].isWhitespace() }
            if (first != null && line[first] == '#') { emit(first, Tok.META); if (first > 0) out.add(0, Token(0, Tok.PLAIN)); i = n; return }
        }
        while (i < n) {
            val c = line[i]
            if (c.isWhitespace()) { emit(i, Tok.PLAIN); i++; continue }
            // comments
            s.blockComment?.let { (open, _) ->
                if (at(open)) { emit(i, Tok.COMMENT); i += open.length; state = ST_BLOCK; if (!closeBlock()) return; continue }
            }
            if (s.lineComments.any { at(it) } && (!s.hashNeedsSpace || c != '#' || i == 0 || line[i - 1].isWhitespace())) {
                emit(i, Tok.COMMENT); i = n; return
            }
            // multi-line strings
            val mi = s.multiline.indexOfFirst { at(it) }
            if (mi >= 0) {
                val q = s.multiline[mi]
                emit(i, Tok.STRING); i += q.length; state = ST_MULTI + mi
                if (!closeMulti(q)) return
                continue
            }
            if (s.quotes.indexOf(c) >= 0) { string(c); continue }
            if (s.variablePrefix == c && i + 1 < n) { variable(); continue }
            if (s.metaPrefix == c && c != '#' && i + 1 < n && identStart(line[i + 1])) {
                emit(i, Tok.META); i++
                while (i < n && (identPart(line[i]) || line[i] == '.')) i++
                continue
            }
            if (s.metaPrefix == '#' && c == '#' && s.strictCharQuote && i + 1 < n && (line[i + 1] == '[' || line[i + 1] == '!')) {
                // Rust attribute #[...]
                emit(i, Tok.META)
                val close = indexOf(']', i)
                i = if (close < 0) n else close + 1
                continue
            }
            if (c.isDigit() || (c == '.' && i + 1 < n && line[i + 1].isDigit())) { number(); continue }
            if (identStart(c)) { word(); continue }
            emit(i, Tok.PLAIN); i++
        }
    }

    private fun indexOf(ch: Char, from: Int): Int { for (k in from until n) if (line[k] == ch) return k; return -1 }

    private fun closeBlock(): Boolean {
        val close = s.blockComment!!.second
        while (i < n) {
            if (at(close)) { i += close.length; state = ST_NORMAL; return true }
            i++
        }
        return false
    }

    private fun closeMulti(q: String): Boolean {
        while (i < n) {
            if (line[i] == '\\' && q != "'''" ) { i += 2; continue }
            if (at(q)) { i += q.length; state = ST_NORMAL; return true }
            i++
        }
        i = n
        return false
    }

    private fun string(q: Char) {
        if (q == '\'' && s.strictCharQuote) {
            val m = SyntaxPattern.CHAR_LITERAL.regex.matchAt(line, i)
            if (m == null) {
                emit(i, Tok.META); i++
                while (i < n && identPart(line[i])) i++
                return
            }
            emit(i, Tok.STRING); i = m.range.last + 1; return
        }
        val start = i
        emit(i, Tok.STRING)
        i++
        while (i < n) {
            val c = line[i]
            // Backslash escapes everywhere except inside shell single quotes.
            if (c == '\\' && !(q == '\'' && s.variablePrefix == '$' && s.mode == SyntaxMode.CODE)) { i += 2; continue }
            i++
            if (c == q) break
        }
        if (i > n) i = n
        if (s.stringKeys) {
            var k = i
            while (k < n && line[k].isWhitespace()) k++
            if (k < n && line[k] == ':') { out[out.size - 1] = Token(start, Tok.KEY) }
        }
    }

    private fun variable() {
        emit(i, Tok.VARIABLE)
        i++
        val c = line[i]
        when {
            c == '{' || c == '(' -> {
                val close = if (c == '{') '}' else ')'
                var depth = 0
                while (i < n) {
                    if (line[i] == c) depth++ else if (line[i] == close) { depth--; if (depth == 0) { i++; break } }
                    i++
                }
            }
            identPart(c) -> while (i < n && (line[i].isLetterOrDigit() || line[i] == '_')) i++
            else -> i++ // $?, $#, $@, $1 ...
        }
    }

    private fun number() {
        emit(i, Tok.NUMBER)
        val hex = at("0x") || at("0X")
        while (i < n) {
            val c = line[i]
            val exponentSign = (c == '-' || c == '+') && !hex && (line[i - 1] == 'e' || line[i - 1] == 'E')
            if (!(c.isLetterOrDigit() || c == '.' || c == '_' || exponentSign)) break
            i++
        }
    }

    private fun word() {
        val start = i
        while (i < n && identPart(line[i])) i++
        val raw = line.subSequence(start, i).toString()
        val w = if (s.caseInsensitive) raw.lowercase() else raw
        var j = i
        while (j < n && line[j] == ' ') j++
        val kind = when {
            w in s.keywords -> Tok.KEYWORD
            w in s.literals -> Tok.LITERAL
            w in s.types -> Tok.TYPE
            j < n && line[j] == '(' -> Tok.FUNCTION
            s === Syntax.CSS && j < n && line[j] == ':' -> Tok.KEY
            else -> Tok.PLAIN
        }
        emit(start, kind)
    }

    // ---- key/value formats ----

    /** INI/TOML/properties: `[section]` headings and `key = value` keys. */
    private fun lineKey(vararg separators: Char) {
        if (state != ST_NORMAL) return
        var k = 0
        while (k < n && line[k].isWhitespace()) k++
        if (k >= n) return
        if (s.lineComments.any { at(it, k) }) return
        if (line[k] == '[') {
            emit(k, Tok.HEADING)
            val close = indexOf(']', k)
            i = if (close < 0) n else close + 1
            if (k > 0) out.add(0, Token(0, Tok.PLAIN))
            return
        }
        var e = k
        var quote: Char? = null
        while (e < n) {
            val c = line[e]
            if (quote != null) { if (c == quote) quote = null }
            else if (c == '"' || c == '\'') quote = c
            else if (separators.indexOf(c) >= 0) break
            e++
        }
        if (e < n && e > k) {
            if (k > 0) emit(0, Tok.PLAIN)
            emit(k, Tok.KEY)
            emit(e, Tok.PLAIN)
            i = e + 1
        }
    }

    private fun yamlKey() {
        if (state != ST_NORMAL) return
        var k = 0
        while (k < n && line[k] == ' ') k++
        if (at("---", k) || at("...", k)) { emit(k, Tok.KEYWORD); i = k + 3; return }
        while (k + 1 < n && line[k] == '-' && line[k + 1] == ' ') { k += 2; while (k < n && line[k] == ' ') k++ }
        if (k >= n || line[k] == '#') return
        var e = k
        var quote: Char? = null
        while (e < n) {
            val c = line[e]
            if (quote != null) { if (c == quote) quote = null }
            else if ((c == '"' || c == '\'') && e == k) quote = c
            else if (c == ':' && (e + 1 >= n || line[e + 1] == ' ')) break
            else if (c == '#' && e > 0 && line[e - 1] == ' ') return
            e++
        }
        if (e < n && e > k) {
            if (k > 0) emit(0, Tok.PLAIN)
            emit(k, Tok.KEY); emit(e, Tok.PLAIN); i = e + 1
        } else i = k
    }

    private fun makeTarget() {
        if (state != ST_NORMAL || n == 0 || line[0] == '\t' || line[0] == '#') return
        val colon = indexOf(':', 0)
        val eq = indexOf('=', 0)
        if (colon > 0 && (eq < 0 || eq > colon) && !(colon + 1 < n && line[colon + 1] == '=')) {
            emit(0, Tok.FUNCTION); emit(colon, Tok.PLAIN); i = colon + 1
        } else if (eq > 0) {
            var e = eq
            while (e > 0 && line[e - 1] in ":+?!") e--
            emit(0, Tok.KEY); emit(e, Tok.PLAIN); i = eq + 1
        }
    }

    private fun dockerInstruction() {
        if (state != ST_NORMAL) return
        var k = 0
        while (k < n && line[k].isWhitespace()) k++
        var e = k
        while (e < n && line[e].isLetter()) e++
        if (e > k && line.subSequence(k, e).toString().lowercase() in s.keywords) {
            if (k > 0) emit(0, Tok.PLAIN)
            emit(k, Tok.KEYWORD); i = e
        }
    }

    // ---- markup ----

    private fun markup() {
        while (i < n) {
            when (state) {
                ST_MARKUP_COMMENT -> {
                    emit(i, Tok.COMMENT)
                    while (i < n && !at("-->")) i++
                    if (i < n) { i += 3; state = ST_NORMAL }
                }
                ST_CDATA -> {
                    emit(i, Tok.STRING)
                    while (i < n && !at("]]>")) i++
                    if (i < n) { i += 3; state = ST_NORMAL }
                }
                ST_TAG -> insideTag()
                ST_ATTR_DQ, ST_ATTR_SQ -> {
                    val q = if (state == ST_ATTR_DQ) '"' else '\''
                    emit(i, Tok.STRING)
                    while (i < n && line[i] != q) i++
                    if (i < n) { i++; state = ST_TAG }
                }
                else -> {
                    val c = line[i]
                    when {
                        at("<!--") -> { state = ST_MARKUP_COMMENT; emit(i, Tok.COMMENT); i += 4 }
                        at("<![CDATA[") -> { state = ST_CDATA; emit(i, Tok.STRING); i += 9 }
                        at("<?") || at("<!") -> {
                            emit(i, Tok.META)
                            val close = indexOf('>', i)
                            if (close < 0) i = n else i = close + 1
                        }
                        c == '<' && i + 1 < n && (line[i + 1].isLetter() || line[i + 1] == '/') -> {
                            emit(i, Tok.TAG); i++
                            if (line[i] == '/') i++
                            while (i < n && (identPart(line[i]) || line[i] == ':' || line[i] == '-' || line[i] == '.')) i++
                            state = ST_TAG
                        }
                        c == '&' -> {
                            val semi = indexOf(';', i)
                            if (semi in (i + 2)..(i + 12)) { emit(i, Tok.LITERAL); i = semi + 1 } else { emit(i, Tok.PLAIN); i++ }
                        }
                        else -> { emit(i, Tok.PLAIN); i++ }
                    }
                }
            }
        }
    }

    private fun insideTag() {
        while (i < n) {
            val c = line[i]
            when {
                c == '>' -> { emit(i, Tok.TAG); i++; state = ST_NORMAL; return }
                c == '/' && i + 1 < n && line[i + 1] == '>' -> { emit(i, Tok.TAG); i += 2; state = ST_NORMAL; return }
                c == '"' -> { emit(i, Tok.STRING); i++; state = ST_ATTR_DQ; return }
                c == '\'' -> { emit(i, Tok.STRING); i++; state = ST_ATTR_SQ; return }
                // A slash can also be in a value without quotes, or at the end of a line.
                c.isWhitespace() || c == '=' || c == '/' -> { emit(i, Tok.PLAIN); i++ }
                else -> { emit(i, Tok.ATTR); while (i < n && !line[i].isWhitespace() && line[i] !in "=>/\"'") i++ }
            }
        }
    }

    // ---- markdown ----

    private fun markdown() {
        var k = 0
        while (k < n && k < 4 && line[k] == ' ') k++
        if (at("```", k) || at("~~~", k)) {
            emit(0, Tok.META)
            state = if (state == ST_FENCE) ST_NORMAL else ST_FENCE
            i = n; return
        }
        if (state == ST_FENCE) { emit(0, Tok.STRING); i = n; return }
        if (k < n && line[k] == '#') { emit(0, Tok.HEADING); i = n; return }
        if (k < n && line[k] == '>') { emit(0, Tok.COMMENT); i = n; return }
        if (k + 1 < n && (line[k] in "-*+") && line[k + 1] == ' ') { emit(k, Tok.KEYWORD); i = k + 1 }
        while (i < n) {
            val c = line[i]
            when {
                c == '`' -> {
                    emit(i, Tok.STRING)
                    val close = indexOf('`', i + 1)
                    i = if (close < 0) n else close + 1
                }
                c == '[' -> {
                    val close = indexOf(']', i)
                    if (close > 0 && close + 1 < n && line[close + 1] == '(') {
                        emit(i, Tok.ATTR)
                        val paren = indexOf(')', close)
                        i = if (paren < 0) n else paren + 1
                    } else { emit(i, Tok.PLAIN); i++ }
                }
                c == '*' || c == '_' -> {
                    emit(i, Tok.KEYWORD); i++
                    while (i < n && (line[i] == '*' || line[i] == '_')) i++
                }
                else -> { emit(i, Tok.PLAIN); i++ }
            }
        }
    }

    companion object {
        const val ST_NORMAL = 0
        const val ST_BLOCK = 1
        const val ST_TAG = 2
        const val ST_ATTR_DQ = 3
        const val ST_ATTR_SQ = 4
        const val ST_MARKUP_COMMENT = 5
        const val ST_CDATA = 6
        const val ST_FENCE = 7
        /** ST_MULTI + index into [Syntax.multiline]. */
        const val ST_MULTI = 16
    }
}
