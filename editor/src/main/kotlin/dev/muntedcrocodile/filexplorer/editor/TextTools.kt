package dev.muntedcrocodile.filexplorer.editor

import com.google.re2j.Pattern
import com.google.re2j.PatternSyntaxException
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*

data class TextRange(val start: Int, val end: Int) { init { require(start >= 0 && end >= start) } }
sealed interface FindQuery {
    data class Literal(val text: String) : FindQuery { override fun toString() = "Literal(length=${text.length})" }
    /** Window-local RE2 syntax; see README. Replacement is always literal, not a template. */
    data class BoundedRegex(val pattern: String, val scope: RegexScope) : FindQuery { override fun toString() = "BoundedRegex(length=${pattern.length}, scope=$scope)" }
}
enum class RegexScope { EXPLICIT_FIXED_WINDOWS }
enum class FindScope { DOCUMENT_LITERAL, FIXED_WINDOWS }
data class FindResult(val revision: Long, val ranges: List<TextRange>, val completeForScope: Boolean, val scope: FindScope) {
    /** Regex window results NEVER claim exhaustive document regex matches/no-matches. */
    val documentExhaustive: Boolean get() = completeForScope && scope == FindScope.DOCUMENT_LITERAL
    val windowChars: Int? get() = if (scope == FindScope.FIXED_WINDOWS) 8192 else null
}
internal object FindEngine {
    suspend fun find(text: String, revision: Long, query: FindQuery, maxMatches: Int): FindResult {
        require(maxMatches in 1..100_000)
        val matches = ArrayList<TextRange>()
        fun add(start: Int, end: Int): Boolean {
            if (matches.size == maxMatches) return false
            matches += TextRange(start, end); return true
        }
        when (query) {
            is FindQuery.Literal -> {
                require(query.text.isNotEmpty() && query.text.length <= 8192)
                // KMP: linear work and cancellation checkpoints, including enormous single lines.
                val needle = query.text; val prefix = IntArray(needle.length)
                for (i in 1 until needle.length) { var j = prefix[i - 1]; while (j > 0 && needle[i] != needle[j]) j = prefix[j - 1]; if (needle[i] == needle[j]) j++; prefix[i] = j }
                var j = 0
                for (i in text.indices) {
                    if (i % 4096 == 0) { currentCoroutineContext().ensureActive(); yield() }
                    while (j > 0 && text[i] != needle[j]) j = prefix[j - 1]
                    if (text[i] == needle[j]) j++
                    if (j == needle.length) { if (!add(i + 1 - j, i + 1)) return FindResult(revision, matches, false, FindScope.DOCUMENT_LITERAL); j = 0 }
                }
            }
            is FindQuery.BoundedRegex -> {
                // Bounded parse/program size + bounded input per native RE2/J call; no runaway Java regex thread.
                require(query.pattern.isNotEmpty() && query.pattern.length <= 256)
                if (query.pattern.any { it == '{' || it == '}' } || "(?" in query.pattern || "\\p" in query.pattern || "\\P" in query.pattern)
                    fail(FailureCode.UNSUPPORTED, "Regex counted repeats, inline extensions and Unicode classes are outside the bounded subset")
                val pattern = try { Pattern.compile(query.pattern) } catch (e: PatternSyntaxException) { fail(FailureCode.INVALID_INPUT, "Unsupported or invalid bounded regex") }
                if (pattern.programSize() > 1024) fail(FailureCode.UNSUPPORTED, "Regex program exceeds budget")
                var offset = 0
                do {
                    currentCoroutineContext().ensureActive(); yield()
                    var end = minOf(text.length, offset + 8192)
                    if (end < text.length && end > offset && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
                    val matcher = pattern.matcher(text.substring(offset, end))
                    while (matcher.find()) {
                        currentCoroutineContext().ensureActive()
                        if (!add(offset + matcher.start(), offset + matcher.end())) return FindResult(revision, matches, false, FindScope.FIXED_WINDOWS)
                    }
                    offset = end
                } while (offset < text.length)
            }
        }
        return FindResult(revision, matches, true, if (query is FindQuery.BoundedRegex) FindScope.FIXED_WINDOWS else FindScope.DOCUMENT_LITERAL)
    }
}

/** Sparse lazy anchors; edits invalidate only anchors at/after the touched boundary. CRLF is one break. */
internal class LineIndex {
    private val anchors = java.util.TreeMap<Long, Int>().apply { put(1, 0) }
    fun invalidate(offset: Int) { anchors.entries.removeAll { it.key != 1L && it.value >= maxOf(0, offset - 1) } }
    suspend fun offset(text: String, oneBasedLine: Long): Int {
        require(oneBasedLine >= 1)
        val anchor = anchors.floorEntry(oneBasedLine)!!; var line = anchor.key; var i = anchor.value
        var work = 0
        while (line < oneBasedLine && i < text.length) {
            if (work++ % 2048 == 0) { currentCoroutineContext().ensureActive(); yield() }
            val previousLine = line
            when (text[i++]) {
                '\r' -> { if (i < text.length && text[i] == '\n') i++; line++ }
                '\n' -> line++
            }
            if (line != previousLine && line % 256L == 1L) anchors[line] = i
        }
        if (line != oneBasedLine) fail(FailureCode.INVALID_INPUT, "Line is beyond end of document")
        return i
    }
}
enum class SpanKind { STRING, COMMENT, NUMBER, KEYWORD }
data class SyntaxSpan(val range: TextRange, val kind: SpanKind)
data class SyntaxState(val quote: Char? = null, val escaped: Boolean = false, val comment: Boolean = false,
    val inWord: Boolean = false, val wordKind: SpanKind? = null)
data class SyntaxCursor(val revision: Long, val offset: Int = 0, val state: SyntaxState = SyntaxState())
data class SyntaxChunk(val spans: List<SyntaxSpan>, val next: SyntaxCursor, val complete: Boolean)
/** Incremental bounded lexical spans for quoted config/code strings, #/ // comments, numbers and keywords.
 * Not a language parser. Cursor state carries across chunks; edits invalidate old revisions. */
internal object SyntaxScanner {
    suspend fun scan(text: String, revision: Long, cursor: SyntaxCursor, chars: Int): SyntaxChunk {
        require(chars in 1..8192 && cursor.offset in 0..text.length)
        if (cursor.revision != revision) fail(FailureCode.CHANGED, "Syntax cursor belongs to an earlier document revision")
        val end = minOf(text.length, cursor.offset + chars); val spans = ArrayList<SyntaxSpan>()
        var quote = cursor.state.quote; var escaped = cursor.state.escaped; var comment = cursor.state.comment; var i = cursor.offset
        var inWord = cursor.state.inWord; var wordKind = cursor.state.wordKind
        fun word(c: Char) = c.isLetterOrDigit() || c == '_'
        while (i < end) {
            if (i % 256 == 0) { currentCoroutineContext().ensureActive(); yield() }
            val start = i; val c = text[i]
            if (inWord) {
                while (i < end && word(text[i])) i++
                if (i > start && wordKind != null) spans += SyntaxSpan(TextRange(start, i), wordKind!!)
                if (i < end || i == text.length) { inWord = false; wordKind = null }
            } else if (comment) {
                while (i < end && text[i] !in "\r\n") i++
                if (i < end) comment = false
                if (i > start) spans += SyntaxSpan(TextRange(start, i), SpanKind.COMMENT) else i++
            } else if (quote != null || c == '\'' || c == '"') {
                if (quote == null) { quote = c; i++ }
                while (i < end) { val next = text[i++]; if (escaped) escaped = false else if (next == '\\') escaped = true else if (next == quote) { quote = null; break } }
                spans += SyntaxSpan(TextRange(start, i), SpanKind.STRING)
            } else if (c == '#' || (c == '/' && i + 1 < text.length && text[i + 1] == '/')) comment = true
            else if (c.isDigit()) { while (i < end && (text[i].isDigit() || text[i] == '.')) i++; spans += SyntaxSpan(TextRange(start, i), SpanKind.NUMBER) }
            else if (c.isLetter() || c == '_') {
                var lookahead = start
                while (lookahead < text.length && lookahead - start <= 16 && word(text[lookahead])) lookahead++
                wordKind = if (lookahead - start <= 16 && text.substring(start, lookahead) in setOf("true", "false", "null", "def", "class", "fun", "if", "else", "return")) SpanKind.KEYWORD else null
                while (i < end && word(text[i])) i++
                if (wordKind != null) spans += SyntaxSpan(TextRange(start, i), wordKind!!)
                inWord = i < text.length && word(text[i])
                if (!inWord) wordKind = null
            } else i++
        }
        return SyntaxChunk(spans, SyntaxCursor(revision, end, SyntaxState(quote, escaped, comment, inWord, wordKind)), end == text.length)
    }
}
