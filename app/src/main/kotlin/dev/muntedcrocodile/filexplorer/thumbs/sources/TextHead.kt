// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharsetDecoder
import java.nio.charset.CodingErrorAction

/** Bounded head read and line extraction for text thumbnails. Pure; the fd plumbing lives in [FdIo]. */
object TextHead {
    /** Hard cap on bytes read from any text file. */
    const val MAX_BYTES = 4096
    const val MAX_LINES = 12
    const val MAX_COLUMNS = 48
    private const val TAB_WIDTH = 4

    /**
     * Reads at most [max] bytes. [read] fills `buf[off, off+len)` and returns the count,
     * -1 at end of input, or 0 when nothing is available yet (the caller's reader waits).
     * [read] is never asked for more than the remaining budget.
     */
    fun readBounded(max: Int = MAX_BYTES, read: (buf: ByteArray, off: Int, len: Int) -> Int): ByteArray {
        require(max in 0..MAX_BYTES) { "Head reads are capped at $MAX_BYTES bytes" }
        val buf = ByteArray(max)
        var total = 0
        while (total < max) {
            val n = read(buf, total, max - total)
            if (n < 0) break
            check(n <= max - total) { "Reader returned more than requested" }
            total += n
        }
        return if (total == max) buf else buf.copyOf(total)
    }

    /**
     * Up to [maxLines] display lines from the head bytes: lenient UTF-8 (malformed input becomes
     * U+FFFD; a multi-byte character cut by the read cap is dropped), LF / CRLF / CR line ends,
     * tabs expanded, other control characters shown as "·", each line cut at [maxColumns].
     * An empty input gives an empty list.
     */
    fun lines(bytes: ByteArray, maxLines: Int = MAX_LINES, maxColumns: Int = MAX_COLUMNS): List<String> {
        if (bytes.isEmpty()) return emptyList()
        val text = decodeLenient(bytes)
        val out = ArrayList<String>(maxLines)
        val line = StringBuilder()
        var i = 0
        fun flush() { out.add(line.toString()); line.setLength(0) }
        while (i < text.length && out.size < maxLines) {
            val ch = text[i]
            when {
                ch == '\n' -> flush()
                ch == '\r' -> { flush(); if (i + 1 < text.length && text[i + 1] == '\n') i++ }
                line.length >= maxColumns -> Unit
                ch == '\t' -> repeat(TAB_WIDTH - line.length % TAB_WIDTH) { if (line.length < maxColumns) line.append(' ') }
                ch == '\uFEFF' && i == 0 -> Unit // byte-order mark
                ch.isISOControl() -> line.append('·')
                else -> line.append(ch)
            }
            i++
        }
        if (line.isNotEmpty() && out.size < maxLines) flush()
        return out
    }

    private fun decodeLenient(bytes: ByteArray): String {
        val decoder: CharsetDecoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        val input = ByteBuffer.wrap(bytes)
        val out = CharBuffer.allocate(bytes.size + 1)
        // endOfInput=false leaves a trailing incomplete sequence (cut by the cap) undecoded.
        decoder.decode(input, out, false)
        out.flip()
        return out.toString()
    }
}
