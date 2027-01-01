// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileDescriptor

class TextHeadTest {
    /** An endless source that records every request. */
    private class Endless(private val chunk: Int = Int.MAX_VALUE) {
        var served = 0L
        val requests = ArrayList<Int>()
        fun read(buf: ByteArray, off: Int, len: Int): Int {
            requests.add(len)
            val n = minOf(len, chunk)
            buf.fill('a'.code.toByte(), off, off + n)
            served += n
            return n
        }
    }

    @Test fun neverReadsBeyondFourKibFromAnEndlessSource() {
        val src = Endless()
        val out = Bounded.readUpTo(TextHead.MAX_BYTES, src::read)
        assertEquals(4096, out.size)
        assertEquals(4096L, src.served)
        assertEquals(listOf(4096), src.requests)
    }

    @Test fun shortReadsNeverAskPastTheBudget() {
        val src = Endless(chunk = 1000)
        val out = Bounded.readUpTo(TextHead.MAX_BYTES, src::read)
        assertEquals(4096, out.size)
        assertEquals(4096L, src.served)
        assertEquals(listOf(4096, 3096, 2096, 1096, 96), src.requests)
    }

    @Test fun waitsThroughEmptyReadsAndStopsAtEof() {
        val data = "hello".toByteArray()
        var calls = 0
        var pos = 0
        val out = Bounded.readUpTo(TextHead.MAX_BYTES) { buf, off, len ->
            calls++
            when {
                calls % 2 == 1 && pos < data.size -> 0 // nothing ready yet
                pos >= data.size -> -1
                else -> { buf[off] = data[pos++]; 1.also { check(len >= 1) } }
            }
        }
        assertArrayEquals(data, out)
    }

    @Test fun rejectsOverlongReadsAndOversizedBudgets() {
        assertThrows(IllegalStateException::class.java) { Bounded.readUpTo(16) { _, _, len -> len + 1 } }
        assertThrows(IllegalArgumentException::class.java) { FdIo.readHead(FileDescriptor(), 4097) }
        assertEquals(0, Bounded.readUpTo(0) { _, _, _ -> error("must not read") }.size)
    }

    @Test fun emptyFileHasNoLines() {
        assertEquals(emptyList<String>(), TextHead.lines(ByteArray(0)))
        assertEquals(emptyList<String>(), TextHead.lines(ByteArray(0)))
    }

    @Test fun splitsLfCrlfAndCr() {
        assertEquals(listOf("a", "b", "c", "d"), TextHead.lines("a\nb\r\nc\rd".toByteArray()))
        assertEquals(listOf("a", "", "b"), TextHead.lines("a\r\n\r\nb\r\n".toByteArray()))
    }

    @Test fun keepsAtMostTwelveLines() {
        val text = (1..40).joinToString("\n") { "line $it" }
        val lines = TextHead.lines(text.toByteArray())
        assertEquals(12, lines.size)
        assertEquals("line 12", lines.last())
    }

    @Test fun invalidUtf8IsReplacedNotFatal() {
        val bytes = byteArrayOf('o'.code.toByte(), 0xFF.toByte(), 'k'.code.toByte(), 0xC3.toByte(), '\n'.code.toByte(), 'x'.code.toByte())
        assertEquals(listOf("o�k�", "x"), TextHead.lines(bytes))
    }

    @Test fun multibyteCharacterCutByTheCapIsDropped() {
        val euro = "€".toByteArray() // 3 bytes
        val bytes = "ab".toByteArray() + euro.copyOf(2)
        assertEquals(listOf("ab"), TextHead.lines(bytes))
        assertEquals(listOf("ab€"), TextHead.lines("ab".toByteArray() + euro))
    }

    @Test fun binaryContentGivesNoLines() {
        assertEquals(emptyList<String>(), TextHead.lines("readable\u0000start".toByteArray()))
        assertEquals(emptyList<String>(), TextHead.lines(ByteArray(300) { (it * 37 % 255 + 1).toByte() }))
        // A few Latin-1 letters or terminal colours are still text.
        assertEquals(1, TextHead.lines("Gr\u00fc\u00dfe aus K\u00f6ln, sch\u00f6n".toByteArray(Charsets.ISO_8859_1)).size)
        assertEquals(1, TextHead.lines("\u001b[31mred\u001b[0m and \u001b[32mgreen\u001b[0m".toByteArray()).size)
    }

    @Test fun tabsControlsBomAndLongLines() {
        assertEquals(listOf("    x·y"), TextHead.lines("﻿\tx\u0001y".toByteArray()))
        val long = TextHead.lines("z".repeat(500).toByteArray()).single()
        assertEquals(TextHead.MAX_COLUMNS, long.length)
        assertTrue(TextHead.lines("ab\tc".toByteArray()).single() == "ab  c")
    }
}
