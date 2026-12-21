// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Per pass. Charge metadata before retaining it, including hidden and duplicate records.
 * Allow one MiB of compression slack for small repetitive members and decoder read-ahead.
 */
internal class ArchiveBudget(
    val maxBytes: Long = ExtractJob.DEFAULT_MAX_BYTES,
    val maxEntries: Int = ExtractJob.DEFAULT_MAX_ENTRIES,
    private val indexBytes: Long = 32L shl 20,
    private val payloadBytes: Long = maxBytes,
    private val work: Work = Work(),
    private val nanoTime: () -> Long = System::nanoTime,
) {
    /** Failed password attempts still cost CPU and decompression work. */
    class Work {
        var expanded = 0L
        var activeNanos = 0L
    }
    var beforeOpen: () -> Unit = {}
    private var metadata = 0L
    private var declared = 0L
    private var packed = 0L
    private var count = 0
    private var decoding = false

    fun requireLimit(ok: Boolean, what: String) {
        if (!ok) throw FsException(FsError.INVALID, "Stopped: archive exceeds the $what limit")
    }

    /** Charge only synchronous decoder calls. Visitors may pause or wait for a user indefinitely. */
    fun <T> decode(block: () -> T): T {
        if (decoding) return block()
        val started = nanoTime()
        decoding = true
        var resource: java.io.Closeable? = null
        return try { block().also { resource = it as? java.io.Closeable } } finally {
            decoding = false
            work.activeNanos += nanoTime() - started
            if (work.activeNanos >= 300_000_000_000L) {
                runCatching { resource?.close() }
                requireLimit(false, "decoder time")
            }
        }
    }

    fun metadata(bytes: Long) {
        requireLimit(bytes in 0..(indexBytes - metadata), "index memory")
        metadata += bytes
    }

    fun entry() = requireLimit(++count <= maxEntries, "number of items")

    fun path(name: String) {
        requireLimit(name.length <= 4096 && name.count { it == '/' || it == '\\' } <= 64, "path length or depth")
        metadata(256L + name.length * 2L)
    }

    fun declare(size: Long, compressed: Long? = null) {
        requireLimit(size in 0..(payloadBytes - declared), "expanded size")
        declared += size
        if (compressed != null) {
            ratio(size, compressed)
            requireLimit(compressed <= Long.MAX_VALUE - packed, "compressed size")
            packed += compressed
            ratio(declared, packed)
        }
    }

    fun ratio(bytes: Long, compressed: Long) {
        requireLimit(compressed >= 0 && (bytes - (1L shl 20)) / 512 <= compressed, "compression ratio")
    }

    /** Deliberately implement skip with counted reads. Some decoders otherwise skip internally. */
    fun stream(input: InputStream, compressed: (() -> Long)? = null, memberSize: Long? = null): InputStream =
        object : FilterInputStream(input) {
            private var total = 0L
            private val single = ByteArray(1)
            override fun read(): Int = if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 255
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = decode { input.read(b, off, minOf(len, 64 * 1024)) }
                if (n > 0) {
                    requireLimit(n <= maxBytes - work.expanded, "expanded size")
                    work.expanded += n
                    total += n
                    if (memberSize != null) requireLimit(total <= memberSize, "declared size")
                    if (compressed != null) ratio(total, compressed())
                }
                return n
            }
            override fun skip(n: Long): Long {
                if (n <= 0) return 0
                val buf = ByteArray(minOf(n, 8192).toInt())
                var left = n
                while (left > 0) {
                    val read = read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                    if (read <= 0) break
                    left -= read
                }
                return n - left
            }
        }

    /** Both ZIP libraries eagerly build their own header tables. Walk actual records, not
     * just the end record's claimed count. Bound local extra fields before Commons parses them.
     */
    fun zip(file: File) = RandomAccessFile(file, "r").use { source ->
        fun read(at: Long, size: Int): ByteBuffer {
            requireLimit(at >= 0 && at <= source.length() - size, "ZIP header bounds")
            source.seek(at)
            return ByteBuffer.wrap(ByteArray(size).also(source::readFully)).order(ByteOrder.LITTLE_ENDIAN)
        }
        val length = source.length()
        val base = maxOf(0, length - 65557)
        val tail = read(base, (length - base).toInt())
        val end = (tail.limit() - 22 downTo 0).firstOrNull {
            tail.getInt(it) == 0x06054b50 && it + 22 + tail.u16(it + 20) == tail.limit()
        } ?: throw FsException(FsError.INVALID, "Missing ZIP end record")
        var boundary = base + end
        var records = tail.u16(end + 10).toLong()
        var size = tail.u32(end + 12)
        var offset = tail.u32(end + 16)
        if (boundary >= 20 && read(boundary - 20, 4).getInt(0) == 0x07064b50) {
            boundary = read(boundary - 20, 20).getLong(8)
            val zip64 = read(boundary, 56)
            requireLimit(zip64.getInt(0) == 0x06064b50 && zip64.getLong(4) == 44L, "ZIP64 header")
            records = zip64.getLong(32)
            size = zip64.getLong(40)
            offset = zip64.getLong(48)
        }
        requireLimit(records in 0..maxEntries.toLong(), "number of items")
        requireLimit(size in 0..minOf(indexBytes, boundary) && offset in 0..boundary - size, "ZIP directory")
        val stub = boundary - size - offset
        var pos = boundary - size
        repeat(records.toInt()) {
            entry()
            val header = read(pos, 46)
            requireLimit(header.getInt(0) == 0x02014b50, "ZIP records")
            val name = header.u16(28)
            val extra = header.u16(30)
            val comment = header.u16(32)
            requireLimit(name <= 4096, "path length")
            metadata(1536L + 4L * (name + extra + comment))
            path(String(read(pos + 46, name).array(), Charsets.ISO_8859_1))
            var local = header.u32(42)
            if (local == 0xffffffffL) {
                val extras = read(pos + 46 + name, extra)
                var i = 0
                while (i + 4 <= extra) {
                    if (extras.u16(i) == 1) {
                        val at = i + 4 + listOf(20, 24).count { header.u32(it) == 0xffffffffL } * 8
                        requireLimit(at <= extra - 8, "ZIP64 offset")
                        local = extras.getLong(at)
                        break
                    }
                    i += 4 + extras.u16(i + 2)
                }
            }
            requireLimit(local in 0 until offset, "ZIP local offset")
            val localHeader = read(local + stub, 30)
            requireLimit(localHeader.getInt(0) == 0x04034b50, "ZIP local header")
            metadata(4L * (localHeader.u16(26) + localHeader.u16(28)))
            pos += 46 + name + extra + comment
        }
        requireLimit(pos == boundary, "ZIP directory length")
    }

    private fun ByteBuffer.u16(index: Int) = getShort(index).toInt() and 0xffff
    private fun ByteBuffer.u32(index: Int) = getInt(index).toLong() and 0xffffffffL
}
