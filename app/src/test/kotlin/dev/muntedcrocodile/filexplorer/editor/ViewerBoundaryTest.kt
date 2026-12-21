// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.LocalFileSystem
import dev.muntedcrocodile.filexplorer.fs.Location
import org.junit.Assert.*
import org.junit.Test

class ViewerBoundaryTest {
    private fun reader(bytes: ByteArray): (Long, Int) -> ByteArray = { off, length ->
        bytes.copyOfRange(off.toInt().coerceAtMost(bytes.size), (off + length).toInt().coerceAtMost(bytes.size))
    }

    private fun stream(data: ByteArray): (Long) -> java.io.InputStream =
        { offset -> data.inputStream().apply { skip(offset) } }

    @Test fun statefulJumpUsesOneStreamAndChecksCancellationDuringReplay() {
        val bytes = ByteArray(2_000_000) { 65 }
        var opens = 0
        val pager = TextPager({ off -> opens++; stream(bytes)(off) }, null, TextEncoding("ISO-2022-JP"))
        assertEquals(1_500_000L, pager.pageAt(1_500_000).start)
        assertEquals(1, opens)
        var checks = 0
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            pager.pageAt(1_000_000) {
                if (++checks == 6) throw java.util.concurrent.CancellationException()
            }
        }
        assertEquals(2, opens)
    }

    @Test fun unknownBinaryProbesUntilEofAndAllowsDistantOffsets() {
        val bytes = ByteArray(3 * HexPage.BLOCK) { it.toByte() }
        val location = Location.Local("/binary")
        val source = object : FileSystem by LocalFileSystem {
            override fun stat(location: Location) = Entry(location, location.name, EntryType.FILE)
            override fun openInput(location: Location, offset: Long) = bytes.inputStream(offset.toInt(), bytes.size - offset.toInt())
        }
        assertNull((Documents.open(source, location, 8192) as Opened.Binary).size)
        val read = reader(bytes)
        val first = HexPage.load(0, read)!!
        assertTrue(first.hasNext)
        assertEquals(HexPage.BLOCK, first.count)
        assertTrue(HexPage.load(first.end, read)!!.hasNext)
        val last = HexPage.load(bytes.lastIndex.toLong(), read)!!
        assertFalse(last.hasNext)
        assertEquals(bytes.size.toLong(), last.end)
        assertNull(HexPage.load(last.end, read))
    }

    @Test fun crAndSplitCrLfKeepByteOffsets() {
        val data = "aa\rbb\r\ncc\rdd\n".toByteArray()
        val pager = TextPager(stream(data), null, TextEncoding.UTF8, pageBytes = 6)
        val rows = mutableListOf<PageRow>()
        var at = 0L
        while (at < data.size) {
            val page = pager.pageAt(at)
            assertTrue(page.end > at)
            rows.addAll(page.rows)
            at = page.end
        }
        assertEquals(listOf(PageRow(0, "aa"), PageRow(3, "bb"), PageRow(7, "cc"), PageRow(10, "dd")), rows)
        assertEquals(7L, pager.pageAt(4, align = true).start)
    }

    @Test fun singleByteCodecsSeekDirectly() {
        for (name in listOf("windows-1252", "ISO-8859-1", "KOI8-R", "IBM437")) {
            val offsets = mutableListOf<Long>()
            val pager = TextPager({ start ->
                offsets.add(start)
                ByteArray(1056) { 65 }.inputStream()
            }, null, TextEncoding(name), pageBytes = 1024)
            val far = 1L shl 33
            val page = pager.pageAt(far)
            pager.pageAt(page.end)
            assertEquals(name, listOf(far, far + 1024), offsets)
        }
    }

    @Test fun consecutiveLegacyPagesAndForwardJumpDoNotReplayPrefix() {
        for (name in listOf("Shift_JIS", "ISO-2022-JP")) {
            val encoding = TextEncoding(name)
            val data = "漢".repeat(20000).toByteArray(encoding.charset())
            val offsets = mutableListOf<Long>()
            var total = 0L
            val pager = TextPager({ off ->
                offsets.add(off)
                object : java.io.FilterInputStream(stream(data)(off)) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int =
                        super.read(b, off, len).also { if (it > 0) total += it }
                }
            }, data.size.toLong(), encoding, pageBytes = 512)
            var at = 0L
            repeat(30) {
                val page = pager.pageAt(at)
                assertTrue(name, page.end > at)
                assertTrue(name, page.rows.all { row -> row.text.all { it == '漢' } })
                at = page.end
            }
            assertTrue("$name read $total for $at", total <= at + 1200)
            val jump = pager.pageAt(30_000, align = true)
            assertTrue(jump.rows.first().text.startsWith("漢"))
            assertEquals(name, 1, offsets.count { it == 0L })
            assertTrue("$name read $total", total < 32_500)
        }
    }

    @Test fun multibyteJumpsAndBackwardPagesStayOnCharacters() {
        for ((name, sample) in listOf("Shift_JIS" to "表漢字", "UTF-16LE" to "🦀", "UTF-16BE" to "🦀", "UTF-8" to "🦀")) {
            val text = sample.repeat(60)
            val encoding = TextEncoding(name)
            val bytes = text.toByteArray(encoding.charset())
            val pager = TextPager(stream(bytes), null, encoding, pageBytes = 17, chunkChars = 3)
            val result = StringBuilder()
            var at = 0L
            while (at < bytes.size) {
                val page = pager.pageAt(at)
                assertEquals(at, page.start)
                assertTrue(page.end > at)
                result.append(page.rows.joinToString("") { it.text })
                at = page.end
            }
            assertEquals(text, result.toString())
            val backward = StringBuilder()
            while (at > 0) {
                val page = pager.pageBefore(at)
                assertTrue(page.start < at)
                assertEquals(at, page.end)
                backward.insert(0, page.rows.joinToString("") { it.text })
                at = page.start
            }
            assertEquals(text, backward.toString())
            val jump = TextPager(stream(bytes), null, encoding, pageBytes = 17).pageAt(101, align = true)
            val value = jump.rows.joinToString("") { it.text }
            assertTrue(value.isNotEmpty())
            assertArrayEquals(bytes.copyOfRange(jump.start.toInt(), jump.end.toInt()), value.toByteArray(encoding.charset()))
        }
    }
}
