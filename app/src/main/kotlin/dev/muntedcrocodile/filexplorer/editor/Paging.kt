// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import java.io.InputStream
import java.io.PushbackInputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharsetDecoder
import java.nio.charset.CodingErrorAction

/** One displayed row; [offset] is the byte offset of the line start, null for a continuation chunk. */
data class PageRow(val offset: Long?, val text: String)

/** Bytes [start, end) of a file decoded into rows. */
class TextPage(val start: Long, val end: Long, val rows: List<PageRow>)

/**
 * Reads large text files one bounded page at a time. Pages end at line breaks when one is
 * available, so moving forward and back gives stable boundaries; enormous lines are split into
 * chunks of at most [chunkChars] characters.
 */
class TextPager(
    /** Opens once per page, including any prefix needed to establish decoder state. */
    private val open: (offset: Long) -> InputStream,
    private val fileSize: Long?,
    private val encoding: TextEncoding,
    private val pageBytes: Int = 256 * 1024,
    private val chunkChars: Int = 2000,
) {
    private val bomLength = encoding.bomBytes().size.toLong()
    private val charset = encoding.charset()
    private val singleByte = charset.canEncode() && charset.newEncoder().maxBytesPerChar() == 1f
    private val restartable = encoding.isUnicode || charset.name().uppercase() in setOf(
        "SHIFT_JIS", "WINDOWS-31J", "GB18030", "GBK", "BIG5", "EUC-JP", "EUC-KR",
    )
    private val boundaries = LinkedHashSet<Long>()

    // Stateful decoders cannot be cloned. Carry one live forward checkpoint, including
    // any already-decoded lookahead past the last displayed line.
    private class Forward(
        val decoder: CharsetDecoder,
        val start: Long,
        val offset: Long,
        val tail: String,
        val ends: IntArray,
        val eof: Boolean,
    )
    private var forward: Forward? = null

    init {
        require(pageBytes > 0 && chunkChars > 0)
    }

    fun pageAt(offset: Long, align: Boolean = false, checkActive: () -> Unit = {}): TextPage =
        page(offset.coerceAtLeast(bomLength), null, align, checkActive)

    fun pageBefore(end: Long, checkActive: () -> Unit = {}): TextPage =
        if (end <= bomLength) pageAt(0, checkActive = checkActive)
        else page(maxOf(bomLength, end - pageBytes), end, true, checkActive)

    /** Keep replay and lookahead on one stream. Reopening at each block can
     * download the entire prefix repeatedly when a server ignores Range. */
    private fun window(
        decoder: CharsetDecoder, offset: Long, saved: Forward?, carry: Forward?, checkActive: () -> Unit,
    ): Pair<Long, ByteArray> {
        if (carry?.eof == true) return carry.offset to ByteArray(0)
        val target = maxOf(bomLength, offset - 8)
        var pos = when {
            carry != null -> carry.offset
            singleByte -> offset
            encoding.isUnicode -> target - (target - bomLength) % 4
            saved != null -> saved.offset
            restartable -> boundaries.filter { it <= offset }.maxOrNull() ?: bomLength
            else -> bomLength
        }
        checkActive()
        PushbackInputStream(open(pos), 32).use { stream ->
            fun read(length: Int): ByteArray {
                val bytes = ByteArray(length)
                var n = 0
                while (n < length) {
                    checkActive()
                    val count = stream.read(bytes, n, minOf(length - n, 64 * 1024))
                    if (count < 0) return bytes.copyOf(n)
                    n += count
                }
                return bytes
            }
            if (pos < target && !encoding.isUnicode) {
                val scratch = CharBuffer.allocate(8192)
                while (pos < target) {
                    val bytes = read(minOf(256 * 1024L, target - pos).toInt())
                    val input = ByteBuffer.wrap(bytes)
                    do { scratch.clear() } while (decoder.decode(input, scratch, false).isOverflow)
                    // A multibyte sequence can straddle the replay boundary.
                    if (input.hasRemaining()) stream.unread(bytes, input.position(), input.remaining())
                    if (input.position() == 0) break
                    pos += input.position()
                    if (restartable) rememberBoundary(pos)
                }
            }
            val prefix = carry?.let { (pos - it.start).toInt() } ?: 0
            return pos to read(pageBytes + 32 - prefix.coerceAtMost(pageBytes))
        }
    }

    private fun rememberBoundary(offset: Long) {
        boundaries.add(offset)
        while (boundaries.size > 128) boundaries.remove(boundaries.first())
    }

    /** Decode one scalar at a time, retaining the actual byte boundary for each character.
     * A little lookahead keeps CRLF and surrogate pairs together at either page edge. */
    @Synchronized
    private fun page(offset: Long, before: Long?, align: Boolean, checkActive: () -> Unit): TextPage {
        val saved = forward?.takeIf { offset >= it.start && before == null }
        forward = null
        val carry = saved?.takeIf { it.eof || offset <= it.offset }
        val decoder = saved?.decoder ?: charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        val (readAt, bytes) = window(decoder, offset, saved, carry, checkActive)
        val base = carry?.start ?: readAt
        val prefix = (readAt - base).toInt()
        val want = pageBytes + 32 - prefix.coerceAtMost(pageBytes)
        val eof = bytes.size < want || fileSize != null && readAt + bytes.size >= fileSize
        val input = ByteBuffer.wrap(bytes)
        val output = CharBuffer.allocate(2)
        val text = StringBuilder(carry?.tail.orEmpty())
        val ends = IntArray(text.length + bytes.size * 2 + 1)
        carry?.ends?.copyInto(ends)
        while (input.hasRemaining()) {
            output.clear().limit(1)
            val result = decoder.decode(input, output, eof)
            if (result.isOverflow && output.position() == 0) {
                output.limit(2)
                decoder.decode(input, output, eof)
            }
            if (output.position() == 0) break
            output.flip()
            while (output.hasRemaining()) {
                text.append(output.get())
                ends[text.length] = prefix + input.position()
            }
        }
        // A stateful stream can end with a shift sequence which emits no character.
        if (eof && !input.hasRemaining()) ends[text.length] = prefix + input.position()
        fun position(i: Int) = base + ends[i]
        fun next(i: Int): Int = if (i + 1 < text.length &&
            ((text[i] == '\r' && text[i + 1] == '\n') || ends[i + 1] == ends[i + 2])) i + 2 else i + 1
        fun newline(i: Int) = text[i] == '\r' || text[i] == '\n'

        var start = 0
        while (start < text.length && position(start) < offset) start = next(start)
        if (align && offset > bomLength) {
            var i = start
            while (i < text.length && position(i) - offset < minOf(65536, pageBytes)) {
                val e = next(i)
                if (newline(i)) {
                    if (position(e) < (before ?: position(text.length))) start = e
                    break
                }
                i = e
            }
        }
        val first = position(start)
        var end = start
        var lastBreak = start
        while (end < text.length) {
            val e = next(end)
            if (before != null && position(e) > before) break
            if (before == null && end > start && position(e) - first > pageBytes) break
            if (newline(end)) lastBreak = e
            end = e
        }
        if (before == null && end < text.length && position(lastBreak) - first >= pageBytes / 2 && lastBreak > start) {
            end = lastBreak
        }
        val rows = ArrayList<PageRow>()
        var i = start
        while (i < end) {
            val line = i
            while (i < end && !newline(i)) i = next(i)
            var part = line
            do {
                var cut = minOf(i, part + chunkChars)
                if (cut < i && text[cut - 1].isHighSurrogate()) cut += if (cut - part == 1) 1 else -1
                rows.add(PageRow(if (part == line) position(part) else null, text.substring(part, cut)))
                part = cut
            } while (part < i)
            if (i < end) i = next(i)
        }
        if (!singleByte && !encoding.isUnicode) {
            if (restartable) {
                rememberBoundary(first)
                rememberBoundary(position(end))
            } else if (before == null) {
                forward = Forward(decoder, position(end), readAt + input.position(), text.substring(end),
                    IntArray(text.length - end + 1) { ends[end + it] - ends[end] }, eof)
            }
        }
        return TextPage(first, position(end), rows)
    }
}

/** Hex dump formatting for the binary viewer. */
object HexFormat {
    const val ROW = 16

    /** One dump line: offset, [perRow] hex bytes (padded when [count] is short), then printable ASCII. */
    fun row(offset: Long, bytes: ByteArray, from: Int, count: Int, offsetDigits: Int, perRow: Int = ROW): String {
        val sb = StringBuilder(offsetDigits + 2 + perRow * 3 + 2 + perRow)
        val off = java.lang.Long.toHexString(offset)
        repeat(offsetDigits - off.length) { sb.append('0') }
        sb.append(off).append("  ")
        for (k in 0 until perRow) {
            if (k < count) {
                val v = bytes[from + k].toInt() and 0xff
                sb.append(HEX[v ushr 4]).append(HEX[v and 15])
            } else sb.append("  ")
            sb.append(if (k == 7 && perRow > 8) "  " else " ")
        }
        sb.append(' ')
        for (k in 0 until count) {
            val v = bytes[from + k].toInt() and 0xff
            sb.append(if (v in 0x20..0x7e) v.toChar() else '.')
        }
        return sb.toString()
    }

    fun offsetDigits(size: Long): Int = maxOf(8, java.lang.Long.toHexString(maxOf(0, size - 1)).length)

    private const val HEX = "0123456789abcdef"
}
