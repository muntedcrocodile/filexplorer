// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.jobs.SignOfLife
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files

/** Per pass. Charge metadata before retaining it, including hidden and duplicate records.
 * Allow one MiB of compression slack for small repetitive members and decoder read-ahead.
 *
 * The charges follow the heap that each structure was measured to keep, rounded up.
 * ArchiveManyFilesTest compares them. Update them when a library or a retained class changes.
 *
 * [maxBytes] is the limit the user set for an extraction. Looking into an archive writes nothing
 * and keeps no contents, so there only [ratio] and the decoder time bound what is read.
 */
internal class ArchiveBudget(
    val maxBytes: Long = Long.MAX_VALUE,
    val maxEntries: Int = ExtractJob.DEFAULT_MAX_ENTRIES,
    indexBytes: Long = INDEX_BYTES,
    private val payloadBytes: Long = maxBytes,
    private val work: Work = Work(),
    private val nanoTime: () -> Long = System::nanoTime,
) {
    companion object {
        private const val MAX_HEADER = 8L shl 20
        private const val MAX_INPUT_PER_CALL = 8L shl 20
        private const val DECODER_NANOS = 300_000_000_000L
        /** A decoder may take longer for more output, but only while it delivers at least 8 MiB per second. */
        private const val NANOS_PER_BYTE = 1_000_000_000L / (8L shl 20)

        /** A quarter of the app's heap, which leaves room for a job's own index and reader. */
        fun indexBytes(heapBytes: Long): Long = (heapBytes / 4).coerceIn(16L shl 20, 64L shl 20)
        val INDEX_BYTES = indexBytes(Runtime.getRuntime().maxMemory())

        /** The heap that [text] takes. Only ASCII is stored in one byte per character. */
        fun text(text: String?): Long =
            if (text == null) 0 else 40L + if (text.all { it.code < 128 }) text.length.toLong() else 2L * text.length

        /** What reading a ZIP directory keeps for one entry, in both ZIP libraries. */
        private fun zipEntry(name: Int, extra: Int, fields: Int, comment: Int) =
            1024L + 4L * (name + extra + comment) + 160L * fields

        /** Whether this app could open an archive with these [paths] again. */
        fun canOpen(format: ArchiveFormat, paths: Sequence<String>): Boolean = try {
            // The reader's tables are gone before the tree is built.
            val reading = ArchiveBudget()
            val tree = ArchiveBudget()
            for (path in paths) {
                val name = ArchivePaths.nameOf(path)
                reading.entry()
                reading.path(path)
                // The app writes at most a few small extra fields.
                if (format == ArchiveFormat.ZIP) reading.metadata(zipEntry(path.toByteArray().size, 64, 4, 0))
                for (budget in listOf(reading, tree)) budget.metadata(320 + 2 * text(path))
                tree.node(path, directory = true)
                tree.metadata(ArchiveNames.cost(path, name, name))
            }
            true
        } catch (_: FsException) { false }
    }

    private val indexBytes = minOf(indexBytes, INDEX_BYTES)
    // Kept, because a stream can be read on another thread than the one that opened it.
    private val job = Stopping.job
    // Byte ceilings apply to one complete scan, including replay of receipted members.
    // Only active time accumulates across failed password attempts.
    private var expanded = 0L
    class Work {
        var activeNanos = 0L
        var produced = 0L
        val allowedNanos get() = DECODER_NANOS + minOf(produced, Long.MAX_VALUE / 256) * NANOS_PER_BYTE
    }
    var beforeOpen: () -> Unit = {}
    /** Charged now. Kept by an index as its weight in the cache. */
    var metadata = 0L
        private set
    private var headers = 0L
    private var declared = 0L
    private var packed = 0L
    private var count = 0
    private var decoding = false
    private var started = 0L
    private var inputBytes = 0L

    fun requireLimit(ok: Boolean, what: String) {
        if (!ok) throw FsException(FsError.INVALID, "Stopped: archive exceeds the $what limit")
    }

    /** Charge only synchronous decoder calls. Visitors may pause or wait for a user indefinitely. */
    fun <T> decode(block: () -> T): T {
        if (decoding) return block()
        started = nanoTime()
        inputBytes = 0
        decoding = true
        var resource: java.io.Closeable? = null
        return try { block().also { resource = it as? java.io.Closeable } } finally {
            decoding = false
            work.activeNanos += nanoTime() - started
            if (work.activeNanos >= work.allowedNanos) {
                runCatching { resource?.close() }
                requireLimit(false, "decoder time")
            }
        }
    }

    /** Check inside constructors and reads that can scan padding or empty streams without
     * returning a single byte to the expanded-output meter. Never delegate an unbounded skip.
     */
    fun compressed(raw: InputStream): InputStream = object : FilterInputStream(raw.buffered()) {
        private fun checkWork() {
            Stopping.check(job)
            requireLimit(!decoding || nanoTime() - started < work.allowedNanos - work.activeNanos, "decoder time")
            requireLimit(inputBytes < MAX_INPUT_PER_CALL, "compressed input work")
        }
        override fun read(): Int {
            checkWork()
            return super.read().also { if (it >= 0) inputBytes++ }
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            checkWork()
            return super.read(b, off, minOf(len, (MAX_INPUT_PER_CALL - inputBytes).toInt())).also {
                if (it > 0) inputBytes += it
            }
        }
        override fun skip(n: Long): Long {
            checkWork()
            return super.skip(minOf(n, MAX_INPUT_PER_CALL - inputBytes)).also { if (it > 0) inputBytes += it }
        }
    }

    /** Bound each contiguous allocation independently of the total retained metadata. */
    fun header(bytes: Long) {
        requireLimit(bytes in 0..MAX_HEADER, "index memory")
        metadata(bytes)
        headers += bytes
    }

    /** The buffers charged by [header] are gone once the library has parsed them. */
    fun releaseHeaders() {
        metadata -= headers
        headers = 0
    }

    /** Gives back what a closed reader had charged. */
    fun release(bytes: Long) {
        check(bytes in 0..metadata)
        metadata -= bytes
    }

    /** Reads [file] for a library that takes no stream. */
    fun channel(file: File): SeekableByteChannel = StoppingChannel(Files.newByteChannel(file.toPath()), job)

    /** [file] with the same check, for zip4j. */
    fun randomAccess(file: File): RandomAccessFile = object : RandomAccessFile(file, "r") {
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            Stopping.check(job)
            return super.read(b, off, len)
        }
    }

    fun metadata(bytes: Long) {
        Stopping.check(job)
        requireLimit(bytes in 0..(indexBytes - metadata), "index memory")
        metadata += bytes
    }

    private fun requireSize(ok: Boolean) {
        if (!ok) throw FsException(FsError.INVALID, "Stopped: archive exceeds the expanded size limit. Raise the limit to extract it.")
    }

    fun entry() {
        Stopping.check(job)
        requireLimit(++count <= maxEntries, "number of items")
    }

    fun path(name: String) {
        requireLimit(name.length <= 4096 && name.count { it == '/' || it == '\\' } <= 64, "path length or depth")
    }

    fun member(m: RawMember) = metadata(176 + text(m.rawName) + text(m.encodedName) + text(m.linkTarget) +
        text(m.owner) + text(m.group))

    /** One place in the member tree. A directory also has a table of its children. */
    fun node(path: String, directory: Boolean) =
        metadata((if (directory) 320 else 216) + text(path) + text(ArchivePaths.nameOf(path)))

    fun declare(size: Long, compressed: Long? = null) {
        requireSize(size in 0..(payloadBytes - declared))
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
                Stopping.check(job)
                val n = decode { input.read(b, off, minOf(len, 64 * 1024)) }
                SignOfLife.report() // skipping and indexing reach no checkpoint
                if (n > 0) {
                    requireSize(n <= maxBytes - expanded)
                    expanded += n
                    work.produced += n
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
            tail.getInt(it) == 0x06054b50
        } ?: throw FsException(FsError.INVALID, "Missing ZIP end record")
        requireLimit(end + 22 + tail.u16(end + 20) == tail.limit(), "ZIP end record")
        requireLimit(tail.u16(end + 4) == 0 && tail.u16(end + 6) == 0, "single-disk ZIP")
        val diskRecords = tail.u16(end + 8).toLong()
        var boundary = base + end
        var records = tail.u16(end + 10).toLong()
        var size = tail.u32(end + 12)
        var offset = tail.u32(end + 16)
        val hasZip64 = boundary >= 20 && read(boundary - 20, 4).getInt(0) == 0x07064b50
        if (hasZip64) {
            val locator = read(boundary - 20, 20)
            requireLimit(locator.u32(4) == 0L && locator.u32(16) == 1L &&
                locator.getLong(8) == boundary - 20 - 56, "ZIP64 locator")
            boundary = locator.getLong(8)
            val zip64 = read(boundary, 56)
            requireLimit(zip64.getInt(0) == 0x06064b50 && zip64.getLong(4) == 44L &&
                zip64.getLong(16) == 0L && zip64.getLong(24) == zip64.getLong(32), "ZIP64 header")
            requireLimit((diskRecords == 65535L || diskRecords == zip64.getLong(32)) &&
                (records == 65535L || records == zip64.getLong(32)) &&
                (size == 0xffffffffL || size == zip64.getLong(40)) &&
                (offset == 0xffffffffL || offset == zip64.getLong(48)), "consistent ZIP64 directory")
            records = zip64.getLong(32)
            size = zip64.getLong(40)
            offset = zip64.getLong(48)
        } else requireLimit(diskRecords == records, "ZIP record count")
        requireLimit(records in 0..maxEntries.toLong(), "number of items")
        // Commons adjusts both ZIP32 offsets for a prepended executable. ZIP64 and
        // zip4j use absolute offsets, so a nonzero adjustment is Commons-only.
        requireLimit(size in 0..minOf(indexBytes, boundary) && offset in 0..boundary - size, "ZIP directory")
        val stub = boundary - size - offset
        requireLimit(!hasZip64 || stub == 0L, "ZIP directory")
        var pos = offset + stub
        repeat(records.toInt()) {
            entry()
            val header = read(pos, 46)
            requireLimit(header.getInt(0) == 0x02014b50, "ZIP records")
            requireLimit(stub == 0L || header.u16(8) and 1 == 0, "encrypted ZIP directory")
            val name = header.u16(28)
            val extra = header.u16(30)
            val comment = header.u16(32)
            requireLimit(name <= 4096, "path length")
            val names = read(pos + 46, name + extra)
            path(String(names.array(), 0, name, Charsets.ISO_8859_1))
            val extras = ByteBuffer.wrap(names.array().copyOfRange(name, name + extra)).order(ByteOrder.LITTLE_ENDIAN)
            metadata(zipEntry(name, extra, fields(extras), comment))
            var local = header.u32(42)
            // Only plain ZIP32 offsets are known to take the Commons stub adjustment.
            requireLimit(stub == 0L || local != 0xffffffffL, "ZIP64 offset")
            if (local == 0xffffffffL) {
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
            val localExtra = localHeader.u16(28)
            // Charge the least it can cost before reading it.
            metadata(4L * localExtra)
            if (localExtra > 0) metadata(160L * fields(read(local + stub + 30 + localHeader.u16(26), localExtra)))
            pos += 46 + name + extra + comment
        }
        requireLimit(pos == boundary, "ZIP directory length")
    }

    /** Extra fields each become objects, however small they are. */
    private fun fields(extras: ByteBuffer): Int {
        var i = 0
        var n = 0
        while (i < extras.limit()) {
            n++
            if (i + 4 > extras.limit()) break
            i += 4 + extras.u16(i + 2)
        }
        return n
    }

    private fun ByteBuffer.u16(index: Int) = getShort(index).toInt() and 0xffff
    private fun ByteBuffer.u32(index: Int) = getInt(index).toLong() and 0xffffffffL
}
