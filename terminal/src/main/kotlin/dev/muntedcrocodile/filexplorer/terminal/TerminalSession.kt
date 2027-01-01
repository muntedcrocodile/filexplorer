// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.restoreScrollback
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A terminal screen (emulator + scrollback) connected to a [TerminalTransport].
 *
 * Threading: the emulator is confined to the main thread. Transport output is buffered by
 * the transport's reader thread (with back-pressure) and fed into the emulator on the main
 * thread, which is also where rendering and key encoding read emulator state, so no lock
 * is needed. All public methods must be called on the main thread; listeners are invoked
 * on the main thread.
 *
 * The same session can be re-attached to a new transport after the previous one exited
 * (shell restart) so the screen, scrollback and any views stay in place.
 */
class TerminalSession(columns: Int = 80, rows: Int = 24, private val transcriptRows: Int = DEFAULT_TRANSCRIPT_ROWS) {

    interface Listener {
        /** Emulator content changed; redraw. */
        fun onScreenUpdated() {}
        fun onTitleChanged(title: String?) {}
        fun onBell() {}
        /** A program asked (OSC 52) to put [text] on the clipboard. */
        fun onCopyToClipboard(text: String) {}
        fun onStarted() {}
        /** [emulator] failed and was replaced while the program keeps running. */
        fun onEmulatorReplaced() {}
        fun onExit(code: Int) {}
    }

    private val main by lazy { Handler(Looper.getMainLooper()) }
    /** Queues work on the main thread. Unit tests replace this and [clock]: a plain JVM has no main looper. */
    internal var post: (Runnable) -> Unit = { main.post(it) }
    internal var clock: () -> Long = { SystemClock.uptimeMillis() }
    private val listeners = CopyOnWriteArrayList<Listener>()
    private var program: Program? = null

    /** Exit status of the last transport, or null while one is running / before the first start. */
    var exitCode: Int? = null
        private set
    val isRunning: Boolean get() = program != null

    private val terminalOutput = object : TerminalOutput() {
        override fun write(data: ByteArray, offset: Int, count: Int) {
            program?.transport?.write(data, offset, count)
        }
        override fun titleChanged(oldTitle: String?, newTitle: String?) { listeners.forEach { it.onTitleChanged(newTitle) } }
        override fun onCopyTextToClipboard(text: String) { listeners.forEach { it.onCopyToClipboard(text) } }
        // Programs may not read the clipboard: pasting is always an explicit user action.
        override fun onPasteTextFromClipboard() {}
        override fun onBell() { listeners.forEach { it.onBell() } }
        override fun onColorsChanged() { listeners.forEach { it.onScreenUpdated() } }
    }

    init { TerminalTheme.install() }

    var emulator = newEmulator(columns, rows)
        private set

    private fun newEmulator(columns: Int, rows: Int) = TerminalEmulator(
        terminalOutput, columns.coerceAtLeast(MIN_COLUMNS), rows.coerceAtLeast(MIN_ROWS), transcriptRows,
        object : TerminalSessionClient {},
    )

    fun addListener(listener: Listener) { listeners.addIfAbsent(listener) }
    fun removeListener(listener: Listener) { listeners.remove(listener) }

    /** Starts [newTransport] behind this screen. The previous transport must have exited. */
    fun attach(newTransport: TerminalTransport) {
        check(program == null) { "a transport is still attached" }
        if (exitCode != null) {
            val old = emulator
            emulator = newEmulator(old.mColumns, old.mRows).also { it.restoreScrollback(old) }
            if (old.title != null) listeners.forEach { it.onTitleChanged(null) }
        }
        val started = Program(newTransport)
        program = started
        exitCode = null
        listeners.forEach { it.onStarted() }
        newTransport.start(emulator.mColumns, emulator.mRows, onOutput = started::put, onExit = started::finish)
    }

    /** Tiny, because the budget is checked between slices and three bytes can redraw a whole screen. */
    private val slice = ByteArray(16)

    /**
     * Last resort for a defect in the emulator: an exception here would end the app and with it
     * every open shell and running job. The rest of [bytes] is dropped.
     */
    private fun append(bytes: ByteArray, length: Int) {
        try {
            emulator.append(bytes, length)
        } catch (e: Exception) {
            // Never log the message: it may quote terminal content.
            Log.e(TAG, "emulator failed: ${e.javaClass.name} at ${e.stackTrace.firstOrNull()}")
            replaceFailedEmulator()
        }
    }

    /**
     * The failure may have left the cursor or any row inconsistent, which would break the next
     * redraw, so start a new emulator. Keeps the scrollback if it is still readable. Does not
     * go through [append], so a failure here cannot repeat itself.
     */
    private fun replaceFailedEmulator() {
        val old = emulator
        try {
            emulator = try {
                newEmulator(old.mColumns, old.mRows).also { it.restoreScrollback(old) }
            } catch (_: Exception) {
                newEmulator(old.mColumns, old.mRows)
            }
            listeners.forEach { it.onEmulatorReplaced() }
            if (old.title != null) listeners.forEach { it.onTitleChanged(null) }
            val notice = RESET_NOTICE.toByteArray(Charsets.UTF_8)
            emulator.append(notice, notice.size)
        } catch (e: Exception) {
            Log.e(TAG, "emulator reset failed: ${e.javaClass.name}")
        }
    }

    /** Sends [text] to the running program. */
    fun write(text: String) { program?.transport?.write(text.toByteArray(Charsets.UTF_8)) }

    /** Pastes text: strips ESC/C1 controls, maps newlines to CR, brackets it if the program enabled bracketed paste. */
    fun paste(text: String) {
        if (isRunning) emulator.paste(text)
    }

    /** Resizes the emulator and the program's window. */
    fun resize(columns: Int, rows: Int) {
        val c = columns.coerceAtLeast(MIN_COLUMNS)
        val r = rows.coerceAtLeast(MIN_ROWS)
        if (c == emulator.mColumns && r == emulator.mRows) return
        emulator.resize(c, r)
        program?.transport?.resize(c, r)
        listeners.forEach { it.onScreenUpdated() }
    }

    /** Shows an application notice on the screen (not sent to the program). */
    fun printNotice(text: String) {
        val bytes = text.replace("\n", "\r\n").toByteArray(Charsets.UTF_8)
        append(bytes, bytes.size)
        listeners.forEach { it.onScreenUpdated() }
    }

    /**
     * Hangs up the running program, if any. Its exit is still reported to listeners, but output that
     * is not shown yet is dropped: it can take the main thread much longer than anyone would wait.
     */
    fun close() {
        val running = program ?: return
        running.discard() // also releases any reader blocked on main-thread back-pressure
        running.transport.close()
    }

    /**
     * One program behind this screen: first all its output in order, then its end.
     *
     * The transport's thread calls [put], which blocks while the buffer is full and so slows down a
     * flooding program. The main thread feeds the emulator in turns of [FEED_BUDGET_MS], so that
     * input and drawing come in between.
     */
    private inner class Program(val transport: TerminalTransport) : Runnable {
        private val lock = Object()
        private val buffer = ByteArray(256 * 1024 + WAKE_BYTES)
        private var head = 0
        private var size = 0
        private var closed = false
        private var exit: Int? = null
        private val scheduled = AtomicBoolean()

        fun put(src: ByteArray, length: Int) {
            var off = 0
            synchronized(lock) {
                while (off < length) {
                    while (size == buffer.size && !closed) lock.wait()
                    if (closed) return
                    val tail = (head + size) % buffer.size
                    val n = minOf(length - off, buffer.size - size, buffer.size - tail)
                    System.arraycopy(src, off, buffer, tail, n)
                    size += n
                    off += n
                }
            }
            schedule()
        }

        /** No more input is accepted, but what is queued is still shown before the end is reported. */
        fun finish(code: Int) {
            synchronized(lock) {
                exit = exit ?: code
                closed = true
                lock.notifyAll()
            }
            schedule()
        }

        /** No more input is accepted, and what is queued is dropped. */
        fun discard() = synchronized(lock) {
            size = 0
            closed = true
            lock.notifyAll()
        }

        private fun schedule() {
            if (scheduled.compareAndSet(false, true)) post(this)
        }

        /** Fills [slice]. A blocked producer is woken for a good piece of free space, not for each slice. */
        private fun take(): Int = synchronized(lock) {
            val n = minOf(slice.size, size, buffer.size - head)
            System.arraycopy(buffer, head, slice, 0, n)
            head = (head + n) % buffer.size
            size -= n
            if (buffer.size - size >= WAKE_BYTES) lock.notifyAll()
            n
        }

        override fun run() {
            scheduled.set(false)
            if (program !== this) return
            val deadline = clock() + FEED_BUDGET_MS
            var n = take()
            val any = n > 0
            while (n > 0) {
                append(slice, n)
                n = if (clock() < deadline) take() else 0
            }
            if (any) listeners.forEach { it.onScreenUpdated() }
            // Looked at together: output that came just before the end must not be lost.
            val (left, code) = synchronized(lock) { size to exit }
            if (left > 0) {
                schedule()
            } else if (code != null) {
                program = null
                exitCode = code
                emulator.promptEnded() // Nobody draws it again.
                listeners.forEach { it.onExit(code) }
            }
        }
    }

    companion object {
        const val DEFAULT_TRANSCRIPT_ROWS = 5000
        const val MIN_COLUMNS = 4
        const val MIN_ROWS = 2
        private const val FEED_BUDGET_MS = 12L
        private const val WAKE_BYTES = 16 * 1024
        private const val RESET_NOTICE = "[Terminal reset: some output could not be shown]\r\n"
        private const val TAG = "FXTerminal"
    }
}
