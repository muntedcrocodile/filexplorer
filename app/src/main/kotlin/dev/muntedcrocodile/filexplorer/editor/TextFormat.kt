// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

/** How a file's bytes are turned into text: a charset plus whether a byte-order mark leads the file. */
data class TextEncoding(val charset: String, val bom: Boolean = false) {
    val label: String
        get() = when (charset) {
            "UTF-8" -> if (bom) "UTF-8 with BOM" else "UTF-8"
            "UTF-16LE" -> if (bom) "UTF-16 LE" else "UTF-16 LE (no BOM)"
            "UTF-16BE" -> if (bom) "UTF-16 BE" else "UTF-16 BE (no BOM)"
            "UTF-32LE" -> if (bom) "UTF-32 LE" else "UTF-32 LE (no BOM)"
            "UTF-32BE" -> if (bom) "UTF-32 BE" else "UTF-32 BE (no BOM)"
            else -> charset
        }

    val isUnicode get() = charset.startsWith("UTF-")

    fun bomBytes(): ByteArray = if (!bom) ByteArray(0) else when (charset) {
        "UTF-8" -> byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        "UTF-16LE" -> byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        "UTF-16BE" -> byteArrayOf(0xFE.toByte(), 0xFF.toByte())
        "UTF-32LE" -> byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0, 0)
        "UTF-32BE" -> byteArrayOf(0, 0, 0xFE.toByte(), 0xFF.toByte())
        else -> ByteArray(0)
    }

    fun charset(): Charset = Charset.forName(charset)

    companion object {
        val UTF8 = TextEncoding("UTF-8")

        /** Encodings offered first; any other installed charset can be picked as well. */
        val unicodeChoices = listOf(
            TextEncoding("UTF-8"), TextEncoding("UTF-8", bom = true),
            TextEncoding("UTF-16LE", bom = true), TextEncoding("UTF-16BE", bom = true),
        )

        private val commonLegacy = listOf(
            "windows-1252", "ISO-8859-1", "ISO-8859-15", "windows-1250", "windows-1251", "KOI8-R",
            "Shift_JIS", "EUC-JP", "GB18030", "GBK", "Big5", "EUC-KR", "windows-1253", "windows-1254",
            "windows-1255", "windows-1256", "windows-1257", "windows-1258", "IBM437", "x-MacRoman",
        )

        /** Single- and multi-byte legacy charsets this device can both decode and encode, common ones first. */
        fun legacyChoices(): List<TextEncoding> {
            val available = Charset.availableCharsets().values
                .filter { it.canEncode() && !it.name().uppercase().let { n -> n.startsWith("UTF") || n.startsWith("X-UTF") } }
                .map { it.name() }
            val common = commonLegacy.filter { name -> available.any { it.equals(name, ignoreCase = true) } }
            val rest = available.filter { name -> common.none { it.equals(name, ignoreCase = true) } }.sortedBy { it.lowercase() }
            return (common + rest).map { TextEncoding(it) }
        }
    }
}

enum class NewlineStyle(val label: String, val chars: String) {
    LF("LF", "\n"), CRLF("CRLF", "\r\n"), CR("CR", "\r");
}

/** Line endings found in a text. [dominant] is null when the text has no line breaks. */
data class NewlineInfo(val lf: Int, val crlf: Int, val cr: Int) {
    val mixed get() = listOf(lf, crlf, cr).count { it > 0 } > 1
    val dominant: NewlineStyle?
        get() = when {
            lf == 0 && crlf == 0 && cr == 0 -> null
            crlf >= lf && crlf >= cr -> NewlineStyle.CRLF
            lf >= cr -> NewlineStyle.LF
            else -> NewlineStyle.CR
        }
    val label: String
        get() = if (!mixed) dominant?.label ?: "LF" else
            "Mixed (" + listOfNotNull("LF".takeIf { lf > 0 }, "CRLF".takeIf { crlf > 0 }, "CR".takeIf { cr > 0 }).joinToString("+") + ")"
}

sealed interface DecodeResult {
    data class Ok(val text: String, val encoding: TextEncoding) : DecodeResult
    /** The bytes are not valid in [encoding]; [byteOffset] is the first offending byte when known. */
    data class Invalid(val encoding: TextEncoding, val byteOffset: Long?, val message: String) : DecodeResult
}

sealed interface EncodeResult {
    class Ok(val bytes: ByteArray) : EncodeResult
    /** [line] and [column] are 1-based; [codePoint] is the first character the encoding cannot represent. */
    data class Unrepresentable(val charIndex: Int, val line: Int, val column: Int, val codePoint: Int) : EncodeResult {
        val display: String get() = String(Character.toChars(codePoint)) + " (U+%04X)".format(codePoint)
    }
}

object TextCodec {
    /** Byte-order mark at the start of [bytes], if any. UTF-32 is checked before UTF-16 because their LE marks overlap. */
    fun detectBom(bytes: ByteArray, length: Int = bytes.size): TextEncoding? {
        fun b(i: Int) = if (i < length) bytes[i].toInt() and 0xff else -1
        return when {
            b(0) == 0xEF && b(1) == 0xBB && b(2) == 0xBF -> TextEncoding("UTF-8", bom = true)
            b(0) == 0xFF && b(1) == 0xFE && b(2) == 0 && b(3) == 0 -> TextEncoding("UTF-32LE", bom = true)
            b(0) == 0 && b(1) == 0 && b(2) == 0xFE && b(3) == 0xFF -> TextEncoding("UTF-32BE", bom = true)
            b(0) == 0xFF && b(1) == 0xFE -> TextEncoding("UTF-16LE", bom = true)
            b(0) == 0xFE && b(1) == 0xFF -> TextEncoding("UTF-16BE", bom = true)
            else -> null
        }
    }

    /** UTF-16 without a BOM, recognised by mostly-ASCII text whose high bytes are zero. */
    fun detectBomlessUtf16(bytes: ByteArray, length: Int = bytes.size): TextEncoding? {
        val n = minOf(length, 8192) and 1.inv()
        if (n < 4) return null
        var zeroEven = 0
        var zeroOdd = 0
        for (i in 0 until n) if (bytes[i].toInt() == 0) { if (i % 2 == 0) zeroEven++ else zeroOdd++ }
        val half = n / 2
        return when {
            zeroOdd >= half * 0.4 && zeroEven <= half * 0.02 -> TextEncoding("UTF-16LE")
            zeroEven >= half * 0.4 && zeroOdd <= half * 0.02 -> TextEncoding("UTF-16BE")
            else -> null
        }
    }

    /** The encoding to try first for a file starting with [bytes]: its BOM, BOM-less UTF-16, else UTF-8. */
    fun sniff(bytes: ByteArray, length: Int = bytes.size): TextEncoding =
        detectBom(bytes, length) ?: detectBomlessUtf16(bytes, length) ?: TextEncoding.UTF8

    /**
     * Index of the first byte that is not part of valid UTF-8, or -1 when every byte is valid.
     * Rejects overlong forms, surrogates and values above U+10FFFF. When [allowTruncatedEnd] is set,
     * an incomplete sequence at the very end (a cut-off sample) is accepted.
     */
    fun firstInvalidUtf8(bytes: ByteArray, from: Int = 0, to: Int = bytes.size, allowTruncatedEnd: Boolean = false): Int {
        var i = from
        while (i < to) {
            val b0 = bytes[i].toInt() and 0xff
            if (b0 < 0x80) { i++; continue }
            val need: Int
            var lo = 0x80
            var hi = 0xBF
            when (b0) {
                in 0xC2..0xDF -> need = 1
                0xE0 -> { need = 2; lo = 0xA0 }
                in 0xE1..0xEC, 0xEE, 0xEF -> need = 2
                0xED -> { need = 2; hi = 0x9F }
                0xF0 -> { need = 3; lo = 0x90 }
                in 0xF1..0xF3 -> need = 3
                0xF4 -> { need = 3; hi = 0x8F }
                else -> return i
            }
            for (k in 1..need) {
                if (i + k >= to) return if (allowTruncatedEnd) -1 else i
                val b = bytes[i + k].toInt() and 0xff
                val min = if (k == 1) lo else 0x80
                val max = if (k == 1) hi else 0xBF
                if (b < min || b > max) return i
            }
            i += need + 1
        }
        return -1
    }

    /**
     * Heuristic used before opening: true when the sample looks like text in some encoding.
     * A BOM or BOM-less UTF-16 means text; NUL bytes otherwise mean binary; so do many control bytes.
     */
    fun isProbablyText(bytes: ByteArray, length: Int = bytes.size): Boolean {
        if (length == 0) return true
        if (detectBom(bytes, length) != null) return true
        val utf16 = detectBomlessUtf16(bytes, length)
        if (utf16 != null) return true
        var control = 0
        for (i in 0 until length) {
            val b = bytes[i].toInt() and 0xff
            if (b == 0) return false
            if ((b < 0x20 && b != 9 && b != 10 && b != 13 && b != 12 && b != 8 && b != 27) || b == 0x7f) control++
        }
        if (control * 100 > length * 5) return false
        if (firstInvalidUtf8(bytes, 0, length, allowTruncatedEnd = true) < 0) return true
        // Not UTF-8: still text in a legacy encoding unless most high bytes look like noise.
        var high = 0
        for (i in 0 until length) if (bytes[i].toInt() and 0x80 != 0) high++
        return high * 100 <= length * 30
    }

    /**
     * Strict decode. Malformed or unmappable input is reported, never replaced, and the result must
     * re-encode to exactly the original bytes, so an unchanged file always saves byte-for-byte.
     */
    fun decode(bytes: ByteArray, encoding: TextEncoding): DecodeResult {
        val bom = encoding.bomBytes()
        val start = if (bom.isNotEmpty() && bytes.size >= bom.size && bom.indices.all { bytes[it] == bom[it] }) bom.size else 0
        if (encoding.bom && start == 0) return DecodeResult.Invalid(encoding, 0, "The file doesn't start with a ${encoding.label} byte-order mark")
        val charset = runCatching { encoding.charset() }.getOrElse {
            return DecodeResult.Invalid(encoding, null, "${encoding.charset} isn't available on this device")
        }
        if (encoding.charset == "UTF-8") {
            // Checked here rather than trusting the platform decoder's leniency (CESU, overlong forms).
            val bad = firstInvalidUtf8(bytes, start, bytes.size)
            if (bad >= 0) return DecodeResult.Invalid(encoding, bad.toLong(), "Not valid UTF-8 at byte $bad")
        }
        val decoder = charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        val input = ByteBuffer.wrap(bytes, start, bytes.size - start)
        val out = CharBuffer.allocate(((bytes.size - start) * decoder.maxCharsPerByte().toDouble()).toInt().coerceAtLeast(16) + 16)
        var result = decoder.decode(input, out, true)
        if (!result.isError) result = decoder.flush(out)
        if (result.isError) {
            return DecodeResult.Invalid(encoding, input.position().toLong(), "Not valid ${encoding.label} at byte ${input.position()}")
        }
        out.flip()
        val text = out.toString()
        // Strictly decoded Unicode always re-encodes to the same bytes. Legacy decoders can accept
        // input they cannot reproduce (duplicate mappings), so those are verified by re-encoding.
        if (encoding.isUnicode && charset.name().startsWith("UTF-")) return DecodeResult.Ok(text, encoding)
        val again = encode(text, encoding)
        if (again !is EncodeResult.Ok || !again.bytes.contentEquals(bytes)) {
            return DecodeResult.Invalid(encoding, null, "${encoding.label} can't reproduce this file exactly")
        }
        return DecodeResult.Ok(text, encoding)
    }

    /** Lenient decode for read-only display: invalid bytes become U+FFFD. */
    fun decodeForDisplay(bytes: ByteArray, encoding: TextEncoding, from: Int = 0, to: Int = bytes.size): String {
        val charset = runCatching { encoding.charset() }.getOrDefault(Charsets.UTF_8)
        val decoder = charset.newDecoder().onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
        return decoder.decode(ByteBuffer.wrap(bytes, from, to - from)).toString()
    }

    /** Strict encode; refuses instead of substituting characters the encoding can't represent. */
    fun encode(text: CharSequence, encoding: TextEncoding): EncodeResult {
        val encoder = encoding.charset().newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        val input = CharBuffer.wrap(text)
        val bom = encoding.bomBytes()
        val out = ByteBuffer.allocate(bom.size + (text.length * encoder.maxBytesPerChar().toDouble()).toInt() + 16)
        out.put(bom)
        var result = encoder.encode(input, out, true)
        if (!result.isError) result = encoder.flush(out)
        if (result.isError) {
            val index = input.position()
            val cp = Character.codePointAt(text, index.coerceAtMost(text.length - 1))
            val (line, column) = lineColumn(text, index)
            return EncodeResult.Unrepresentable(index, line, column, cp)
        }
        out.flip()
        val bytes = ByteArray(out.remaining())
        out.get(bytes)
        return EncodeResult.Ok(bytes)
    }

    /** 1-based line and column of [index]; CRLF, CR and LF each end a line. */
    fun lineColumn(text: CharSequence, index: Int): Pair<Int, Int> {
        var line = 1
        var lineStart = 0
        var i = 0
        while (i < index && i < text.length) {
            val c = text[i]
            if (c == '\n' || (c == '\r' && (i + 1 >= text.length || text[i + 1] != '\n'))) { line++; lineStart = i + 1 }
            i++
        }
        return line to (index - lineStart + 1)
    }

    fun newlines(text: CharSequence): NewlineInfo {
        var lf = 0
        var crlf = 0
        var cr = 0
        var i = 0
        val n = text.length
        while (i < n) {
            when (text[i]) {
                '\n' -> lf++
                '\r' -> if (i + 1 < n && text[i + 1] == '\n') { crlf++; i++ } else cr++
            }
            i++
        }
        return NewlineInfo(lf, crlf, cr)
    }

    /** Rewrites every line break (LF, CRLF or CR) as [style]. */
    fun convertNewlines(text: CharSequence, style: NewlineStyle): String {
        val sb = StringBuilder(text.length + text.length / 32)
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            when (c) {
                '\r' -> { sb.append(style.chars); if (i + 1 < n && text[i + 1] == '\n') i++ }
                '\n' -> sb.append(style.chars)
                else -> sb.append(c)
            }
            i++
        }
        return sb.toString()
    }

    fun sha256(bytes: ByteArray, length: Int = bytes.size): String =
        MessageDigest.getInstance("SHA-256").apply { update(bytes, 0, length) }.digest().toHex()

    fun sha256(input: java.io.InputStream, limit: Long = Long.MAX_VALUE, checkActive: () -> Unit = {}): Pair<Long, String> {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            checkActive()
            val remaining = limit - total
            val r = input.read(buf, 0, if (remaining >= buf.size) buf.size else remaining.toInt() + 1)
            if (r < 0) break
            if (r > remaining) return (total + r) to "" // probe byte, never a complete digest
            md.update(buf, 0, r)
            total += r
        }
        return total to md.digest().toHex()
    }

    private fun ByteArray.toHex(): String {
        val hex = "0123456789abcdef"
        val sb = StringBuilder(size * 2)
        for (b in this) { val v = b.toInt() and 0xff; sb.append(hex[v ushr 4]).append(hex[v and 15]) }
        return sb.toString()
    }
}
