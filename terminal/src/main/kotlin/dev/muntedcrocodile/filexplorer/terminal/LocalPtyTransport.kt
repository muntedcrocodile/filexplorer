// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs a local program on a real PTY (see [Pty]).
 *
 * Threads: one reader (PTY output), one writer (queued input, so the UI never blocks on a
 * full PTY buffer), one waiter (process exit). The PTY master is closed only after the
 * reader and writer have stopped, so a descriptor number can never be reused under them.
 *
 * When [withSideChannel] is set, [sideChannel] becomes available after [start]: a pair of
 * pipes connected to fds 3 (app->shell) and 4 (shell->app) of the child.
 */
class LocalPtyTransport(
    private val executable: String,
    private val argv: List<String>,
    private val environment: List<String>,
    private val cwd: String,
    private val withSideChannel: Boolean = false,
) : TerminalTransport {

    @Volatile var pid: Int = -1
        private set
    @Volatile var sideChannel: SideChannel? = null
        private set

    private var master: ParcelFileDescriptor? = null
    private val wakeup = Wakeup()
    private val queue = LinkedBlockingQueue<ByteArray>()
    private val started = AtomicBoolean()
    private val closing = AtomicBoolean()
    @Volatile private var exited = false
    private var reader: Thread? = null
    private var writer: Thread? = null

    override fun start(cols: Int, rows: Int, onOutput: (ByteArray, Int) -> Unit, onExit: (Int) -> Unit) {
        check(started.compareAndSet(false, true)) { "already started" }
        val fds = try {
            Pty.spawn(executable, argv.toTypedArray(), environment.toTypedArray(), cwd, rows, cols, withSideChannel)
        } catch (e: IOException) {
            Log.e(TAG, "PTY spawn failed: ${e.message}")
            exited = true
            wakeup.close()
            onExit(-1)
            return
        }
        val masterPfd = adoptFd(fds[0])
        master = masterPfd
        pid = fds[1]
        if (fds[2] >= 0 && fds[3] >= 0) sideChannel = SideChannel(adoptFd(fds[2]), adoptFd(fds[3]))
        val fd = masterPfd.fileDescriptor

        reader = Thread({
            val buffer = ByteArray(8192)
            while (true) {
                val n = pollRead(fd, buffer, wakeup)
                if (n < 0) break
                onOutput(buffer, n)
            }
        }, "FXTerminal-pty-read").apply { isDaemon = true; start() }

        writer = Thread({
            while (true) {
                val chunk = try { queue.take() } catch (_: InterruptedException) { break }
                if (chunk === POISON || wakeup.woken) break
                if (!pollWriteFully(fd, chunk, 0, chunk.size, wakeup)) {
                    if (!wakeup.woken) Log.w(TAG, "PTY input dropped: peer gone")
                    break
                }
            }
            queue.clear()
        }, "FXTerminal-pty-write").apply { isDaemon = true; start() }

        Thread({
            val code = Pty.waitFor(pid)
            exited = true
            // Let the reader drain what the shell wrote before exiting. Background jobs that
            // still hold the terminal open must not delay the exit report indefinitely.
            reader?.join(READER_DRAIN_MS)
            wakeup.wake()
            queue.offer(POISON)
            reader?.join()
            writer?.join()
            closeQuietly(master)
            sideChannel?.close()
            wakeup.close()
            onExit(code)
        }, "FXTerminal-pty-wait").apply { isDaemon = true; start() }
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (length <= 0 || exited || closing.get() || !started.get()) return
        queue.offer(bytes.copyOfRange(offset, offset + length))
    }

    override fun resize(cols: Int, rows: Int) {
        val fd = master ?: return
        if (exited || cols <= 0 || rows <= 0) return
        try { Pty.resize(fd.fd, rows, cols) } catch (_: IllegalStateException) { /* closed */ }
    }

    override fun close() {
        if (!started.get() || !closing.compareAndSet(false, true)) return
        val p = pid
        if (p <= 0 || exited) return
        queue.offer(POISON)
        Pty.hangup(p)
        // Escalate if the shell ignores SIGHUP; the waiter reports the exit either way.
        Thread({
            try { TimeUnit.MILLISECONDS.sleep(KILL_GRACE_MS) } catch (_: InterruptedException) {}
            if (!exited) {
                Log.w(TAG, "shell ignored SIGHUP; sending SIGKILL")
                Pty.signalGroup(p, Pty.SIGKILL)
            }
        }, "FXTerminal-pty-kill").apply { isDaemon = true; start() }
    }

    /**
     * The shell-integration side channel. [read] is for a single reader thread, [write]
     * may be called from any thread. Both end once [close] is called or the peer is gone.
     */
    class SideChannel internal constructor(
        private val toShell: ParcelFileDescriptor,
        private val fromShell: ParcelFileDescriptor,
    ) {
        private val wake = Wakeup()
        private val lock = Any()
        private val writeLock = Any()
        private var users = 0
        @Volatile private var closed = false

        private fun <T> using(closedValue: T, block: () -> T): T {
            synchronized(lock) { if (closed) return closedValue; users++ }
            try {
                return block()
            } finally {
                synchronized(lock) { users--; if (closed && users == 0) release() }
            }
        }

        /** Blocking read; -1 at EOF or after [close]. */
        fun read(buffer: ByteArray): Int = using(-1) { pollRead(fromShell.fileDescriptor, buffer, wake) }

        /** Writes a whole record; false if the channel is closed or the shell stopped reading. */
        fun write(bytes: ByteArray): Boolean = using(false) {
            synchronized(writeLock) { pollWriteFully(toShell.fileDescriptor, bytes, 0, bytes.size, wake) }
        }

        fun close() {
            wake.wake() // first, so blocked users return and can release
            synchronized(lock) {
                if (closed) return
                closed = true
                if (users == 0) release()
            }
        }

        private fun release() {
            closeQuietly(toShell)
            closeQuietly(fromShell)
            wake.close()
        }
    }

    private companion object {
        const val TAG = "FXTerminal"
        const val READER_DRAIN_MS = 1000L
        const val KILL_GRACE_MS = 3000L
        val POISON = ByteArray(0)
    }
}
