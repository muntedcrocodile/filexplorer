// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextFormatTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    /** Detect, decode and re-encode unchanged: the bytes must come back identical. */
    private fun roundTrip(original: ByteArray): DecodeResult.Ok {
        val decoded = TextCodec.decode(original, TextCodec.sniff(original))
        assertTrue("expected decodable: $decoded", decoded is DecodeResult.Ok)
        decoded as DecodeResult.Ok
        val again = TextCodec.encode(decoded.text, decoded.encoding)
        assertTrue(again is EncodeResult.Ok)
        assertArrayEquals(original, (again as EncodeResult.Ok).bytes)
        return decoded
    }

    @Test fun unchangedUtf8FilesRoundTripExactly() {
        val samples = listOf(
            "",
            "plain ascii\n",
            "no trailing newline",
            "crlf\r\nlines\r\n",
            "old mac\rlines\r",
            "mixed\nline\r\nendings\rhere",
            "ümlaut, 日本語, emoji 🦀, combining é\n",
            "\u0000nul is valid utf-8\n",
            "in the middle \uFEFF is just a character",
        )
        for (s in samples) assertEquals(TextEncoding.UTF8, roundTrip(s.toByteArray(Charsets.UTF_8)).encoding)
    }

    @Test fun byteOrderMarksAreDetectedStrippedAndRestored() {
        val utf8Bom = bytes(0xEF, 0xBB, 0xBF) + "héllo\r\n".toByteArray()
        val r = roundTrip(utf8Bom)
        assertEquals(TextEncoding("UTF-8", bom = true), r.encoding)
        assertEquals("héllo\r\n", r.text)

        val le = bytes(0xFF, 0xFE) + "a€\n".toByteArray(Charsets.UTF_16LE)
        assertEquals(TextEncoding("UTF-16LE", bom = true), roundTrip(le).encoding)
        assertEquals("a€\n", roundTrip(le).text)

        val be = bytes(0xFE, 0xFF) + "a€🦀\n".toByteArray(Charsets.UTF_16BE)
        assertEquals(TextEncoding("UTF-16BE", bom = true), roundTrip(be).encoding)
    }

    @Test fun bomlessUtf16IsRecognised() {
        val le = "plain text in utf-16\nsecond line\n".toByteArray(Charsets.UTF_16LE)
        assertEquals(TextEncoding("UTF-16LE"), TextCodec.sniff(le))
        assertEquals("plain text in utf-16\nsecond line\n", roundTrip(le).text)
        assertEquals(TextEncoding("UTF-16BE"), TextCodec.sniff("abc def ghi".toByteArray(Charsets.UTF_16BE)))
    }

    @Test fun invalidUtf8IsReportedWithItsOffsetNotReplaced() {
        val latin1 = "caf".toByteArray() + bytes(0xE9) + " ok".toByteArray()
        val r = TextCodec.decode(latin1, TextEncoding.UTF8)
        assertTrue(r is DecodeResult.Invalid)
        assertEquals("Not valid UTF-8 at byte 3", (r as DecodeResult.Invalid).message)
        // Overlong NUL, encoded surrogate, and beyond U+10FFFF are all rejected.
        assertEquals(0, TextCodec.firstInvalidUtf8(bytes(0xC0, 0x80)))
        assertEquals(1, TextCodec.firstInvalidUtf8(bytes(0x41, 0xED, 0xA0, 0x80)))
        assertEquals(0, TextCodec.firstInvalidUtf8(bytes(0xF4, 0x90, 0x80, 0x80)))
        assertEquals(-1, TextCodec.firstInvalidUtf8("ok 🦀".toByteArray()))
        // A sequence cut off by the sample end is fine only when allowed.
        val cut = "ab🦀".toByteArray().copyOf(4)
        assertEquals(2, TextCodec.firstInvalidUtf8(cut))
        assertEquals(-1, TextCodec.firstInvalidUtf8(cut, allowTruncatedEnd = true))
    }

    @Test fun legacyEncodingChoiceDecodesAndRoundTrips() {
        val win1252 = "caf".toByteArray() + bytes(0xE9, 0x20, 0x80, 0x0A) // "café €\n"
        val r = TextCodec.decode(win1252, TextEncoding("windows-1252"))
        assertTrue(r is DecodeResult.Ok)
        assertEquals("café €\n", (r as DecodeResult.Ok).text)
        assertArrayEquals(win1252, (TextCodec.encode(r.text, r.encoding) as EncodeResult.Ok).bytes)

        // 0x81 is undefined in windows-1252: refuse instead of guessing.
        assertTrue(TextCodec.decode(bytes(0x41, 0x81), TextEncoding("windows-1252")) is DecodeResult.Invalid)
        // ISO-8859-1 maps every byte, so it always round-trips.
        val all = ByteArray(256) { it.toByte() }
        val latin1 = TextCodec.decode(all, TextEncoding("ISO-8859-1")) as DecodeResult.Ok
        assertArrayEquals(all, (TextCodec.encode(latin1.text, latin1.encoding) as EncodeResult.Ok).bytes)

        val sjis = "日本語テキスト\n".toByteArray(charset("Shift_JIS"))
        val decoded = TextCodec.decode(sjis, TextEncoding("Shift_JIS")) as DecodeResult.Ok
        assertEquals("日本語テキスト\n", decoded.text)
    }

    @Test fun lossyEncodingIsRefusedWithPosition() {
        val r = TextCodec.encode("line one\r\nprice: 5€\n", TextEncoding("ISO-8859-1"))
        assertTrue(r is EncodeResult.Unrepresentable)
        r as EncodeResult.Unrepresentable
        assertEquals(2, r.line)
        assertEquals(9, r.column)
        assertEquals('€'.code, r.codePoint)

        val emoji = TextCodec.encode("ok\n🦀", TextEncoding("windows-1252")) as EncodeResult.Unrepresentable
        assertEquals(0x1F980, emoji.codePoint)
        assertEquals(2 to 1, emoji.line to emoji.column)

        // A lone surrogate can't be written as UTF-8 either.
        assertTrue(TextCodec.encode("bad \uD800 surrogate", TextEncoding.UTF8) is EncodeResult.Unrepresentable)
    }

    @Test fun newlineDetectionAndConversion() {
        assertEquals(NewlineInfo(2, 0, 0), TextCodec.newlines("a\nb\n"))
        val mixed = TextCodec.newlines("a\r\nb\nc\rd")
        assertTrue(mixed.mixed)
        assertEquals("Mixed (LF+CRLF+CR)", mixed.label)
        assertEquals(NewlineStyle.CRLF, TextCodec.newlines("a\r\nb\r\nc\n").dominant)
        assertNull(TextCodec.newlines("single line").dominant)
        assertEquals("a\r\nb\r\nc\r\nd", TextCodec.convertNewlines("a\r\nb\nc\rd", NewlineStyle.CRLF))
        assertEquals("a\nb\nc\nd", TextCodec.convertNewlines("a\r\nb\nc\rd", NewlineStyle.LF))
        assertEquals("a\rb", TextCodec.convertNewlines("a\nb", NewlineStyle.CR))
    }

    @Test fun binaryDetection() {
        assertTrue(TextCodec.isProbablyText(ByteArray(0)))
        assertTrue(TextCodec.isProbablyText("fun main() {\n\tprintln(\"hi\")\n}\n".toByteArray()))
        assertTrue(TextCodec.isProbablyText("Grüße aus Köln, ½ € pro Stück\n".toByteArray(Charsets.ISO_8859_1)))
        assertTrue(TextCodec.isProbablyText("utf16 text".toByteArray(Charsets.UTF_16LE)))
        assertTrue(TextCodec.isProbablyText(bytes(0xFF, 0xFE, 0x41, 0)))
        assertTrue(TextCodec.isProbablyText("\u001b[31mred\u001b[0m log\n".toByteArray()))
        // PNG header, ELF header, and random bytes are binary.
        assertFalse(TextCodec.isProbablyText(bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0x0D, 0x49, 0x48, 0x44, 0x52)))
        assertFalse(TextCodec.isProbablyText(bytes(0x7F, 0x45, 0x4C, 0x46, 2, 1, 1, 0, 0, 0, 0, 0)))
        val random = java.util.Random(7).let { rnd -> ByteArray(4096).also { rnd.nextBytes(it) } }
        assertFalse(TextCodec.isProbablyText(random))
        assertFalse(TextCodec.isProbablyText("text\u0000with nul".toByteArray()))
        assertFalse(TextCodec.isProbablyText(bytes(1, 2, 3, 4, 5, 6, 7, 0x41)))
    }

    @Test fun everyByteOrderMarkIsWrittenAndRecognised() {
        for ((charset, mark) in listOf(
            "UTF-8" to "EFBBBF", "UTF-16LE" to "FFFE", "UTF-16BE" to "FEFF", "UTF-32LE" to "FFFE0000", "UTF-32BE" to "0000FEFF",
        )) {
            val encoding = TextEncoding(charset, bom = true)
            val bytes = encoding.bomBytes()
            assertEquals(charset, mark, bytes.joinToString("") { "%02X".format(it) })
            assertEquals(encoding, TextCodec.detectBom(bytes))
            assertNull(charset, TextCodec.detectBom(bytes.copyOf(bytes.size - 1)).takeIf { it == encoding })
            assertEquals(0, encoding.copy(bom = false).bomBytes().size)
        }
        assertNull(TextCodec.detectBom(ByteArray(0)))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", TextCodec.sha256("abc".toByteArray()))
    }
}
