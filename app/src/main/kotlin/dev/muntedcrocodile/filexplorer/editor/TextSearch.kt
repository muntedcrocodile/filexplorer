// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import com.google.re2j.Matcher
import com.google.re2j.Pattern
import com.google.re2j.PatternSyntaxException
import dev.muntedcrocodile.filexplorer.search.Patterns

data class SearchQuery(
    val text: String,
    val regex: Boolean = false,
    val matchCase: Boolean = false,
    val wholeWord: Boolean = false,
)

/** Matches as packed (start, end) character ranges; [truncated] when the match cap was reached. */
class SearchResult(private val ranges: LongArray, val count: Int, val truncated: Boolean) {
    fun start(i: Int) = (ranges[i] ushr 32).toInt()
    fun end(i: Int) = ranges[i].toInt()

    /** Index of the first match starting at or after [offset], wrapping to 0. */
    fun indexAtOrAfter(offset: Int): Int {
        if (count == 0) return -1
        var lo = 0
        var hi = count
        while (lo < hi) { val mid = (lo + hi) ushr 1; if (start(mid) < offset) lo = mid + 1 else hi = mid }
        return if (lo >= count) 0 else lo
    }

    companion object { val EMPTY = SearchResult(LongArray(0), 0, false) }
}

class SearchTimeoutException : RuntimeException("The search took too long and was stopped")

/** The query could not be understood; [message] is user-facing. */
class SearchPatternException(message: String) : IllegalArgumentException(message)

/**
 * Literal and regular-expression find/replace. Uses RE2/J, which matches in linear time
 * (no catastrophic backtracking); a deadline additionally bounds work on huge texts.
 * RE2 syntax has no backreferences or lookaround. [Patterns.translate] adapts it, as in file search.
 */
object TextSearch {
    const val MAX_MATCHES = 100_000
    const val DEFAULT_TIMEOUT_MS = 3_000L

    private const val MAX_TEMPLATE = 64 * 1024
    private val limit = EditBudget().maxChars

    private fun checkRoom(length: Int, adding: Int, max: Int) {
        if (adding > max - length) throw SearchPatternException("Replacement exceeds the editor memory limit")
    }

    fun compile(q: SearchQuery): Pattern {
        if (q.text.isEmpty()) throw SearchPatternException("Enter something to find")
        if (q.regex) Patterns.checkCase(q.text, q.matchCase) else if (!q.matchCase) Patterns.checkPlainFolding(q.text)
        var body = if (q.regex) Patterns.translate(q.text) else Pattern.quote(q.text)
        if (q.wholeWord) body = "\\b(?:$body)\\b"
        val flags = Pattern.MULTILINE or (if (q.matchCase) 0 else Pattern.CASE_INSENSITIVE)
        return try { Pattern.compile(body, flags) } catch (e: PatternSyntaxException) {
            throw SearchPatternException("Invalid pattern: ${e.description}" +
                if (q.text.contains("(?=") || q.text.contains("(?!") || q.text.contains("(?<") || Regex("""\\[1-9]""").containsMatchIn(q.text))
                    " (lookaround and backreferences aren't supported)" else "")
        }
    }

    fun findAll(text: CharSequence, q: SearchQuery, timeoutMs: Long = DEFAULT_TIMEOUT_MS): SearchResult {
        val pattern = compile(q)
        val m = pattern.matcher(Deadline(text, timeoutMs))
        var ranges = LongArray(256)
        var count = 0
        var truncated = false
        var from = 0
        while (from <= text.length && m.find(from)) {
            if (count == MAX_MATCHES) { truncated = true; break }
            if (count == ranges.size) ranges = ranges.copyOf(ranges.size * 2)
            ranges[count++] = (m.start().toLong() shl 32) or m.end().toLong()
            from = if (m.end() == m.start()) m.end() + 1 else m.end()
        }
        return SearchResult(ranges, count, truncated)
    }

    /** Replacement text for the match [start, end), or null if the pattern no longer matches there. */
    fun replacementAt(text: CharSequence, q: SearchQuery, start: Int, end: Int, replacement: String,
                      checkActive: () -> Unit = {}): String? {
        val deadline = Deadline(text, DEFAULT_TIMEOUT_MS, checkActive)
        val m = compile(q).matcher(deadline)
        if (!m.find(start) || m.start() != start || m.end() != end) return null
        val room = limit - (text.length - (end - start))
        return if (q.regex) expand(m, replacement, room, deadline) else replacement.also { checkRoom(0, it.length, room) }
    }

    class Replaced(val text: String, val count: Int)

    fun replaceAll(text: CharSequence, q: SearchQuery, replacement: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS,
                   maxChars: Int = limit, checkActive: () -> Unit = {}): Replaced {
        val deadline = Deadline(text, timeoutMs, checkActive)
        val m = compile(q).matcher(deadline)
        val sb = StringBuilder(minOf(text.length, maxChars))
        var last = 0
        var count = 0
        var from = 0
        while (from <= text.length && m.find(from)) {
            checkRoom(sb.length, m.start() - last, maxChars)
            sb.append(text, last, m.start())
            val value = if (q.regex) expand(m, replacement, maxChars - sb.length, deadline) else replacement
            checkRoom(sb.length, value.length, maxChars)
            sb.append(value)
            last = m.end()
            count++
            if (m.end() == m.start()) {
                if (m.end() < text.length) {
                    checkRoom(sb.length, 1, maxChars)
                    sb.append(text[m.end()])
                }
                last = m.end() + 1
                from = m.end() + 1
            } else from = m.end()
        }
        if (last < text.length) {
            checkRoom(sb.length, text.length - last, maxChars)
            sb.append(text, last, text.length)
        }
        return Replaced(sb.toString(), count)
    }

    /**
     * Expands a regex replacement template: `$0`–`$9…` and `${name}` insert groups,
     * `\n` `\t` `\r` insert control characters, and `\x` inserts x literally (so `\$` and `\\`).
     */
    fun expand(m: Matcher, template: String, maxChars: Int = limit): String =
        expand(m, template, maxChars, Deadline("", DEFAULT_TIMEOUT_MS))

    private fun expand(m: Matcher, template: String, maxChars: Int, deadline: Deadline): String {
        if (template.length > MAX_TEMPLATE) throw SearchPatternException("Replacement template is too long")
        deadline.check()
        val sb = StringBuilder()
        var i = 0
        while (i < template.length) {
            deadline.tick()
            val c = template[i]
            if (c != '$') checkRoom(sb.length, 1, maxChars)
            when {
                c == '\\' && i + 1 < template.length -> {
                    when (val e = template[i + 1]) { 'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r'); else -> sb.append(e) }
                    i += 2
                }
                c == '$' && i + 1 < template.length && template[i + 1] == '{' -> {
                    val close = template.indexOf('}', i + 2)
                    if (close < 0) throw SearchPatternException("Unclosed \${ in replacement")
                    val name = template.substring(i + 2, close)
                    val g = name.toIntOrNull()?.let { idx ->
                        if (idx > m.groupCount()) throw SearchPatternException("The pattern has no group $idx")
                        m.group(idx)
                    } ?: try { m.group(name) } catch (e: IllegalArgumentException) { throw SearchPatternException("The pattern has no group named $name") }
                    checkRoom(sb.length, g?.length ?: 0, maxChars)
                    sb.append(g ?: "")
                    i = close + 1
                }
                c == '$' && i + 1 < template.length && template[i + 1].isDigit() -> {
                    // Longest group number that exists, like java.util.regex.
                    var j = i + 2
                    var idx = template[i + 1] - '0'
                    if (idx > m.groupCount()) throw SearchPatternException("The pattern has no group $idx")
                    while (j < template.length && template[j].isDigit()) {
                        deadline.tick()
                        val next = idx * 10 + (template[j] - '0')
                        if (next > m.groupCount()) break
                        idx = next; j++
                    }
                    val group = m.group(idx) ?: ""
                    checkRoom(sb.length, group.length, maxChars)
                    sb.append(group)
                    i = j
                }
                else -> { checkRoom(sb.length, 1, maxChars); sb.append(c); i++ }
            }
        }
        return sb.toString()
    }

    /** Throws [SearchTimeoutException] from inside the matcher once the deadline passes. */
    private class Deadline(private val inner: CharSequence, timeoutMs: Long, private val checkActive: () -> Unit = {}) : CharSequence {
        private val deadline = System.nanoTime() + timeoutMs * 1_000_000
        private var calls = 0
        fun check() {
            checkActive()
            if (System.nanoTime() >= deadline || Thread.currentThread().isInterrupted) throw SearchTimeoutException()
        }
        fun tick() { if (++calls and 0xFFF == 0) check() }
        override val length get() = inner.length
        override fun get(index: Int): Char {
            tick()
            return inner[index]
        }
        override fun subSequence(startIndex: Int, endIndex: Int) = inner.subSequence(startIndex, endIndex)
        override fun toString() = inner.toString()
    }
}
