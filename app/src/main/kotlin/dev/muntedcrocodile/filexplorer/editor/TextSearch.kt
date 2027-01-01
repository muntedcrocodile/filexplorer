// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import com.google.re2j.Matcher
import com.google.re2j.Pattern
import dev.muntedcrocodile.filexplorer.search.Checked
import dev.muntedcrocodile.filexplorer.search.ContentMatch
import dev.muntedcrocodile.filexplorer.search.Guard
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
 * RE2 syntax has no backreferences or lookaround. [Patterns.compile] adapts it and limits its size, as in file search.
 */
object TextSearch {
    const val MAX_MATCHES = 100_000
    const val DEFAULT_TIMEOUT_MS = 3_000L

    private const val MAX_TEMPLATE = 64 * 1024
    private val limit = EditBudget().maxChars

    /** Adds [text] from [start] to [end], unless that is more than [max] chars in all. */
    private fun StringBuilder.add(text: CharSequence, max: Int, start: Int = 0, end: Int = text.length) {
        if (end - start > max - length) throw SearchPatternException("Replacement exceeds the editor memory limit")
        append(text, start, end)
    }

    fun compile(q: SearchQuery): Pattern {
        if (q.text.isEmpty()) throw SearchPatternException("Enter something to find")
        if (q.regex) return Patterns.compile(q.text, q.matchCase, multiline = true, wholeWord = q.wholeWord)
        if (q.text.length > ContentMatch.MAX_LITERAL) throw SearchPatternException("Text to find is limited to ${ContentMatch.MAX_LITERAL} characters")
        if (!q.matchCase) Patterns.checkPlainFolding(q.text)
        var body = Pattern.quote(q.text)
        if (q.wholeWord) body = "\\b(?:$body)\\b"
        return Pattern.compile(body, if (q.matchCase) 0 else Pattern.CASE_INSENSITIVE)
    }

    private fun guard(timeoutMs: Long, checkActive: () -> Unit = {}) = Guard(timeoutMs * 1_000_000, checkActive)

    /** Runs [use] for each match, the next of which starts after an empty one. */
    private inline fun Matcher.eachIn(text: CharSequence, use: () -> Unit) {
        var from = 0
        while (from <= text.length && find(from)) {
            use()
            from = if (end() == start()) end() + 1 else end()
        }
    }

    fun findAll(text: CharSequence, q: SearchQuery, timeoutMs: Long = DEFAULT_TIMEOUT_MS): SearchResult {
        val guard = guard(timeoutMs)
        val m = compile(q).matcher(Checked(text, guard))
        var ranges = LongArray(256)
        var count = 0
        guard.timed {
            m.eachIn(text) {
                if (count == MAX_MATCHES) return SearchResult(ranges, count, truncated = true)
                if (count == ranges.size) ranges = ranges.copyOf(ranges.size * 2)
                ranges[count++] = (m.start().toLong() shl 32) or m.end().toLong()
            }
        }
        return SearchResult(ranges, count, truncated = false)
    }

    /** Replacement text for the match [start, end), or null if the pattern no longer matches there. */
    fun replacementAt(text: CharSequence, q: SearchQuery, start: Int, end: Int, replacement: String,
                      checkActive: () -> Unit = {}): String? {
        val guard = guard(DEFAULT_TIMEOUT_MS, checkActive)
        val m = compile(q).matcher(Checked(text, guard))
        return guard.timed {
            if (!m.find(start) || m.start() != start || m.end() != end) return null
            StringBuilder().apply { addReplacement(m, q, replacement, limit - (text.length - (end - start)), guard) }.toString()
        }
    }

    class Replaced(val text: String, val count: Int)

    fun replaceAll(text: CharSequence, q: SearchQuery, replacement: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS,
                   maxChars: Int = limit, checkActive: () -> Unit = {}): Replaced {
        val guard = guard(timeoutMs, checkActive)
        val m = compile(q).matcher(Checked(text, guard))
        val sb = StringBuilder(minOf(text.length, maxChars))
        var last = 0
        var count = 0
        guard.timed {
            m.eachIn(text) {
                sb.add(text, maxChars, last, m.start())
                sb.addReplacement(m, q, replacement, maxChars, guard)
                last = m.end()
                count++
            }
        }
        sb.add(text, maxChars, last)
        return Replaced(sb.toString(), count)
    }

    /**
     * Adds what replaces the match of [m]. For a regex, [template] can hold `$0`–`$9…` and `${name}` for
     * groups, `\n` `\t` `\r` for control characters, and `\x` for x literally (so `\$` and `\\`).
     */
    private fun StringBuilder.addReplacement(m: Matcher, q: SearchQuery, template: String, max: Int, guard: Guard) {
        if (!q.regex) return add(template, max)
        if (template.length > MAX_TEMPLATE) throw SearchPatternException("Replacement template is too long")
        fun checkGroup(index: Int) {
            if (index > m.groupCount()) throw SearchPatternException("The pattern has no group $index")
        }
        var i = 0
        while (i < template.length) {
            guard.tick()
            val c = template[i++]
            val next = template.getOrNull(i)
            if (c == '\\' && next != null) {
                add(when (next) { 'n' -> "\n"; 't' -> "\t"; 'r' -> "\r"; else -> next.toString() }, max)
                i++
            } else if (c == '$' && next == '{') {
                val close = template.indexOf('}', i)
                if (close < 0) throw SearchPatternException("Unclosed \${ in replacement")
                val name = template.substring(i + 1, close)
                val index = name.toIntOrNull()?.also(::checkGroup)
                val group = if (index != null) m.group(index) else try { m.group(name) } catch (_: IllegalArgumentException) {
                    throw SearchPatternException("The pattern has no group named $name")
                }
                add(group.orEmpty(), max)
                i = close + 1
            } else if (c == '$' && next?.isDigit() == true) {
                // Longest group number that exists, like java.util.regex.
                var index = 0
                do {
                    guard.tick()
                    index = index * 10 + (template[i++] - '0')
                    checkGroup(index)
                } while (i < template.length && template[i].isDigit() && index * 10 + (template[i] - '0') <= m.groupCount())
                add(m.group(index).orEmpty(), max)
            } else add(c.toString(), max)
        }
    }
}
