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
import kotlinx.coroutines.currentCoroutineContext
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
        if (q.pattern.isEmpty()) return { true }
        val opts = if (q.caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
        return when (q.mode) {
            MatchMode.LITERAL -> { name -> name.contains(q.pattern, ignoreCase = !q.caseSensitive) }
            MatchMode.GLOB -> { val r = Regex(globToRegex(q.pattern), opts); { name -> r.matches(name) } }
            MatchMode.REGEX -> { val r = Regex(q.pattern, opts); { name -> r.containsMatchIn(name) } }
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
    fun run(q: SearchQuery): Flow<SearchEvent> = flow {
        val match = nameMatcher(q)
        val contentMatcher: ((String) -> Boolean)? = q.content?.takeIf { it.isNotEmpty() }?.let { text ->
            if (q.contentRegex) Regex(text, if (q.caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)).let { r -> { s: String -> r.containsMatchIn(s) } }
            else { s: String -> s.contains(text, ignoreCase = !q.caseSensitive) }
        }
        // A literal can straddle two windows of a long line; a regex is only tested on whole lines.
        val overlap = q.content?.takeUnless { q.contentRegex }?.let { it.length - 1 }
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
                if (!match(e.name) || !passesFilters(e, q)) continue
                if (contentMatcher != null) {
                    if (e.type != EntryType.FILE) continue
                    val (hit, read) = try { grep(fs.openInput(e.location), contentMatcher, q.contentByteLimit, overlap) } catch (x: FsException) {
                        emit(SearchEvent.Problem(e.location, x.userMessage)); continue
                    }
                    bytesRead += read
                    if (hit == null) continue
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

    /**
     * Returns the first matching line (trimmed to 200 chars) and bytes read. Binary files (a NUL byte
     * in a chunk before any match) never match. Lines longer than [LINE_CAP] are tested in windows
     * that share [overlap] chars when [overlap] is set (literal text); otherwise (regex) only whole
     * lines within the cap are tested, so anchors keep their meaning.
     */
    internal fun grep(input: InputStream, matcher: (String) -> Boolean, limit: Long, overlap: Int? = null): Pair<String?, Long> {
        input.use { stream ->
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
            // Undecoded bytes (an incomplete UTF-8 sequence) stay in [bytes] for the next read.
            val bytes = ByteBuffer.allocate(64 * 1024)
            val chars = CharBuffer.allocate(64 * 1024)
            val line = StringBuilder()
            val keep = overlap?.coerceIn(0, LINE_CAP - 1)
            var skipping = false
            var read = 0L

            fun test(text: CharSequence): String? {
                val s = text.toString().removeSuffix("\r")
                return if (matcher(s)) s.trim().take(200) else null
            }

            fun feed(): String? {
                chars.flip()
                while (chars.hasRemaining()) {
                    val c = chars.get()
                    if (c == '\n') {
                        if (!skipping) test(line)?.let { return it }
                        line.setLength(0)
                        skipping = false
                        continue
                    }
                    if (skipping) continue
                    line.append(c)
                    if (line.length >= LINE_CAP) {
                        if (keep == null) {
                            line.setLength(0)
                            skipping = true
                        } else {
                            test(line)?.let { return it }
                            line.delete(0, line.length - keep)
                        }
                    }
                }
                chars.clear()
                return null
            }

            while (read < limit) {
                val start = bytes.position()
                val n = stream.read(bytes.array(), start, minOf(bytes.remaining().toLong(), limit - read).toInt())
                if (n < 0) break
                for (k in start until start + n) if (bytes.array()[k] == 0.toByte()) return null to read + n
                read += n
                bytes.position(start + n)
                bytes.flip()
                decoder.decode(bytes, chars, false)
                bytes.compact()
                feed()?.let { return it to read }
            }
            bytes.flip()
            decoder.decode(bytes, chars, true)
            decoder.flush(chars)
            feed()?.let { return it to read }
            if (!skipping && line.isNotEmpty()) test(line)?.let { return it to read }
            return null to read
        }
    }
}
