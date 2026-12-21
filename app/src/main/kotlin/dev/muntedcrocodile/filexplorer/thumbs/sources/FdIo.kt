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

/** Descriptor-level helpers: open-time type checks and bounded, cancellable reads. */
object FdIo {
    /** Upper bound on waiting for a slow provider pipe while reading a text head. */
    private const val HEAD_DEADLINE_MS = 10_000L
    private const val POLL_SLICE_MS = 250

    /**
     * Opens [path] read-only with O_NONBLOCK (a FIFO or device cannot block the open),
     * O_CLOEXEC and O_NOFOLLOW (a final-component symlink fails), then requires `fstat` to
     * report a regular file. Returns null for anything else.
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
        if (!isRegular(fd)) { closeQuietly(fd); return@LocalFiles null }
        FdFile(fd) { closeQuietly(fd) }
    }

    /** True when [fd] is a regular file (fstat). */
    fun isRegular(fd: FileDescriptor): Boolean = try {
        OsConstants.S_ISREG(Os.fstat(fd).st_mode)
    } catch (e: ErrnoException) {
        throw IOException("Cannot stat descriptor: ${e.message}", e)
    }

    /** True for byte streams a provider may hand out instead of a file (pipes, socket pairs). */
    fun isStream(fd: FileDescriptor): Boolean = try {
        val mode = Os.fstat(fd).st_mode
        OsConstants.S_ISFIFO(mode) || OsConstants.S_ISSOCK(mode)
    } catch (e: ErrnoException) {
        throw IOException("Cannot stat descriptor: ${e.message}", e)
    }

    /**
     * Reads at most [max] bytes from [fd]'s current position. Non-blocking: on EAGAIN it polls
     * in short slices, honours thread interruption (coroutine cancellation via runInterruptible)
     * and gives up after a fixed deadline, so a stalled pipe cannot pin a worker.
     */
    fun readHead(fd: FileDescriptor, max: Int): ByteArray {
        if (!setNonBlocking(fd) && !isRegular(fd)) throw IOException("Cannot make the stream non-blocking")
        val deadline = System.nanoTime() + HEAD_DEADLINE_MS * 1_000_000
        return TextHead.readBounded(max) { buf, off, len ->
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Cancelled")
            try {
                val n = Os.read(fd, buf, off, len)
                if (n == 0) -1 else n
            } catch (e: ErrnoException) {
                when (e.errno) {
                    OsConstants.EAGAIN -> {
                        if (System.nanoTime() > deadline) throw IOException("Timed out reading the file head")
                        val p = StructPollfd().apply { this.fd = fd; events = OsConstants.POLLIN.toShort() }
                        try { Os.poll(arrayOf(p), POLL_SLICE_MS) } catch (_: ErrnoException) { }
                        0
                    }
                    OsConstants.EINTR -> 0
                    else -> throw IOException("Read failed: ${e.message}", e)
                }
            }
        }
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

/** [OpenedFile] over a raw descriptor, closed by [onClose]. */
internal class FdFile(override val fd: FileDescriptor, private val onClose: () -> Unit) : OpenedFile {
    private var closed = false
    override fun readHead(max: Int): ByteArray = FdIo.readHead(fd, max)
    override fun close() { if (!closed) { closed = true; onClose() } }
}
