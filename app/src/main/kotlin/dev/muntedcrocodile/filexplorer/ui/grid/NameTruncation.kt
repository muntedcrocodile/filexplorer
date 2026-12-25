// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui.grid

/**
 * Middle truncation for grid captions (spec #15: "Long names: Middle truncation (keep extension)").
 * Pure: the caller supplies a [fits] predicate (a TextMeasurer check against the tile's text width
 * and 2 lines in the UI, a character budget in tests). Never splits a user-perceived character.
 */
object NameTruncation {
    const val ELLIPSIS = "…"

    /** Longest extension (characters after the last dot) that is kept intact. */
    const val MAX_EXTENSION = 8

    /**
     * The tail kept whole: "/" for folders; ".ext" for files whose last dot is not the leading
     * character and is followed by 1..[MAX_EXTENSION] characters; otherwise "".
     */
    fun protectedTail(name: String, isDirectory: Boolean): String {
        if (isDirectory) return "/"
        val dot = name.lastIndexOf('.')
        if (dot <= 0) return ""
        val ext = name.length - dot - 1
        return if (ext in 1..MAX_EXTENSION) name.substring(dot) else ""
    }

    /**
     * Returns [name] (plus "/" for folders) unchanged when it fits; otherwise the longest
     * "head…tail" that fits, keeping [protectedTail]. When even "…" plus the kept tail does not
     * fit, the whole text is truncated in the middle; "…" alone is the last resort.
     */
    fun truncate(name: String, isDirectory: Boolean, fits: (String) -> Boolean): String {
        val full = if (isDirectory) "$name/" else name
        if (fits(full)) return full
        val tail = protectedTail(name, isDirectory)
        val body = full.substring(0, full.length - tail.length)
        middle(body, tail, fits)?.let { return it }
        if (tail.isNotEmpty()) middle(full, "", fits)?.let { return it }
        return ELLIPSIS
    }

    /** Binary search on the number of kept clusters k (head gets the odd one). */
    private fun middle(body: String, tail: String, fits: (String) -> Boolean): String? {
        val b = clusterBoundaries(body)
        val n = b.size - 1
        fun candidate(k: Int): String {
            val head = (k + 1) / 2
            val back = k / 2
            return body.substring(0, b[head]) + ELLIPSIS + body.substring(b[n - back]) + tail
        }
        if (!fits(candidate(0))) return null
        var lo = 0
        var hi = n - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (fits(candidate(mid))) lo = mid else hi = mid - 1
        }
        return candidate(lo)
    }

    /**
     * Char offsets of user-perceived character boundaries, starting with 0 and ending with
     * [s].length. Keeps surrogate pairs, combining marks, variation selectors, emoji modifiers,
     * ZWJ sequences, tag sequences and regional-indicator pairs (flags) together. Deterministic
     * on the JVM and Android, unlike platform BreakIterator versions.
     */
    fun clusterBoundaries(s: String): IntArray {
        val out = IntArray(s.length + 1)
        var count = 0
        out[count++] = 0
        var i = 0
        while (i < s.length) {
            val first = s.codePointAt(i)
            i += Character.charCount(first)
            var regional = if (isRegional(first)) 1 else 0
            while (i < s.length) {
                val next = s.codePointAt(i)
                if (next == ZWJ) {
                    i += Character.charCount(next)
                    if (i < s.length) i += Character.charCount(s.codePointAt(i))
                    continue
                }
                if (isExtend(next)) { i += Character.charCount(next); continue }
                if (regional == 1 && isRegional(next)) { i += Character.charCount(next); regional = 2; continue }
                break
            }
            out[count++] = i
        }
        return out.copyOf(count)
    }

    private const val ZWJ = 0x200D

    private fun isRegional(cp: Int) = cp in 0x1F1E6..0x1F1FF

    private fun isExtend(cp: Int): Boolean = when (Character.getType(cp)) {
        Character.NON_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt() -> true
        else -> cp in 0xFE00..0xFE0F || cp in 0xE0100..0xE01EF || cp in 0x1F3FB..0x1F3FF || cp in 0xE0020..0xE007F
    }
}
