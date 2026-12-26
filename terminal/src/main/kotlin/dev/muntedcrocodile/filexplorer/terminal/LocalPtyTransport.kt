// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * The lifecycle worker owns every fd until its last user has stopped.
 *
 * With a [requestFile] the shell finds the newest directory request there instead of in the pipe on
 * its fd 3. The file belongs to this transport, which deletes it at the end.
 */
open class LocalPtyTransport(
    private val executable: String,
    private val argv: List<String>,
    private val environment: List<String>,
    private val cwd: String,
    private val withSideChannel: Boolean = false,
    private val requestFile: File? = null,
    private val onReport: (ShellProtocol.Message) -> Unit = {},
    private val onSyncLost: () -> Unit = {},
    private val onRequestFailed: (Long) -> Unit = {},
    private val onInputRejected: () -> Unit = {},
) : TerminalTransport {
    private val lock = Object()
    private val queue = PtyInputQueue()
    private val started = AtomicBoolean()
    private var stopped = false
    private var wake: Wakeup? = null
    private val waker = RequestWaker { pid ->
        // Ignored by every program without a handler for it, so a late one after "exec" is harmless.
        try { Os.kill(pid, OsConstants.SIGURG) } catch (_: ErrnoException) { }
    }
    private var width = 0
    private var height = 0

    @Volatile var startupFailure: String? = null
        private set

    @Volatile var ioFailure: IOException? = null
        private set

    private fun fail(error: IOException) = synchronized(lock) {
        if (!stopped) {
            ioFailure = error
            close()
        }
    }

    override fun start(cols: Int, rows: Int, onOutput: (ByteArray, Int) -> Unit, onExit: (Int) -> Unit) {
        startWorker(cols, rows, onExit) { runShell(cols, rows, onOutput) }
    }

    internal fun startWorker(cols: Int, rows: Int, onExit: (Int) -> Unit, run: () -> Int) {
        check(started.compareAndSet(false, true))
        resize(cols, rows)
        thread(name = "FXTerminal-pty", isDaemon = true) {
            var code = -1
            try {
                code = run()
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
            if (stopped) return -1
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
        var reaper: Thread? = null
        var waking: Thread? = null
        try {
            try {
                // No other thread may reap the guardian during the handshake.
                Pty.awaitExec(fds[4], cancel.number, 5000, fds[1])
            } finally {
                Pty.close(fds[4])
            }
            reaper = thread(name = "FXTerminal-pty-wait", isDaemon = true) {
                code = Pty.waitFor(fds[1])
                synchronized(lock) {
                    stopped = true
                    lock.notifyAll()
                }
            }
            reader = thread(name = "FXTerminal-pty-read", isDaemon = true) {
                runIo { readLoop(pty, cancel, output) }
            }
            if (requests != null) waking = thread(name = "FXTerminal-sync-wake", isDaemon = true) { waker.run() }
            if (reports != null) sync = thread(name = "FXTerminal-sync-read", isDaemon = true) {
                val decoder = ShellProtocol.Decoder()
                try {
                    readLoop(reports, cancel) { data, n ->
                        for (message in decoder.feed(data, 0, n)) {
                            waker.handle(message)
                            onReport(message)
                        }
                    }
                } catch (_: IOException) {
                    // Losing the optional report pipe only disables sync.
                } finally {
                    waker.close()
                    if (!cancel.woken) onSyncLost()
                }
            }
            resizeLoop(cols, rows, onReady = {
                writer = thread(name = "FXTerminal-pty-write", isDaemon = true) {
                    writeLoop { next ->
                        val data = next.data
                        if (next.requestId == null) {
                            pollWriteFully(pty.fileDescriptor, data, 0, data.size, cancel).also { waker.inputSent() }
                        } else {
                            // First, because the shell may read it at once if it was already being woken.
                            waker.requested(next.requestId)
                            val sent = try {
                                if (requestFile != null) publish(requestFile, data)
                                else requests != null && Os.write(requests.fileDescriptor, data, 0, data.size) == data.size
                            } catch (_: ErrnoException) { false } catch (_: IOException) { false }
                            if (!sent) {
                                waker.dropped(next.requestId)
                                onRequestFailed(next.requestId)
                            }
                            true
                        }
                    }
                }
            }) { w, h -> Pty.resize(pty.fd, h, w) }
            if (!cancel.woken) reader.join(1000) // drain final output on natural exit
        } finally {
            close()
            reader?.join()
            writer?.join()
            sync?.join()
            waker.close()
            waking?.join()
            closeQuietly(pty)
            closeQuietly(requests)
            closeQuietly(reports)
            requestFile?.delete()
            if (reaper == null) Pty.waitFor(fds[1]) else reaper.join()
        }
        return code
    }

    /** Renames a finished file into place, so that the shell never sees half a request. */
    private fun publish(file: File, record: ByteArray): Boolean {
        val next = File(file.path + ".new")
        next.writeBytes(record)
        return next.renameTo(file)
    }

    internal fun runIo(operation: () -> Unit) {
        try { operation() } catch (e: IOException) { fail(e) }
    }

    internal fun writeLoop(send: (PtyInputQueue.Entry) -> Boolean) = runIo {
        try {
            while (true) {
                val next = queue.take() ?: break
                if (!send(next)) break
            }
        } finally {
            queue.close()
        }
    }

    internal fun resizeLoop(
        cols: Int, rows: Int, onReady: () -> Unit = {}, applySize: (Int, Int) -> Unit,
    ) {
        // The lifecycle worker owns the fd and coalesces layout changes.
        // Never hold the cancellation lock across the ioctl.
        var appliedWidth = cols
        var appliedHeight = rows
        var ready = false
        while (true) {
            val size = synchronized(lock) {
                while (!stopped && width == appliedWidth && height == appliedHeight) {
                    // Hand off to the writer only after every startup resize,
                    // including ones requested during an earlier ioctl.
                    if (!ready) {
                        ready = true
                        onReady()
                    } else lock.wait()
                }
                if (stopped) null else width to height
            } ?: break
            appliedWidth = size.first
            appliedHeight = size.second
            applySize(appliedWidth, appliedHeight)
        }
    }

    private fun readLoop(fd: ParcelFileDescriptor, cancel: Wakeup, consume: (ByteArray, Int) -> Unit) {
        val data = ByteArray(8192)
        while (!cancel.woken) {
            val n = pollRead(fd.fileDescriptor, data, cancel)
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
            if (cols <= 0 || rows <= 0 || stopped) return
            width = cols
            height = rows
            lock.notifyAll()
        }
    }

    override fun close() {
        synchronized(lock) {
            stopped = true
            lock.notifyAll()
            queue.close()
            wake?.wake()
        }
    }
}
