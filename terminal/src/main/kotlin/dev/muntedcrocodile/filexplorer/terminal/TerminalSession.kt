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
import java.io.ByteArrayOutputStream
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
        /** From now on, input is kept for a program that starts soon. */
        fun onInputKept() {}
        /** [emulator] failed and was replaced while the program keeps running. */
        fun onEmulatorReplaced() {}
        fun onExit(code: Int) {}
    }

    private val main by lazy { Handler(Looper.getMainLooper()) }
    /** Queues work on the main thread. Unit tests replace this and [clock]: a plain JVM has no main looper. */
    internal var post: (Runnable) -> Unit = { main.post(it) }
    internal var clock: () -> Long = { SystemClock.uptimeMillis() }
    private val listeners = CopyOnWriteArrayList<Listener>()
    private var transport: TerminalTransport? = null
    private var output: OutputQueue? = null

    /** Exit status of the last transport, or null while one is running / before the first start. */
    var exitCode: Int? = null
        private set
    val isRunning: Boolean get() = transport != null

    /** What was typed since [keepInput], for the next program. */
    private var early: ByteArrayOutputStream? = null
    /** True if input reaches a program, now or as soon as it starts. */
    val takesInput: Boolean get() = transport != null || early != null

    private val terminalOutput = object : TerminalOutput() {
        override fun write(data: ByteArray, offset: Int, count: Int) {
            send(data, offset, count)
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

    val title: String? get() = emulator.title

    fun addListener(listener: Listener) { listeners.addIfAbsent(listener) }
    fun removeListener(listener: Listener) { listeners.remove(listener) }

    /** Starts [newTransport] behind this screen. The previous transport must have exited. */
    fun attach(newTransport: TerminalTransport) {
        check(transport == null) { "a transport is still attached" }
        if (exitCode != null) {
            val old = emulator
            emulator = newEmulator(old.mColumns, old.mRows).also { it.restoreScrollback(old) }
            if (old.title != null) listeners.forEach { it.onTitleChanged(null) }
        }
        val queue = OutputQueue()
        transport = newTransport
        output = queue
        exitCode = null
        val scheduled = AtomicBoolean()
        val drain = object : Runnable {
            override fun run() {
                scheduled.set(false)
                if (output !== queue) return
                if (feed(queue)) {
                    // Budget exhausted with output remaining: yield to input/rendering first.
                    if (scheduled.compareAndSet(false, true)) post(this)
                }
            }
        }
        listeners.forEach { it.onStarted() }
        newTransport.start(
            emulator.mColumns, emulator.mRows,
            onOutput = { bytes, length ->
                queue.put(bytes, length)
                if (scheduled.compareAndSet(false, true)) post(drain)
            },
            onExit = { code ->
                queue.finish()
                post(object : Runnable {
                    override fun run() {
                        if (transport !== newTransport) return
                        // Show everything before reporting, but keep yielding to input and rendering.
                        if (feed(queue)) {
                            post(this)
                            return
                        }
                        transport = null
                        output = null
                        exitCode = code
                        listeners.forEach { it.onExit(code) }
                    }
                })
            },
        )
        early?.toByteArray()?.let {
            early = null
            if (it.isNotEmpty()) newTransport.write(it, 0, it.size)
        }
    }

    /** Feeds queued output into the emulator; returns true if more remains. */
    private fun feed(queue: OutputQueue): Boolean {
        val deadline = clock() + FEED_BUDGET_MS
        var any = false
        var more = true
        while (more) {
            val n = queue.take(slice)
            if (n <= 0) { more = false; break }
            append(slice, n)
            any = true
            if (clock() >= deadline) break
        }
        if (any) listeners.forEach { it.onScreenUpdated() }
        return more && queue.available() > 0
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

    /** While the next program is being prepared, keeps input for it. [attach] then hands it over. */
    fun keepInput() {
        early = ByteArrayOutputStream()
        listeners.forEach { it.onInputKept() }
    }

    /** Forgets what [keepInput] kept, because that program will not start. */
    fun dropInput() { early = null }

    private fun send(bytes: ByteArray, offset: Int, length: Int) {
        early?.write(bytes, offset, length) ?: transport?.write(bytes, offset, length)
    }

    /** Sends raw bytes to the running program. */
    fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
        send(bytes, offset, length)
    }

    fun write(text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        write(bytes, 0, bytes.size)
    }

    /** Pastes text: strips ESC/C1 controls, maps newlines to CR, brackets it if the program enabled bracketed paste. */
    fun paste(text: String) {
        if (takesInput) emulator.paste(text)
    }

    /** Resizes the emulator and the program's window. */
    fun resize(columns: Int, rows: Int) {
        val c = columns.coerceAtLeast(MIN_COLUMNS)
        val r = rows.coerceAtLeast(MIN_ROWS)
        if (c == emulator.mColumns && r == emulator.mRows) return
        emulator.resize(c, r)
        transport?.resize(c, r)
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
        output?.discard() // also releases any reader blocked on main-thread back-pressure
        transport?.close()
    }

    /**
     * Single-producer/single-consumer byte queue between the transport reader thread and
     * the main thread. [put] blocks while full, which back-pressures a flooding program.
     */
    private class OutputQueue(capacity: Int = 256 * 1024) {
        private val buffer = ByteArray(capacity)
        private var head = 0
        private var size = 0
        private var finished = false
        private val lock = Object()

        // Taken from [buffer] but not fed yet. Only the main thread uses these.
        private val batch = ByteArray(16 * 1024)
        private var batchHead = 0
        private var batchSize = 0

        fun put(src: ByteArray, length: Int) {
            var off = 0
            synchronized(lock) {
                while (off < length) {
                    while (size == buffer.size && !finished) lock.wait()
                    if (finished) return
                    val tail = (head + size) % buffer.size
                    val n = minOf(length - off, buffer.size - size, buffer.size - tail)
                    System.arraycopy(src, off, buffer, tail, n)
                    size += n
                    off += n
                }
            }
        }

        /** Takes a whole batch from the producer at a time, so that small reads do not wake it each time. */
        fun take(dst: ByteArray): Int {
            if (batchHead == batchSize) {
                batchSize = takeBatch()
                batchHead = 0
            }
            val n = minOf(dst.size, batchSize - batchHead)
            System.arraycopy(batch, batchHead, dst, 0, n)
            batchHead += n
            return n
        }

        private fun takeBatch(): Int = synchronized(lock) {
            if (size == 0) return 0
            val n = minOf(batch.size, size, buffer.size - head)
            System.arraycopy(buffer, head, batch, 0, n)
            head = (head + n) % buffer.size
            size -= n
            lock.notifyAll()
            n
        }

        fun available(): Int = batchSize - batchHead + synchronized(lock) { size }

        /** No more input is accepted, but what is queued stays readable. */
        fun finish() = synchronized(lock) { finished = true; lock.notifyAll() }

        /** No more input is accepted, and what is queued is dropped. Main thread only. */
        fun discard() {
            batchHead = batchSize
            synchronized(lock) { size = 0; finish() }
        }
    }

    companion object {
        const val DEFAULT_TRANSCRIPT_ROWS = 5000
        const val MIN_COLUMNS = 4
        const val MIN_ROWS = 2
        private const val FEED_BUDGET_MS = 12L
        private const val RESET_NOTICE = "[Terminal reset: some output could not be shown]\r\n"
        private const val TAG = "FXTerminal"
    }
}
