// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.search

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.CancellationException
import java.util.regex.Pattern
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

enum class MatchMode(val label: String) { LITERAL("Contains"), GLOB("Glob (*, ?)"), REGEX("Regex") }
enum class TypeFilter(val label: String) { ANY("Any"), FILES("Files"), DIRECTORIES("Folders"), LINKS("Links") }

data class SearchQuery(
    val root: Location,
    val pattern: String,
    val mode: MatchMode = MatchMode.LITERAL,
    val caseSensitive: Boolean = false,
    val type: TypeFilter = TypeFilter.ANY,
    val minSize: Long? = null,
    val maxSize: Long? = null,
    val modifiedAfter: Long? = null,
    val modifiedBefore: Long? = null,
    val includeHidden: Boolean = true,
    val maxDepth: Int = 64,
    /** Optional text that must occur in file contents (literal, or regex when [contentRegex]). */
    val content: String? = null,
    val contentRegex: Boolean = false,
    /** Content search reads at most this many bytes per file. */
    val contentByteLimit: Long = 8L * 1024 * 1024,
)

sealed interface SearchEvent {
    data class Match(val entry: Entry, val relative: String, val parent: Location, val line: String? = null) : SearchEvent
    data class Progress(val visited: Int, val current: String) : SearchEvent
    data class Problem(val location: Location, val message: String) : SearchEvent
    data class Finished(val visited: Int, val matches: Int, val bytesRead: Long) : SearchEvent
}

object Search {
    /** Compiles the name matcher; throws IllegalArgumentException for an invalid pattern. */
    fun nameMatcher(q: SearchQuery): (String) -> Boolean {
        val match = nameMatch(q)
        return { name -> match.matches(name, Guard()) }
    }

    /** Matches one name. Glob and regex matching run under [guard], so Stop and the time budget
     * end it ([Guard.Timeout] when the budget runs out). */
    internal fun interface NameMatch { fun matches(name: String, guard: Guard): Boolean }

    /** Like [nameMatcher], with content search's repeat cap, Stop checks and time budget. */
    internal fun nameMatch(q: SearchQuery): NameMatch {
        if (q.pattern.isEmpty()) return NameMatch { _, _ -> true }
        val flags = if (q.caseSensitive) 0 else Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
        return when (q.mode) {
            MatchMode.LITERAL -> NameMatch { name, _ -> name.contains(q.pattern, ignoreCase = !q.caseSensitive) }
            MatchMode.GLOB -> guardedName(globToRegex(q.pattern), flags, whole = true)
            MatchMode.REGEX -> guardedName(q.pattern, flags, whole = false)
        }
    }

    private fun guardedName(regex: String, flags: Int, whole: Boolean): NameMatch {
        ContentMatch.checkRepeats(regex)
        val pattern = Pattern.compile(regex, flags)
        return NameMatch { name, guard ->
            guard.timed {
                val m = pattern.matcher(ContentMatch.Checked(name, guard))
                if (whole) m.matches() else m.find()
            }
        }
    }

    fun globToRegex(glob: String): String {
        val sb = StringBuilder("^")
        var i = 0
        while (i < glob.length) {
            when (val c = glob[i]) {
                '*' -> sb.append(".*")
                '?' -> sb.append('.')
                '[' -> {
                    val end = glob.indexOf(']', i + 1)
                    if (end > i + 1) {
                        var cls = glob.substring(i + 1, end)
                        if (cls.startsWith("!")) cls = "^" + cls.substring(1)
                        sb.append('[').append(cls.replace("\\", "\\\\")).append(']')
                        i = end
                    } else sb.append("\\[")
                }
                else -> sb.append(Regex.escape(c.toString()))
            }
            i++
        }
        return sb.append('$').toString()
    }

    /** Streams results; cancel by cancelling the collecting coroutine. Symlinks and archives are not followed. */
    fun run(
        q: SearchQuery, regexBudgetNanos: Long = REGEX_BUDGET_NANOS, nameBudgetNanos: Long = NAME_BUDGET_NANOS,
    ): Flow<SearchEvent> = flow {
        val match = nameMatch(q)
        val contentMatcher: ContentMatch? = q.content?.takeIf { it.isNotEmpty() }?.let { ContentMatch.of(it, q.contentRegex, q.caseSensitive) }
        val coroutine = currentCoroutineContext()
        val fs = FileSystems.of(q.root)
        var visited = 0
        var matches = 0
        var bytesRead = 0L
        val queue = ArrayDeque<Triple<Location, String, Int>>()
        queue.add(Triple(q.root, "", 0))
        while (queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val (dir, rel, depth) = queue.removeFirst()
            val entries = try { fs.list(dir).entries } catch (e: FsException) {
                emit(SearchEvent.Problem(dir, e.userMessage)); continue
            }
            for (e in entries.sortedBy { it.name }) {
                currentCoroutineContext().ensureActive()
                visited++
                if (visited % 200 == 0) emit(SearchEvent.Progress(visited, dir.display))
                if (!q.includeHidden && e.isHidden) continue
                val childRel = if (rel.isEmpty()) e.name else "$rel/${e.name}"
                if (e.type == EntryType.DIRECTORY && depth + 1 < q.maxDepth) queue.add(Triple(e.location, childRel, depth + 1))
                val named = try { match.matches(e.name, Guard({ coroutine.isActive }, nameBudgetNanos)) } catch (_: Guard.Timeout) {
                    // Skipped, never "no match": the summary counts it.
                    emit(SearchEvent.Problem(e.location, TIMED_OUT)); continue
                }
                if (!named || !passesFilters(e, q)) continue
                if (contentMatcher != null) {
                    if (e.type != EntryType.FILE) continue
                    val result = try {
                        grep(fs.openInput(e.location), contentMatcher, q.contentByteLimit, Guard({ coroutine.isActive }, regexBudgetNanos))
                    } catch (x: FsException) {
                        emit(SearchEvent.Problem(e.location, x.userMessage)); continue
                    }
                    bytesRead += result.read
                    // Skipped, never "no match": the summary counts it.
                    if (result.timedOut) emit(SearchEvent.Problem(e.location, TIMED_OUT))
                    val hit = result.hit ?: continue
                    matches++
                    emit(SearchEvent.Match(e, childRel, dir, hit))
                } else {
                    matches++
                    emit(SearchEvent.Match(e, childRel, dir))
                }
            }
        }
        emit(SearchEvent.Finished(visited, matches, bytesRead))
    }

    private fun passesFilters(e: Entry, q: SearchQuery): Boolean {
        when (q.type) {
            TypeFilter.FILES -> if (e.type != EntryType.FILE) return false
            TypeFilter.DIRECTORIES -> if (e.type != EntryType.DIRECTORY) return false
            TypeFilter.LINKS -> if (e.type != EntryType.SYMLINK) return false
            TypeFilter.ANY -> {}
        }
        if (q.minSize != null && (e.size == null || e.size < q.minSize)) return false
        if (q.maxSize != null && (e.size == null || e.size > q.maxSize)) return false
        if (q.modifiedAfter != null && (e.modified == null || e.modified < q.modifiedAfter)) return false
        if (q.modifiedBefore != null && (e.modified == null || e.modified > q.modifiedBefore)) return false
        return true
    }

    /** Longest line or window held in memory while matching content. */
    internal const val LINE_CAP = 16_384

    /** Bytes inspected for NUL to classify a file as binary, independent of read sizes (as git does). */
    internal const val BINARY_PREFIX = 8_192

    /** [SearchEvent.Problem] message for a file skipped because its regex ran out of time. */
    const val TIMED_OUT = "search timed out"

    /** Regex time per file before it is skipped as timed out. */
    internal const val REGEX_BUDGET_NANOS = 2_000_000_000L

    /** Name pattern time per entry before it is skipped as timed out. */
    internal const val NAME_BUDGET_NANOS = 200_000_000L

    internal data class Grep(val hit: String?, val read: Long, val timedOut: Boolean = false)

    /** Per-file stop and time limits, checked inside regex matching. */
    internal class Guard(val isActive: () -> Boolean = { true }, val budgetNanos: Long = REGEX_BUDGET_NANOS) {
        private var spent = 0L
        private var deadline = Long.MAX_VALUE

        fun <T> timed(block: () -> T): T {
            val start = System.nanoTime()
            val remaining = budgetNanos - spent
            deadline = if (remaining > Long.MAX_VALUE - start) Long.MAX_VALUE else start + remaining
            try { return block() } finally { spent += System.nanoTime() - start; deadline = Long.MAX_VALUE }
        }

        fun check() {
            if (!isActive()) throw CancellationException("Search stopped")
            if (System.nanoTime() > deadline) throw Timeout()
        }

        class Timeout : RuntimeException("Regex timed out")
    }

    /**
     * Returns the first match as a snippet of at most 200 chars around it. Long lines are tested in
     * [LINE_CAP] windows that share more than [ContentMatch.maxMatch] chars, so any match up to that
     * length is found once; `^` and `$` only match at real line edges.
     */
    internal fun grep(input: InputStream, matcher: ContentMatch, limit: Long, guard: Guard = Guard()): Grep {
        input.use { stream ->
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
            // Undecoded bytes (an incomplete UTF-8 sequence, or the binary-check prefix) stay in [bytes].
            val bytes = ByteBuffer.allocate(64 * 1024)
            val chars = CharBuffer.allocate(64 * 1024)
            val line = StringBuilder()
            val keep = matcher.maxMatch + 1
            var continued = false
            var read = 0L

            fun test(lineEnd: Boolean): String? {
                var end = line.length
                if (lineEnd && end > 0 && line[end - 1] == '\r') end--
                // In a continuation window the first char was already tested; before the line ends
                // the last char is tested again in the next window.
                val from = if (continued) 1 else 0
                val to = if (lineEnd) end else end - 1
                if (to <= from) return null
                val text = line.substring(0, end)
                val at = try { guard.timed { matcher.find(text, from, to, guard) } } catch (_: Guard.Timeout) { throw TimedOut() }
                return if (at < 0) null else snippet(text, at)
            }

            fun feed(): String? {
                chars.flip()
                while (chars.hasRemaining()) {
                    val c = chars.get()
                    if (c == '\n') {
                        test(lineEnd = true)?.let { return it }
                        line.setLength(0)
                        continued = false
                        continue
                    }
                    line.append(c)
                    if (line.length >= LINE_CAP) {
                        test(lineEnd = false)?.let { return it }
                        line.delete(0, line.length - keep)
                        continued = true
                    }
                }
                chars.clear()
                return null
            }

            try {
                var eof = false
                while (read < limit && !eof) {
                    if (!guard.isActive()) throw CancellationException("Search stopped")
                    val start = bytes.position()
                    val n = stream.read(bytes.array(), start, minOf(bytes.remaining().toLong(), limit - read).toInt())
                    if (n < 0) { eof = true; break }
                    for (k in start until start + n) {
                        if (read + (k - start) >= BINARY_PREFIX) break
                        if (bytes.array()[k] == 0.toByte()) return Grep(null, read + n)
                    }
                    read += n
                    bytes.position(start + n)
                    // Decide text vs binary on the whole prefix before decoding any of it.
                    if (read < BINARY_PREFIX && read < limit && bytes.hasRemaining()) continue
                    bytes.flip()
                    decoder.decode(bytes, chars, false)
                    bytes.compact()
                    feed()?.let { return Grep(it, read) }
                }
                bytes.flip()
                decoder.decode(bytes, chars, true)
                decoder.flush(chars)
                feed()?.let { return Grep(it, read) }
                if (line.isNotEmpty()) test(lineEnd = true)?.let { return Grep(it, read) }
                return Grep(null, read)
            } catch (_: TimedOut) {
                return Grep(null, read, timedOut = true)
            }
        }
    }

    private class TimedOut : RuntimeException()

    private fun snippet(text: String, at: Int): String {
        if (text.length <= 200) return text.trim()
        val from = (at - 60).coerceIn(0, text.length)
        return text.substring(from, minOf(text.length, from + 200)).trim()
    }
}

/** Content matcher over one window of a line. */
internal sealed class ContentMatch {
    /** Longest match guaranteed to be found on lines longer than [Search.LINE_CAP]. */
    abstract val maxMatch: Int

    /** Start of the first match lying entirely within [from, to) of [text], or -1. */
    abstract fun find(text: String, from: Int, to: Int, guard: Search.Guard): Int

    class Literal(private val text: String, private val ignoreCase: Boolean) : ContentMatch() {
        override val maxMatch get() = text.length
        override fun find(text: String, from: Int, to: Int, guard: Search.Guard): Int {
            val at = text.indexOf(this.text, from, ignoreCase)
            return if (at >= 0 && at + this.text.length <= to) at else -1
        }
    }

    class RegexMatch(private val pattern: Pattern) : ContentMatch() {
        override val maxMatch get() = Search.LINE_CAP / 2
        override fun find(text: String, from: Int, to: Int, guard: Search.Guard): Int {
            // Transparent, non-anchoring bounds: look-around sees the neighbours, and ^/$ only
            // match at the real line edges (text start and end), never at a window cut.
            val m = pattern.matcher(Checked(text, guard)).region(from, to)
                .useTransparentBounds(true).useAnchoringBounds(false)
            return if (m.find()) m.start() else -1
        }
    }

    /** Lets Stop and the time budget interrupt a backtracking match. */
    internal class Checked(private val s: String, private val guard: Search.Guard) : CharSequence {
        private var reads = 0
        override val length get() = s.length
        override fun get(index: Int): Char {
            if (++reads and 4095 == 0) guard.check()
            return s[index]
        }
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = s.substring(startIndex, endIndex)
        override fun toString() = s
    }

    companion object {
        /** Longest literal the windows can always find. */
        const val MAX_LITERAL = Search.LINE_CAP / 2

        /** Largest counted repetition, nested counts multiplied. A zero-width body repeats
         * without reading text, so neither Stop nor the time budget could interrupt it. */
        const val MAX_REPEAT = 1000

        fun of(text: String, regex: Boolean, caseSensitive: Boolean): ContentMatch =
            if (regex) {
                checkRepeats(text)
                RegexMatch(Pattern.compile(text, if (caseSensitive) 0 else Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE))
            } else {
                require(text.length <= MAX_LITERAL) { "Containing text is limited to $MAX_LITERAL characters" }
                Literal(text, !caseSensitive)
            }

        // Android's ICU engine rejects an unescaped closing brace.
        private val counted = Regex("""\{(\d+)(?:,(\d*))?\}""")

        // An inline flag group turning on COMMENTS ((?x), (?ix), (?x:…)) lets spaces and comments
        // sit inside {n, m}, which would hide the count from the scan below.
        private val comments = Regex("""\(\?[a-zA-Z]*x""")

        /** Index after the \Q at [start]'s quoted run (its \E, or the end). */
        private fun quoteEnd(p: String, start: Int): Int {
            val end = p.indexOf("\\E", start + 2)
            return if (end < 0) p.length else end + 2
        }

        /** Index after the character class opening at [start], by Java's rules: a leading ]
         * (after an optional ^) is literal, \Q…\E quotes, and [ opens a nested class. */
        private fun classEnd(p: String, start: Int): Int {
            var i = start
            var depth = 0
            while (i < p.length) {
                when {
                    p[i] == '[' -> {
                        depth++
                        i++
                        if (i < p.length && p[i] == '^') i++
                        if (i < p.length && p[i] == ']') i++
                    }
                    p[i] == ']' -> { i++; if (--depth == 0) return i }
                    p.startsWith("\\Q", i) -> i = quoteEnd(p, i)
                    p[i] == '\\' -> i += 2
                    else -> i++
                }
            }
            return p.length
        }

        /** Rejects {n}, {n,} and {n,m} above [MAX_REPEAT], including counts multiplied through groups,
         * and comments mode, in which a count cannot be read reliably. */
        internal fun checkRepeats(pattern: String) {
            require(!comments.containsMatchIn(pattern)) { "Comments mode (?x) is not supported in search patterns" }
            val outer = ArrayList<Long>() // the enclosing groups' largest products
            var group = 1L // largest product inside the current group
            var atom = 1L // product of the last atom, before its quantifier
            var i = 0
            fun fail(): Nothing = throw IllegalArgumentException("Repeat counts in a pattern are limited to $MAX_REPEAT")
            while (i < pattern.length) {
                val c = pattern[i]
                when {
                    pattern.startsWith("\\Q", i) -> { i = quoteEnd(pattern, i); atom = 1; continue }
                    // \x{h…h} names one character; its braces are not a count.
                    pattern.startsWith("\\x{", i) -> {
                        val end = pattern.indexOf('}', i)
                        i = if (end < 0) pattern.length else end + 1
                        atom = 1
                        continue
                    }
                    c == '\\' -> { i += 2; atom = 1; continue }
                    c == '[' -> { i = classEnd(pattern, i); atom = 1; continue }
                    c == '(' -> { outer.add(group); group = 1 }
                    c == ')' -> {
                        atom = group
                        group = maxOf(outer.removeLastOrNull() ?: 1L, atom)
                    }
                    c == '{' -> counted.matchAt(pattern, i)?.let { m ->
                        val low = m.groupValues[1].toLongOrNull() ?: fail()
                        val high = m.groupValues[2].takeIf { it.isNotEmpty() }?.let { it.toLongOrNull() ?: fail() } ?: low
                        val count = maxOf(low, high)
                        if (count > MAX_REPEAT || atom * count > MAX_REPEAT) fail()
                        atom *= count
                        group = maxOf(group, atom)
                        i = m.range.last
                    }
                    else -> atom = 1
                }
                i++
            }
        }
    }
}
