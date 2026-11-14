// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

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
    /** Reads up to `length` bytes at `offset` (fewer only at end of file). */
    private val read: (offset: Long, length: Int) -> ByteArray,
    private val fileSize: Long?,
    private val encoding: TextEncoding,
    private val pageBytes: Int = 256 * 1024,
    private val chunkChars: Int = 2000,
) {
    private val unit = when (encoding.charset) { "UTF-16LE", "UTF-16BE" -> 2; "UTF-32LE", "UTF-32BE" -> 4; else -> 1 }
    private val bomLength = encoding.bomBytes().size.toLong()

    /** The page starting at [offset]; with [align], moves forward to the next line start first. */
    fun pageAt(offset: Long, align: Boolean = false): TextPage {
        var start = maxOf(offset, bomLength)
        start -= (start - bomLength) % unit
        var buf = read(start, pageBytes)
        if (align && start > bomLength && buf.isNotEmpty()) {
            val skip = alignForward(buf, 0, minOf(buf.size, 64 * 1024))
            start += skip
            buf = read(start, pageBytes)
        }
        val atEof = buf.size < pageBytes || (fileSize != null && start + buf.size >= fileSize)
        val length = if (atEof) buf.size else cutBack(buf, buf.size)
        return decode(buf, start, length)
    }

    /** The page that ends exactly at [end]. */
    fun pageBefore(end: Long): TextPage {
        if (end <= bomLength) return pageAt(0)
        var start = maxOf(bomLength, end - pageBytes)
        start -= (start - bomLength) % unit
        val buf = read(start, (end - start).toInt())
        val skip = if (start > bomLength) alignForward(buf, 0, buf.size) else 0
        val page = decode(buf.copyOfRange(skip, buf.size), start + skip, buf.size - skip)
        return page
    }

    private fun isNewlineAt(buf: ByteArray, i: Int): Boolean = when (encoding.charset) {
        "UTF-16LE" -> i + 1 < buf.size && buf[i].toInt() == 0x0A && buf[i + 1].toInt() == 0
        "UTF-16BE" -> i + 1 < buf.size && buf[i].toInt() == 0 && buf[i + 1].toInt() == 0x0A
        "UTF-32LE" -> i + 3 < buf.size && buf[i].toInt() == 0x0A && buf[i + 1].toInt() == 0 && buf[i + 2].toInt() == 0 && buf[i + 3].toInt() == 0
        "UTF-32BE" -> i + 3 < buf.size && buf[i].toInt() == 0 && buf[i + 1].toInt() == 0 && buf[i + 2].toInt() == 0 && buf[i + 3].toInt() == 0x0A
        else -> buf[i].toInt() == 0x0A
    }

    /** Bytes to skip from [from] so the page starts after a line break, or at least on a character boundary. */
    private fun alignForward(buf: ByteArray, from: Int, limit: Int): Int {
        var i = from
        while (i < limit) { if (isNewlineAt(buf, i)) return i + unit - from; i += unit }
        return charBoundary(buf, from) - from
    }

    private fun charBoundary(buf: ByteArray, at: Int): Int {
        if (encoding.charset != "UTF-8") return at
        var i = at
        while (i < buf.size && i < at + 3 && (buf[i].toInt() and 0xC0) == 0x80) i++
        return i
    }

    /** Length to keep so the page ends just after its last line break (or on a character boundary). */
    private fun cutBack(buf: ByteArray, length: Int): Int {
        var i = length - unit
        i -= i % unit
        val floor = maxOf(0, length - pageBytes / 2)
        while (i >= floor) { if (isNewlineAt(buf, i)) return i + unit; i -= unit }
        // One enormous line: cut on a character boundary.
        if (encoding.charset == "UTF-8") {
            var j = length
            while (j > 0 && j > length - 4 && (buf[j - 1].toInt() and 0xC0) == 0x80) j--
            if (j > 0 && (buf[j - 1].toInt() and 0xff) >= 0xC0) j-- // lead byte without its continuation
            return if (j > 0) j else length
        }
        if (encoding.charset.startsWith("UTF-16")) {
            // Don't split a surrogate pair: a high surrogate unit is D8..DB.
            val hiIndex = if (encoding.charset == "UTF-16LE") length - 1 else length - 2
            if (length >= 2 && (buf[hiIndex].toInt() and 0xFC) == 0xD8) return length - 2
        }
        return length
    }

    private fun decode(buf: ByteArray, start: Long, length: Int): TextPage {
        val rows = ArrayList<PageRow>()
        var lineStart = 0
        var i = 0
        while (i < length) {
            if (isNewlineAt(buf, i)) {
                addLine(rows, buf, start, lineStart, i)
                lineStart = i + unit
                i += unit
            } else i += unit
        }
        if (lineStart < length) addLine(rows, buf, start, lineStart, length)
        return TextPage(start, start + length, rows)
    }

    private fun addLine(rows: MutableList<PageRow>, buf: ByteArray, base: Long, from: Int, to: Int) {
        var text = TextCodec.decodeForDisplay(buf, encoding.copy(bom = false), from, to)
        if (text.endsWith('\r')) text = text.dropLast(1)
        if (text.length <= chunkChars) { rows.add(PageRow(base + from, text)); return }
        var k = 0
        var first = true
        while (k < text.length) {
            var e = minOf(text.length, k + chunkChars)
            if (e < text.length && Character.isHighSurrogate(text[e - 1])) e--
            rows.add(PageRow(if (first) base + from else null, text.substring(k, e)))
            first = false
            k = e
        }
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
