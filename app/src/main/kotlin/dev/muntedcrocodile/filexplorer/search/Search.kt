// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.search

import com.google.re2j.Pattern
import dev.muntedcrocodile.filexplorer.editor.SearchPatternException
import dev.muntedcrocodile.filexplorer.archive.Stopping
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.THE_SERVER
import dev.muntedcrocodile.filexplorer.fs.errorText
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Job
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
    val contentByteLimit: Long = Search.CONTENT_LIMIT,
)

sealed interface SearchEvent {
    data class Match(val entry: Entry, val relative: String, val parent: Location, val line: String? = null) : SearchEvent
    /** [matches] so far, including those past the limit, which are only counted. */
    data class Progress(val visited: Int, val current: String, val matches: Int) : SearchEvent
    data class Problem(val location: Location, val message: String) : SearchEvent
    /** Nothing was found in the part of [location] that was read, and there is more of it. */
    data class CutShort(val location: Location) : SearchEvent
    data class Finished(val visited: Int, val matches: Int, val bytesRead: Long) : SearchEvent
}

object Search {
    /** Bytes read of each file in a content search. [CONTENT_LIMIT_TEXT] is what the user is told. */
    const val CONTENT_LIMIT = 8L * 1024 * 1024
    const val CONTENT_LIMIT_TEXT = "8 MiB"

    /** Compiles the name matcher; throws IllegalArgumentException for an invalid pattern. */
    fun nameMatcher(q: SearchQuery): (String) -> Boolean {
        val match = nameMatch(q)
        return { name -> match.matches(name, Guard()) }
    }

    /** Matches one name. Glob and regex matching run under [guard], so Stop and the time budget
     * end it ([Guard.Timeout] when the budget runs out). */
    internal fun interface NameMatch { fun matches(name: String, guard: Guard): Boolean }

    /** Like [nameMatcher], with content search's Stop checks and time budget. */
    internal fun nameMatch(q: SearchQuery): NameMatch {
        if (q.pattern.isEmpty()) return NameMatch { _, _ -> true }
        return when (q.mode) {
            MatchMode.LITERAL -> NameMatch { name, _ -> name.contains(q.pattern, ignoreCase = !q.caseSensitive) }
            MatchMode.GLOB -> {
                val glob = Patterns.compileGlob(q.pattern, q.caseSensitive)
                NameMatch { name, guard -> guard.timed { glob.matcher(Checked(name, guard)).matches() } }
            }
            MatchMode.REGEX -> {
                val regex = Patterns.compile(q.pattern, q.caseSensitive)
                NameMatch { name, guard -> guard.timed { regex.matcher(Checked(name, guard)).find() } }
            }
        }
    }

    /** The most matches a search sends. It counts the rest, so its total is exact. */
    const val MAX_MATCHES = 5_000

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
            val listing = try { Stopping.with(coroutine[Job]) { fs.list(dir) } } catch (e: FsException) {
                emit(SearchEvent.Problem(dir, e.userMessage)); continue
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                emit(SearchEvent.Problem(dir, problemText(e, dir))); continue
            }
            if (!listing.complete) emit(SearchEvent.Problem(dir, listing.note ?: "Some entries could not be read."))
            for (e in listing.entries.sortedBy { it.name }) {
                currentCoroutineContext().ensureActive()
                visited++
                if (visited % 200 == 0) emit(SearchEvent.Progress(visited, dir.display, matches))
                if (!q.includeHidden && e.isHidden) continue
                val childRel = if (rel.isEmpty()) e.name else "$rel/${e.name}"
                if (e.type == EntryType.DIRECTORY) {
                    if (depth + 1 < q.maxDepth) queue.add(Triple(e.location, childRel, depth + 1))
                    else emit(SearchEvent.Problem(e.location, "Search stopped here at the limit of ${q.maxDepth} levels."))
                }
                // Metadata first: it is cheap, and an excluded entry must not count as skipped.
                if (!passesFilters(e, q)) continue
                val named = try { match.matches(e.name, Guard({ coroutine.isActive }, nameBudgetNanos)) } catch (_: Guard.Timeout) {
                    // Skipped, never "no match": the summary counts it.
                    emit(SearchEvent.Problem(e.location, TIMED_OUT)); continue
                }
                if (!named || (contentMatcher != null && e.type != EntryType.FILE)) continue
                val unknown = when {
                    e.size == null && (q.minSize != null || q.maxSize != null) -> "Size unavailable"
                    e.modified == null && (q.modifiedAfter != null || q.modifiedBefore != null) -> "Modification time unavailable"
                    else -> null
                }
                if (unknown != null) {
                    emit(SearchEvent.Problem(e.location, unknown))
                    continue
                }
                if (contentMatcher != null) {
                    val result = try {
                        grep(Stopping.with(coroutine[Job]) { fs.openInput(e.location) }, contentMatcher, q.contentByteLimit, Guard({ coroutine.isActive }, regexBudgetNanos))
                    } catch (x: FsException) {
                        emit(SearchEvent.Problem(e.location, x.userMessage)); continue
                    } catch (x: IOException) {
                        // Failed while being read: this file only. Stop can also surface as an IOException.
                        currentCoroutineContext().ensureActive()
                        emit(SearchEvent.Problem(e.location, problemText(x, e.location))); continue
                    }
                    bytesRead += result.read
                    // Skipped, never "no match": the summary counts it.
                    if (result.timedOut) emit(SearchEvent.Problem(e.location, TIMED_OUT))
                    if (result.binary) emit(SearchEvent.Problem(e.location, "Could not search this file as UTF-8 text."))
                    if (result.truncated) emit(SearchEvent.CutShort(e.location))
                    val hit = result.hit ?: continue
                    if (++matches <= MAX_MATCHES) emit(SearchEvent.Match(e, childRel, dir, hit))
                } else {
                    if (++matches <= MAX_MATCHES) emit(SearchEvent.Match(e, childRel, dir))
                }
            }
        }
        emit(SearchEvent.Finished(visited, matches, bytesRead))
    }

    /** What to tell the user about [e], which happened at [location]. */
    internal fun problemText(e: Throwable, location: Location): String =
        errorText(e, location.name, if (location is Location.Remote) THE_SERVER else null)

    private fun passesFilters(e: Entry, q: SearchQuery): Boolean {
        when (q.type) {
            TypeFilter.FILES -> if (e.type != EntryType.FILE) return false
            TypeFilter.DIRECTORIES -> if (e.type != EntryType.DIRECTORY) return false
            TypeFilter.LINKS -> if (e.type != EntryType.SYMLINK) return false
            TypeFilter.ANY -> {}
        }
        if (q.minSize != null && e.size != null && e.size < q.minSize) return false
        if (q.maxSize != null && e.size != null && e.size > q.maxSize) return false
        if (q.modifiedAfter != null && e.modified != null && e.modified < q.modifiedAfter) return false
        if (q.modifiedBefore != null && e.modified != null && e.modified > q.modifiedBefore) return false
        return true
    }

    /** Longest line or window held in memory while matching content. */
    internal const val LINE_CAP = 16_384

    /** Bytes inspected for NUL to classify a file as binary, independent of read sizes (as git does). */
    internal const val BINARY_PREFIX = 8_192

    /** [SearchEvent.Problem] message for a file skipped because its regex ran out of time. */
    const val TIMED_OUT = "This took too long to search, so it was skipped."

    /**
     * Regex time per file before it is skipped as timed out, a backstop behind Stop. RE2/J's time is
     * linear, about 0.1 to 0.2 µs per char for ordinary patterns on a desktop and twice that on long
     * lines, so at most 3 s for the 8 MB read per file. This leaves a slow phone 20 times as long.
     */
    internal const val REGEX_BUDGET_NANOS = 60_000_000_000L

    /**
     * Name pattern time per entry before it is skipped as timed out. Names have at most 255 chars:
     * well under 1 ms for ordinary patterns and 20 ms for the largest one accepted. The first match
     * also loads and interprets RE2/J, measured at 0.2 s on a busy desktop.
     */
    internal const val NAME_BUDGET_NANOS = 5_000_000_000L

    /** [truncated] when nothing was found up to the limit and the file goes on. */
    internal data class Grep(val hit: String?, val read: Long, val timedOut: Boolean = false, val truncated: Boolean = false, val binary: Boolean = false)

    /** Stop and time limits for one file or name, checked before and, through [Checked], inside each match. */
    internal class Guard(val isActive: () -> Boolean = { true }, val budgetNanos: Long = REGEX_BUDGET_NANOS) {
        private var spent = 0L
        private var deadline = Long.MAX_VALUE

        fun <T> timed(block: () -> T): T {
            val start = System.nanoTime()
            val remaining = budgetNanos - spent
            deadline = if (remaining > Long.MAX_VALUE - start) Long.MAX_VALUE else start + remaining
            try { check(); return Patterns.bounded(block) } finally { spent += System.nanoTime() - start; deadline = Long.MAX_VALUE }
        }

        fun check() {
            if (!isActive()) throw CancellationException("Search stopped")
            if (System.nanoTime() >= deadline) throw Timeout()
        }

        class Timeout : RuntimeException("Regex timed out")
    }

    /** Lets Stop and the time budget interrupt a match. RE2/J may take [Patterns.MAX_PROGRAM] steps per read. */
    internal class Checked(private val s: String, private val guard: Guard) : CharSequence {
        private var reads = 0
        override val length get() = s.length
        override fun get(index: Int): Char {
            if (++reads and 63 == 0) guard.check()
            return s[index]
        }
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = s.substring(startIndex, endIndex)
        override fun toString() = s
    }

    /** Text kept before the first match start a window tests, for `^`, `\b` and the snippet. */
    private const val BEFORE = 64

    /**
     * Returns the first match as a snippet of at most 200 chars around it. Lines up to [LINE_CAP]
     * chars are matched whole. Longer ones are matched in overlapping [LINE_CAP] windows, with the
     * same result as on the whole line for every match up to [ContentMatch.maxMatch] chars. `^`, `$`
     * and `\b` depend on one char on either side, which each window holds but never matches at its cut.
     */
    internal fun grep(input: InputStream, matcher: ContentMatch, limit: Long, guard: Guard = Guard()): Grep {
        input.use { stream ->
            val decoder = Charsets.UTF_8.newDecoder()
            // Undecoded bytes (an incomplete UTF-8 sequence, or the binary-check prefix) stay in [bytes].
            val bytes = ByteBuffer.allocate(64 * 1024)
            val chars = CharBuffer.allocate(64 * 1024)
            val line = StringBuilder()
            var from = 0 // first match start in [line] not tested yet; above 0 once text was dropped
            var read = 0L

            /** [index], moved off the middle of a surrogate pair. */
            fun whole(index: Int) =
                if (index in 1 until line.length && line[index].isLowSurrogate() && line[index - 1].isHighSurrogate()) index - 1 else index

            fun test(lineEnd: Boolean, following: Char? = null): String? {
                var end = line.length
                if (lineEnd && end > 0 && line[end - 1] == '\r') end--
                // Before the line ends, the last char or the lookahead is only context for the match.
                val to = if (lineEnd || following != null) end else end - 1
                if (to <= from) return null
                val text = line.substring(0, end)
                val window = if (following == null) text else text + following
                val at = try { guard.timed { matcher.find(window, from, to, guard) } } catch (_: Guard.Timeout) { throw TimedOut() }
                if (at >= 0) return snippet(text, at)
                if (!lineEnd && following == null) {
                    // Every start before this one had room for the longest match.
                    val next = whole(to - matcher.maxMatch + 1)
                    val start = whole(maxOf(0, next - BEFORE))
                    line.delete(0, start)
                    from = next - start
                }
                return null
            }

            fun feed(): String? {
                chars.flip()
                while (chars.hasRemaining()) {
                    val c = chars.get()
                    if (c == '\n') {
                        test(lineEnd = true)?.let { return it }
                        line.setLength(0)
                        from = 0
                        continue
                    }
                    if (line.length >= LINE_CAP) test(lineEnd = false)?.let { return it }
                    line.append(c)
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
                        if (bytes.array()[k] == 0.toByte()) return Grep(null, read + n, binary = true)
                    }
                    read += n
                    bytes.position(start + n)
                    // Decide text vs binary on the whole prefix before decoding any of it.
                    if (read < BINARY_PREFIX && read < limit && bytes.hasRemaining()) continue
                    bytes.flip()
                    if (decoder.decode(bytes, chars, false).isError) return Grep(null, read, binary = true)
                    bytes.compact()
                    feed()?.let { return Grep(it, read) }
                }
                // A file ending exactly at the limit was read whole. A split code point at a
                // byte limit is not a decoding error or part of the searchable text.
                val next = ByteArray(1)
                val more = !eof && stream.read(next, 0, 1) > 0
                bytes.flip()
                if (decoder.decode(bytes, chars, !more).isError) return Grep(null, read, binary = true)
                if (!more) decoder.flush(chars)
                feed()?.let { return Grep(it, read) }
                if (line.isNotEmpty()) {
                    // Only newline and ASCII word boundaries need context past the limit.
                    val following = if (!more) null else if (bytes.hasRemaining()) '�' else next[0].toInt().toChar()
                    val end = following == null || following == '\n'
                    test(end, following.takeUnless { end })?.let { return Grep(it, read) }
                }
                return Grep(null, read, truncated = more)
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

    /**
     * Start of the first match lying entirely within [from, to) of [text], or -1. The line goes on
     * after [text] when [to] is below its length.
     */
    abstract fun find(text: String, from: Int, to: Int, guard: Search.Guard): Int

    class Literal(private val text: String, private val ignoreCase: Boolean) : ContentMatch() {
        override val maxMatch get() = text.length
        override fun find(text: String, from: Int, to: Int, guard: Search.Guard): Int {
            val at = text.indexOf(this.text, from, ignoreCase)
            return if (at >= 0 && at + this.text.length <= to) at else -1
        }
    }

    class RegexMatch(private val atLineEnd: Pattern, private val beforeCut: Pattern) : ContentMatch() {
        override val maxMatch get() = MAX_REGEX
        override fun find(text: String, from: Int, to: Int, guard: Search.Guard): Int {
            val m = (if (to < text.length) beforeCut else atLineEnd).matcher(Search.Checked(text, guard))
            return if (m.find(from)) m.start() else -1
        }
    }

    companion object {
        /** Longest literal the windows can always find. */
        const val MAX_LITERAL = Search.LINE_CAP / 2

        /** Longest regex match the windows can always find. */
        const val MAX_REGEX = Search.LINE_CAP / 2

        fun of(text: String, regex: Boolean, caseSensitive: Boolean): ContentMatch =
            if (regex) {
                RegexMatch(Patterns.compile(text, caseSensitive), Patterns.compileBeforeCut(text, caseSensitive))
            } else {
                if (text.length > MAX_LITERAL) throw SearchPatternException("Containing text is limited to $MAX_LITERAL characters.")
                Literal(text, !caseSensitive)
            }
    }
}
