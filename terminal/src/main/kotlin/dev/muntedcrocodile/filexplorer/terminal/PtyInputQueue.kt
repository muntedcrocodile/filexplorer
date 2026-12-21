// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

/**
 * One order for PTY input and managed requests. A replacement goes at the tail,
 * after intervening keystrokes. Refuse a whole new submission on overload.
 */
internal class PtyInputQueue(private val capacity: Int = 256 * 1024) {
    class Entry(val data: ByteArray, val requestId: Long? = null)

    private val lock = Object()
    private val entries = ArrayDeque<Entry>()
    private var bytes = 0
    private var request: Entry? = null
    private var closed = false

    /**
     * Atomically enqueue one terminal write, including an entire framed paste.
     * Both local and SSH writers must pass through the original write boundary.
     * False means overload, with no bytes enqueued. Writes after close are ignored.
     */
    fun input(data: ByteArray, offset: Int, size: Int): Boolean = synchronized(lock) {
        if (closed) return true
        if (size > capacity - bytes || entries.size >= (if (request == null) 2048 else 2049)) return false
        entries.addLast(Entry(data.copyOfRange(offset, offset + size)))
        bytes += size
        lock.notifyAll()
        true
    }

    fun request(id: Long, record: ByteArray): Boolean = synchronized(lock) {
        // Linux PIPE_BUF. A nonblocking write is all-or-nothing, so a stalled
        // sync pipe cannot split a record or block input to a foreground job.
        if (closed || record.size > 4096) return false
        request?.let { entries.remove(it) }
        request = Entry(record, id).also { entries.addLast(it) }
        lock.notifyAll()
        true
    }

    fun take(): Entry? = take { }

    internal fun take(onEmptyWait: () -> Unit): Entry? = synchronized(lock) {
        while (!closed && entries.isEmpty()) {
            onEmptyWait()
            lock.wait()
        }
        val next = entries.removeFirstOrNull() ?: return null
        if (next === request) request = null else bytes -= next.data.size
        next
    }

    fun close() = synchronized(lock) {
        closed = true
        entries.clear()
        request = null
        bytes = 0
        lock.notifyAll()
    }
}
