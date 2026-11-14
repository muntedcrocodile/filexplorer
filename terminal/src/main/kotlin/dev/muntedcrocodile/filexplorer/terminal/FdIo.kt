// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants.EAGAIN
import android.system.OsConstants.EINTR
import android.system.OsConstants.F_GETFL
import android.system.OsConstants.F_SETFL
import android.system.OsConstants.FD_CLOEXEC
import android.system.OsConstants.F_SETFD
import android.system.OsConstants.O_NONBLOCK
import android.system.OsConstants.POLLERR
import android.system.OsConstants.POLLHUP
import android.system.OsConstants.POLLIN
import android.system.OsConstants.POLLNVAL
import android.system.OsConstants.POLLOUT
import android.system.StructPollfd
import java.io.FileDescriptor
import java.io.IOException

/**
 * Takes ownership of a raw descriptor number returned by JNI and makes it non-blocking.
 * Keep the returned object reachable for the descriptor's whole lifetime (it closes the
 * descriptor when finalized) and close it with [closeQuietly].
 */
internal fun adoptFd(fd: Int): ParcelFileDescriptor =
    ParcelFileDescriptor.adoptFd(fd).also { setNonBlocking(it.fileDescriptor) }

internal fun closeQuietly(pfd: ParcelFileDescriptor?) {
    try { pfd?.close() } catch (_: IOException) {}
}

internal fun setNonBlocking(fd: FileDescriptor) {
    val flags = Os.fcntlInt(fd, F_GETFL, 0)
    Os.fcntlInt(fd, F_SETFL, flags or O_NONBLOCK)
}

internal fun closeQuietly(fd: FileDescriptor?) {
    if (fd == null || !fd.valid()) return
    try { Os.close(fd) } catch (_: ErrnoException) {}
}

/**
 * A self-pipe used to wake threads blocked in [poll]. Blocking syscalls on PTYs and pipes
 * are not reliably interrupted by closing the descriptor, so every blocking wait in the
 * terminal I/O polls this as well and the descriptors are closed only after the threads
 * using them have finished.
 */
internal class Wakeup {
    private val pipe: Array<out FileDescriptor> = Os.pipe().onEach {
        Os.fcntlInt(it, F_SETFD, FD_CLOEXEC)
        setNonBlocking(it)
    }
    @Volatile var woken = false
        private set

    val readFd: FileDescriptor get() = pipe[0]

    fun wake() {
        woken = true
        try { Os.write(pipe[1], byteArrayOf(1), 0, 1) } catch (_: ErrnoException) {}
    }

    fun close() { closeQuietly(pipe[0]); closeQuietly(pipe[1]) }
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
        if (r and events != 0) return Ready.FD
        if (r and (POLLHUP or POLLERR or POLLNVAL) != 0) return Ready.HANGUP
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
                    return -1 // EIO: the slave side is gone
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
            return false
        }
    }
    return true
}
