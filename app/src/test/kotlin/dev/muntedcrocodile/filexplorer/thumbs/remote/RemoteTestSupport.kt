// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import dev.muntedcrocodile.filexplorer.thumbs.NoThumbnailYet
import dev.muntedcrocodile.filexplorer.thumbs.ThumbLoad
import dev.muntedcrocodile.filexplorer.thumbs.thumbPlan
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Server-side file: serves [data] from any offset; may block reads on [gate] until released or closed. */
internal open class FakeFile(val data: ByteArray) {
    val opens = AtomicInteger()
    val opened = mutableListOf<Long>()
    val streams = mutableListOf<FakeStream>()
    @Volatile var gate: CountDownLatch? = null
    /** When set, each read sleeps this long and returns at most one byte (a dripping server). */
    @Volatile var dripMillis: Long = 0
    /** When set, reads return 0 forever (a broken transport). */
    @Volatile var zeroReads = false
    val reading = CountDownLatch(1)

    @Synchronized
    open fun open(offset: Long): FakeStream {
        opens.incrementAndGet()
        opened += offset
        return FakeStream(this, offset).also { streams += it }
    }
}

internal class FakeStream(private val file: FakeFile, offset: Long) : InputStream() {
    private var pos = offset.toInt()
    @Volatile var closed = false
        private set

    override fun read(): Int {
        val b = ByteArray(1)
        return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        file.reading.countDown()
        file.gate?.let { gate ->
            while (!gate.await(5, TimeUnit.MILLISECONDS)) if (closed) throw IOException("Stream closed")
        }
        if (closed) throw IOException("Stream closed")
        if (len == 0) return 0
        if (file.zeroReads) return 0
        val drip = file.dripMillis
        if (drip > 0) {
            val until = System.nanoTime() + drip * 1_000_000
            while (System.nanoTime() < until) { if (closed) throw IOException("Stream closed"); Thread.sleep(1) }
            if (pos >= file.data.size) return -1
            b[off] = file.data[pos++]
            return 1
        }
        if (pos >= file.data.size) return -1
        val n = minOf(len, file.data.size - pos)
        System.arraycopy(file.data, pos, b, off, n)
        pos += n
        return n
    }

    override fun close() { closed = true }
}

internal fun bytes(n: Int) = ByteArray(n) { (it * 31 + 7).toByte() }

/** Hand-built JPEGs with an EXIF APP1 block. */
internal object Jpeg {
    val THUMB: ByteArray = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + bytes(400) + byteArrayOf(0xFF.toByte(), 0xD9.toByte())

    class Order(val little: Boolean) {
        fun u16(v: Int) = if (little) byteArrayOf(v.toByte(), (v shr 8).toByte()) else byteArrayOf((v shr 8).toByte(), v.toByte())
        fun u32(v: Long) = if (little) u16((v and 0xffff).toInt()) + u16((v shr 16).toInt()) else u16((v shr 16).toInt()) + u16((v and 0xffff).toInt())
        fun entry(tag: Int, type: Int, count: Long, value: Long): ByteArray {
            val v = if (type == 3) u16(value.toInt()) + u16(0) else u32(value)
            return u16(tag) + u16(type) + u32(count) + v
        }
    }

    /**
     * TIFF block: header, IFD0 (orientation) at 8, IFD1 (offset/length) at 26, thumbnail at 56.
     * Overrides corrupt individual offsets.
     */
    fun tiff(
        little: Boolean = true,
        thumb: ByteArray = THUMB,
        withIfd1: Boolean = true,
        orientation: Int = 6,
        ifd0: Long = 8,
        ifd1: Long? = null,
        afterIfd1: Long = 0,
        thumbOffset: Long? = null,
        thumbLength: Long? = null,
        lengthAsShort: Boolean = false,
    ): ByteArray {
        val o = Order(little)
        val out = ByteArrayOutputStream()
        out.write(if (little) byteArrayOf(0x49, 0x49) else byteArrayOf(0x4D, 0x4D))
        out.write(o.u16(42))
        out.write(o.u32(ifd0))
        // IFD0 at 8: one entry, next IFD
        out.write(o.u16(1))
        out.write(o.entry(0x0112, 3, 1, orientation.toLong()))
        out.write(o.u32(if (withIfd1) ifd1 ?: 26 else 0))
        // IFD1 at 26: two entries, next = [afterIfd1]
        out.write(o.u16(2))
        out.write(o.entry(0x0201, 4, 1, thumbOffset ?: 56))
        out.write(if (lengthAsShort) o.entry(0x0202, 3, 1, thumbLength ?: thumb.size.toLong())
            else o.entry(0x0202, 4, 1, thumbLength ?: thumb.size.toLong()))
        out.write(o.u32(afterIfd1))
        check(out.size() == 56)
        out.write(thumb)
        return out.toByteArray()
    }

    fun segment(marker: Int, payload: ByteArray): ByteArray {
        val len = payload.size + 2
        require(len <= 0xFFFF)
        return byteArrayOf(0xFF.toByte(), marker.toByte(), (len shr 8).toByte(), len.toByte()) + payload
    }

    /** SOI, optional APP2 padding of [padding] payload bytes, APP1 Exif, then a fake scan. */
    fun file(tiff: ByteArray = tiff(), padding: Int = 0, tail: Int = 1000): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        if (padding > 0) out.write(segment(0xE2, ByteArray(padding)))
        out.write(segment(0xE1, "Exif".toByteArray() + byteArrayOf(0, 0) + tiff))
        out.write(segment(0xDB, ByteArray(64)))
        out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0, 2))
        out.write(bytes(tail))
        out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        return out.toByteArray()
    }
}

/** A job bound to these connections. */
internal fun jobOn(vararg connections: String, status: JobStatus = JobStatus.RUNNING) = JobSnapshot(
    "j-$status-${connections.joinToString()}", "ops.transfer", "Copy", status,
    remoteBindings = connections.map { Location.Remote(it, "/x", it, "f-$it") },
)

/** As a tile asks: null for an icon, also when no session was usable. */
internal suspend fun <B : Any> RemoteThumbFetcher<B>.fetch(entry: Entry, px: Int): B? = try {
    (thumbPlan(entry, px) as? ThumbLoad)?.let { fetch(it) }
} catch (e: NoThumbnailYet) {
    null
}
