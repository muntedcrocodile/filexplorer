// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants.EAGAIN
import android.system.OsConstants.EINTR
import android.system.OsConstants.EIO
import android.system.OsConstants.POLLERR
import android.system.OsConstants.POLLHUP
import android.system.OsConstants.POLLIN
import android.system.OsConstants.POLLNVAL
import android.system.OsConstants.POLLOUT
import android.system.StructPollfd
import java.io.FileDescriptor
import java.io.IOException

internal fun closeQuietly(pfd: ParcelFileDescriptor?) {
    try { pfd?.close() } catch (_: IOException) {}
}

/** A single, persistent cancellation event for the supervisor and all pollers. */
internal class Wakeup {
    private val pipe = Pty.wakeup().map { ParcelFileDescriptor.adoptFd(it) }
    @Volatile var woken = false
        private set

    val readFd: FileDescriptor get() = pipe[0].fileDescriptor
    val number: Int get() = pipe[0].fd

    fun wake() {
        if (woken) return
        woken = true
        // Signal immediately even if a concurrent fork still has a copy
        // of the writer while it is closing inherited descriptors.
        try { Os.write(pipe[1].fileDescriptor, byteArrayOf(1), 0, 1) } catch (_: ErrnoException) {}
        closeQuietly(pipe[1])
    }

    fun close() { wake(); closeQuietly(pipe[0]) }
}

/** Result of [awaitFd]. */
internal enum class Ready { FD, HANGUP, WOKEN }

/** Blocks until [fd] has [events] (POLLIN/POLLOUT), hangs up, or [wakeup] fires. */
internal fun awaitFd(fd: FileDescriptor, events: Int, wakeup: Wakeup): Ready {
    if (wakeup.woken) return Ready.WOKEN
    val target = StructPollfd().apply { this.fd = fd; this.events = events.toShort() }
    val wake = StructPollfd().apply { this.fd = wakeup.readFd; this.events = POLLIN.toShort() }
    while (true) {
        try {
            Os.poll(arrayOf(target, wake), -1)
        } catch (e: ErrnoException) {
            if (e.errno == EINTR) continue
            throw IOException("poll", e)
        }
        if (wakeup.woken || wake.revents.toInt() != 0) return Ready.WOKEN
        val r = target.revents.toInt()
        if (r and POLLNVAL != 0) throw IOException("invalid terminal descriptor")
        if (r and events != 0) return Ready.FD
        if (r and POLLHUP != 0) return Ready.HANGUP
        if (r and POLLERR != 0) throw IOException("terminal poll error")
    }
}

/** Reads available bytes; returns -1 at EOF/hang-up/wake-up. */
internal fun pollRead(fd: FileDescriptor, buffer: ByteArray, wakeup: Wakeup): Int {
    while (true) {
        when (awaitFd(fd, POLLIN, wakeup)) {
            Ready.WOKEN -> return -1
            Ready.FD, Ready.HANGUP -> {
                try {
                    val n = Os.read(fd, buffer, 0, buffer.size)
                    return if (n <= 0) -1 else n
                } catch (e: ErrnoException) {
                    if (e.errno == EAGAIN || e.errno == EINTR) continue
                    if (e.errno == EIO) return -1 // PTY slave closed
                    throw IOException("terminal read", e)
                }
            }
        }
    }
}

/** Writes everything unless woken or the peer is gone; returns false if not fully written. */
internal fun pollWriteFully(fd: FileDescriptor, bytes: ByteArray, offset: Int, length: Int, wakeup: Wakeup): Boolean {
    var off = offset
    val end = offset + length
    while (off < end) {
        if (awaitFd(fd, POLLOUT, wakeup) != Ready.FD) return false
        try {
            off += Os.write(fd, bytes, off, end - off)
        } catch (e: ErrnoException) {
            if (e.errno == EAGAIN || e.errno == EINTR) continue
            if (e.errno == EIO) return false // PTY slave closed
            throw IOException("terminal write", e)
        }
    }
    return true
}
