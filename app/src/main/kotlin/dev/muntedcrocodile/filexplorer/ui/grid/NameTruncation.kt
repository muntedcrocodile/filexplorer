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
     *
     * [budget] estimates how many characters fit, or is null. It only decides where the search
     * starts: a right one settles it in two [fits] calls instead of about log2 of the length.
     */
    fun truncate(name: String, isDirectory: Boolean, budget: Int? = null, fits: (String) -> Boolean): String {
        val full = if (isDirectory) "$name/" else name
        if (fits(full)) return full
        val tail = protectedTail(name, isDirectory)
        val body = full.substring(0, full.length - tail.length)
        middle(body, tail, budget?.let { it - tail.length }, fits)?.let { return it }
        if (tail.isNotEmpty()) middle(full, "", budget, fits)?.let { return it }
        return ELLIPSIS
    }

    /**
     * Keeps as many clusters k as fit (head gets the odd one); null when not even k = 0 fits.
     * Gallops away from the [budget] estimate until k is bracketed, then bisects. Without an
     * estimate it checks k = 0 and bisects.
     */
    private fun middle(body: String, tail: String, budget: Int?, fits: (String) -> Boolean): String? {
        val b = clusterBoundaries(body)
        val n = b.size - 1
        fun candidate(k: Int): String {
            val head = (k + 1) / 2
            val back = k / 2
            return body.substring(0, b[head]) + ELLIPSIS + body.substring(b[n - back]) + tail
        }
        var lo = -1 // the largest k seen to fit; -1 = none yet
        var hi = maxOf(n - 1, 0) // every k above this is known, or taken, not to fit
        var probe = if (budget == null) 0 else (budget - ELLIPSIS.length).coerceIn(0, hi)
        var step = if (budget == null) 0 else 1 // gallop distance; 0 = bisect
        var previous: Boolean? = null
        while (lo < hi) {
            val fit = fits(candidate(probe))
            if (fit) lo = probe else hi = probe - 1
            if (previous != null && previous != fit) step = 0 // bracketed
            previous = fit
            probe = when {
                step == 0 -> (lo + hi + 1) shr 1
                fit -> minOf(hi, lo + step)
                else -> maxOf(lo + 1, hi + 1 - step)
            }
            step *= 2
        }
        return if (lo < 0) null else candidate(lo)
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
