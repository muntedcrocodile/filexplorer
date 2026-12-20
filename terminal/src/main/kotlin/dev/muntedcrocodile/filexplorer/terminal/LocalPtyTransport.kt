// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** The lifecycle worker owns every fd until its last user has stopped. */
class LocalPtyTransport(
    private val executable: String,
    private val argv: List<String>,
    private val environment: List<String>,
    private val cwd: String,
    private val withSideChannel: Boolean = false,
    private val onReport: (ShellProtocol.Message) -> Unit = {},
    private val onSyncLost: () -> Unit = {},
    private val onRequestFailed: (Long) -> Unit = {},
    private val onInputRejected: () -> Unit = {},
) : TerminalTransport {
    private val lock = Any()
    private val queue = PtyInputQueue()
    private val started = AtomicBoolean()
    private val stop = CountDownLatch(1)
    private var wake: Wakeup? = null
    private var master: ParcelFileDescriptor? = null
    private var width = 0
    private var height = 0

    @Volatile var startupFailure: String? = null
        private set

    override fun start(cols: Int, rows: Int, onOutput: (ByteArray, Int) -> Unit, onExit: (Int) -> Unit) {
        check(started.compareAndSet(false, true))
        resize(cols, rows)
        thread(name = "FXTerminal-pty", isDaemon = true) {
            var code = -1
            try {
                code = runShell(cols, rows, onOutput)
            } catch (e: IOException) {
                startupFailure = e.message
            } finally {
                close()
                synchronized(lock) {
                    wake?.close()
                    wake = null
                }
                onExit(code)
            }
        }
    }

    private fun runShell(cols: Int, rows: Int, output: (ByteArray, Int) -> Unit): Int {
        val cancel = synchronized(lock) {
            if (stop.count == 0L) return -1
            Wakeup().also { wake = it }
        }
        val fds = Pty.spawn(executable, argv.toTypedArray(), environment.toTypedArray(), cwd,
            rows, cols, withSideChannel, cancel.number)
        val pty = ParcelFileDescriptor.adoptFd(fds[0])
        val requests = if (withSideChannel) ParcelFileDescriptor.adoptFd(fds[2]) else null
        val reports = if (withSideChannel) ParcelFileDescriptor.adoptFd(fds[3]) else null
        var code = -1
        var reader: Thread? = null
        var writer: Thread? = null
        var sync: Thread? = null
        // Only the reaper waits by PID. It can outlive a failed bootstrap if
        // a vendor kernel syscall cannot return.
        val reaper = thread(name = "FXTerminal-pty-wait", isDaemon = true) {
            code = Pty.waitFor(fds[1])
            stop.countDown()
        }
        try {
            try {
                Pty.awaitExec(fds[4], cancel.number, 5000)
            } finally {
                Pty.close(fds[4])
            }
            synchronized(lock) {
                master = pty
                if (!cancel.woken && (width != cols || height != rows)) Pty.resize(pty.fd, height, width)
            }
            reader = thread(name = "FXTerminal-pty-read", isDaemon = true) {
                readLoop(pty, cancel, output)
            }
            if (reports != null) sync = thread(name = "FXTerminal-sync-read", isDaemon = true) {
                val decoder = ShellProtocol.Decoder()
                try {
                    readLoop(reports, cancel) { data, n -> decoder.feed(data, 0, n).forEach(onReport) }
                } finally {
                    if (!cancel.woken) onSyncLost()
                }
            }
            writer = thread(name = "FXTerminal-pty-write", isDaemon = true) {
                try {
                    while (!cancel.woken) {
                        val next = queue.take() ?: break
                        val data = next.data
                        if (next.requestId != null) {
                            val sent = try {
                                requests != null && Os.write(requests.fileDescriptor, data, 0, data.size) == data.size
                            } catch (_: ErrnoException) { false }
                            if (!sent) onRequestFailed(next.requestId)
                        } else if (!pollWriteFully(pty.fileDescriptor, data, 0, data.size, cancel)) break
                    }
                } catch (_: IOException) {
                    // A broken poll must not strand the shell with no input.
                    close()
                } finally {
                    queue.close()
                }
            }
            stop.await()
            if (!cancel.woken) reader.join(1000) // drain final output on natural exit
        } finally {
            close()
            reader?.join()
            writer?.join()
            sync?.join()
            synchronized(lock) {
                master = null
                closeQuietly(pty)
            }
            closeQuietly(requests)
            closeQuietly(reports)
        }
        reaper.join()
        return code
    }

    private fun readLoop(fd: ParcelFileDescriptor, cancel: Wakeup, consume: (ByteArray, Int) -> Unit) {
        val data = ByteArray(8192)
        while (!cancel.woken) {
            val n = try { pollRead(fd.fileDescriptor, data, cancel) } catch (_: IOException) { return }
            if (n < 0) return
            consume(data, n)
        }
    }

    fun requestCd(id: Long, path: String): Boolean =
        withSideChannel && queue.request(id, ShellProtocol.encodeCd(id, path))

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (length > 0 && started.get() && !queue.input(bytes, offset, length)) onInputRejected()
    }

    override fun resize(cols: Int, rows: Int) {
        synchronized(lock) {
            if (cols <= 0 || rows <= 0 || stop.count == 0L) return
            width = cols
            height = rows
            master?.let { Pty.resize(it.fd, rows, cols) }
        }
    }

    override fun close() {
        synchronized(lock) {
            stop.countDown()
            queue.close()
            wake?.wake()
        }
    }
}
