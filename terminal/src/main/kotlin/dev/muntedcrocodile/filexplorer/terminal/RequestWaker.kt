// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Tells a shell that cannot watch for requests to look for one. Only for a shell that named its
 * process in the `ready` record, and only between `idle` and `busy`.
 *
 * A request can wait for a half-typed command line to become empty, which the shell does not
 * report. So [wake] is repeated while a request waits: soon after the user sent input, then ever
 * more rarely. The shell alone decides whether it is safe to change the directory.
 */
internal class RequestWaker(private val wake: (pid: Int) -> Unit) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var pid = 0
    private var idle = false
    private var waiting: Long? = null
    private var delayMs = FIRST_MS
    private var closed = false

    /** Request [id] is about to be delivered and replaces any older one. */
    fun requested(id: Long) = update { waiting = id }

    /** The user's input reached the terminal. */
    fun inputSent() = update { }

    fun handle(message: ShellProtocol.Message) = when (message) {
        is ShellProtocol.Message.Ready -> update { pid = message.pid ?: 0 }
        is ShellProtocol.Message.Idle -> update { idle = true }
        is ShellProtocol.Message.Busy -> update { idle = false }
        is ShellProtocol.Message.CdOk -> dropped(message.id)
        is ShellProtocol.Message.CdError -> dropped(message.id)
        is ShellProtocol.Message.CdSkipped -> dropped(message.id)
        else -> Unit
    }

    /** Request [id] was answered, or was not delivered. */
    fun dropped(id: Long) = update { if (waiting == id) waiting = null }

    private fun update(change: () -> Unit) = lock.withLock {
        change()
        delayMs = FIRST_MS
        changed.signalAll()
    }

    fun close() = update { closed = true }

    /** Runs on a thread of its own until [close]. */
    fun run() = lock.withLock {
        while (!closed) {
            if (pid <= 0 || !idle || waiting == null) {
                changed.await()
                continue
            }
            // Input or a report during the wait starts the short delay again, so that keys typed
            // quickly do not each cost the shell a look.
            if (changed.await(delayMs, TimeUnit.MILLISECONDS)) continue
            if (closed || !idle || waiting == null) continue
            wake(pid)
            delayMs = (delayMs * 2).coerceAtMost(LAST_MS)
        }
    }

    private companion object {
        const val FIRST_MS = 15L
        const val LAST_MS = 1000L
    }
}
