// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.Closeable
import java.io.FileDescriptor
import java.io.IOException
import java.io.InterruptedIOException

/** A descriptor opened for one thumbnail decode. Decoders use [fd]; nothing re-opens by path. */
interface OpenedFile : Closeable {
    val fd: FileDescriptor

    /** Reads at most [max] (≤ [TextHead.MAX_BYTES]) bytes from the start of the file. */
    fun readHead(max: Int = TextHead.MAX_BYTES): ByteArray
}

/** Opens local paths for thumbnails. Returns null when the path is not (or no longer) a regular file. */
fun interface LocalFiles {
    fun openRegular(path: String): OpenedFile?
}

/**
 * One step of a non-blocking, bounded-in-time read. [readOnce] returns a byte count, -1 at end
 * of input, or 0 when nothing is available yet; [read] then waits in [sliceMs] slices through
 * [awaitReadable] until data arrives, [cancelled] turns true or [deadlineNanos] (per [clock])
 * passes. Pure so the loop is JVM-testable; [FdIo] binds it to a descriptor.
 */
class PollingReader(
    private val deadlineNanos: Long,
    private val clock: () -> Long,
    private val cancelled: () -> Boolean,
    private val readOnce: (buf: ByteArray, off: Int, len: Int) -> Int,
    private val awaitReadable: (timeoutMs: Int) -> Unit,
    private val sliceMs: Int = 250,
) {
    /** A byte count or -1 at end of input; never 0. Throws [InterruptedIOException] when cancelled or timed out. */
    fun read(buf: ByteArray, off: Int, len: Int): Int {
        while (true) {
            if (cancelled()) throw InterruptedIOException("Cancelled")
            // Checked on every step: a provider trickling bytes cannot stretch the read either.
            if (clock() - deadlineNanos > 0) throw InterruptedIOException("Timed out reading from the provider")
            val n = readOnce(buf, off, len)
            if (n != 0) return n
            awaitReadable(sliceMs)
        }
    }
}

/** Descriptor-level helpers: open-time type checks and bounded, cancellable reads. */
object FdIo {
    /** Upper bound on one read of a text head or a provider thumbnail stream. */
    const val READ_DEADLINE_MS = 10_000L

    /**
     * Opens [path] read-only with O_NONBLOCK (a FIFO or device cannot block the open),
     * O_CLOEXEC and O_NOFOLLOW, then requires `fstat` to report a regular file. Returns null
     * for anything else. O_NOFOLLOW guards the final component only: a directory above the
     * file swapped for a symlink can still redirect the open, but the fstat gate still holds
     * (only a regular file is ever read, never a FIFO or device).
     */
    val local: LocalFiles = LocalFiles { path ->
        // Cheap pre-check so obvious non-regular files are never opened; the fstat below is the real gate.
        val pre = try { Os.lstat(path) } catch (e: ErrnoException) { throw IOException("Cannot stat: ${e.message}", e) }
        if (!OsConstants.S_ISREG(pre.st_mode)) return@LocalFiles null
        val flags = OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW
        val fd = try {
            Os.open(path, flags, 0)
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.ELOOP) return@LocalFiles null // swapped for a symlink
            throw IOException("Cannot open: ${e.message}", e)
        }
        regularOnly(FdFile(fd) { closeQuietly(fd) })
    }

    /** [file] when it is a regular file, else null with [file] closed. */
    fun regularOnly(file: OpenedFile): OpenedFile? {
        if (closingOnFailure(file) { isRegular(file.fd) }) return file
        file.close()
        return null
    }

    /** True when [fd] is a regular file (fstat). */
    fun isRegular(fd: FileDescriptor): Boolean = OsConstants.S_ISREG(mode(fd))

    /** True for byte streams a provider may hand out instead of a file (pipes, socket pairs). */
    fun isStream(fd: FileDescriptor): Boolean = mode(fd).let { OsConstants.S_ISFIFO(it) || OsConstants.S_ISSOCK(it) }

    private fun mode(fd: FileDescriptor): Int = try {
        Os.fstat(fd).st_mode
    } catch (e: ErrnoException) {
        throw IOException("Cannot stat descriptor: ${e.message}", e)
    }

    /** At most [max] (≤ [TextHead.MAX_BYTES]) bytes from [fd]'s current position; see [readUpTo]. */
    fun readHead(fd: FileDescriptor, max: Int, cancelled: () -> Boolean = { false }): ByteArray {
        require(max in 0..TextHead.MAX_BYTES) { "Head reads are capped at ${TextHead.MAX_BYTES} bytes" }
        return readUpTo(fd, max, cancelled)
    }

    /**
     * Reads at most [max] bytes from [fd]'s current position. Non-blocking: on EAGAIN it polls
     * in short slices, stops on thread interruption (coroutine cancellation via
     * runInterruptible) or [cancelled], and gives up after [READ_DEADLINE_MS], so a stalled
     * pipe cannot pin a worker. A descriptor that ignores O_NONBLOCK (an appfuse proxy) can still
     * block inside one read; callers keep such loads off shared limiters.
     */
    fun readUpTo(fd: FileDescriptor, max: Int, cancelled: () -> Boolean = { false }): ByteArray {
        if (!setNonBlocking(fd) && !isRegular(fd)) throw IOException("Cannot make the stream non-blocking")
        val reader = PollingReader(
            deadlineNanos = System.nanoTime() + READ_DEADLINE_MS * 1_000_000,
            clock = System::nanoTime,
            cancelled = { Thread.currentThread().isInterrupted || cancelled() },
            readOnce = { buf, off, len -> readOnce(fd, buf, off, len) },
            awaitReadable = { ms -> poll(fd, ms) },
        )
        return Bounded.readUpTo(max, reader::read)
    }

    private fun readOnce(fd: FileDescriptor, buf: ByteArray, off: Int, len: Int): Int = try {
        val n = Os.read(fd, buf, off, len)
        if (n == 0) -1 else n
    } catch (e: ErrnoException) {
        when (e.errno) {
            OsConstants.EAGAIN, OsConstants.EINTR -> 0
            else -> throw IOException("Read failed: ${e.message}", e)
        }
    }

    private fun poll(fd: FileDescriptor, ms: Int) {
        val p = StructPollfd().apply { this.fd = fd; events = OsConstants.POLLIN.toShort() }
        try { Os.poll(arrayOf(p), ms) } catch (_: ErrnoException) { }
    }

    private fun setNonBlocking(fd: FileDescriptor): Boolean = try {
        val fl = Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
        if (fl and OsConstants.O_NONBLOCK == 0) Os.fcntlInt(fd, OsConstants.F_SETFL, fl or OsConstants.O_NONBLOCK)
        true
    } catch (_: ErrnoException) {
        false
    }

    internal fun closeQuietly(fd: FileDescriptor) {
        try { Os.close(fd) } catch (_: ErrnoException) { }
    }
}

/** Pure bounded read loop shared by text heads and provider thumbnail streams. */
object Bounded {
    private const val INITIAL_CHUNK = 64 * 1024

    /**
     * Reads at most [max] bytes. [read] fills `buf[off, off+len)` and returns the count,
     * -1 at end of input, or 0 when nothing is available yet (the caller's reader waits).
     * [read] is never asked for more than the remaining budget; the buffer grows as data
     * arrives, so a large [max] costs nothing for a short stream.
     */
    fun readUpTo(max: Int, read: (buf: ByteArray, off: Int, len: Int) -> Int): ByteArray {
        require(max >= 0) { "max must not be negative" }
        var buf = ByteArray(minOf(max, INITIAL_CHUNK))
        var total = 0
        while (total < max) {
            if (total == buf.size) buf = buf.copyOf(minOf(max.toLong(), buf.size * 2L).toInt())
            val n = read(buf, total, buf.size - total)
            if (n < 0) break
            check(n <= buf.size - total) { "Reader returned more than requested" }
            total += n
        }
        return if (total == buf.size) buf else buf.copyOf(total)
    }
}

/** [OpenedFile] over a raw descriptor, closed by [onClose]. */
internal class FdFile(override val fd: FileDescriptor, private val onClose: () -> Unit) : OpenedFile {
    private var closed = false
    override fun readHead(max: Int): ByteArray = FdIo.readHead(fd, max)
    override fun close() { if (!closed) { closed = true; onClose() } }
}
