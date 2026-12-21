// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.search

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import java.io.FilterInputStream
import java.io.InputStream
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
                    val (hit, read) = try { grep(fs.openInput(e.location), contentMatcher, q.contentByteLimit) } catch (x: FsException) {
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

    /** Returns the first matching line (trimmed to 200 chars) and bytes read. Binary files (NUL bytes) never match. */
    internal fun grep(input: InputStream, matcher: (String) -> Boolean, limit: Long): Pair<String?, Long> {
        var read = 0L
        var binary = false
        // Limit bytes before decoding. InputStreamReader owns incomplete UTF-8 sequences,
        // including the final truncated sequence when the byte budget runs out.
        val bounded = object : FilterInputStream(input) {
            override fun read(): Int {
                if (read >= limit) return -1
                return super.read().also {
                    if (it >= 0) read++
                    if (it == 0) binary = true
                }
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (read >= limit) return -1
                return super.read(b, off, minOf(len.toLong(), limit - read).toInt()).also { count ->
                    if (count > 0) {
                        read += count
                        for (i in off until off + count) if (b[i] == 0.toByte()) binary = true
                    }
                }
            }
        }
        bounded.reader(Charsets.UTF_8).buffered().use { reader ->
            // Match complete logical lines, bounded by the per-file budget (8 MiB).
            // Arbitrary regexes, including anchors, cannot use a fixed overlap window.
            while (true) {
                val line = reader.readLine() ?: return null to read
                if (binary) return null to read
                if (matcher(line)) return line.trim().take(200) to read
            }
        }
    }
}
