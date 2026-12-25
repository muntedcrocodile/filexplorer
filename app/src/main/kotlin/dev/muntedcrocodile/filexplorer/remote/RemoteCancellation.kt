// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * Wrap the job or UI operation that owns the synchronous FileSystem calls, including
 * stream use. Preserves the dispatcher across suspension. The cancelling hook must run
 * before completion, since completion may be waiting on the very socket it closes.
 */
@OptIn(InternalCoroutinesApi::class)
suspend fun <T> withRemoteCancellation(block: suspend () -> T): T {
    val cancellation = RemoteCancellation()
    return withContext(RemoteCancellation.local.asContextElement(cancellation)) {
        val hook = coroutineContext.job.invokeOnCompletion(onCancelling = true) { cause ->
            if (cause != null) cancellation.cancel()
        }
        try { block() } finally { hook.dispose() }
    }
}

internal class RemoteCancellation(private val fence: Any = Any()) {
    companion object {
        val local = ThreadLocal<RemoteCancellation>()
        val current: RemoteCancellation? get() = local.get()

        /** The final store change and cancellation must have one observable order. */
        fun commit(change: () -> Unit) {
            val scope = current ?: return change()
            synchronized(scope.fence) {
                scope.check()
                change()
            }
        }
    }

    private val actions = mutableSetOf<() -> Unit>()
    @Volatile private var cancelled = false

    fun check() {
        if (cancelled) throw CancellationException("Remote operation cancelled")
    }

    fun onCancel(action: () -> Unit): Closeable {
        synchronized(fence) {
            if (!cancelled) {
                actions.add(action)
                return Closeable { synchronized(fence) { actions.remove(action) } }
            }
        }
        action()
        return Closeable {}
    }

    fun cancel() {
        val callbacks = synchronized(fence) {
            cancelled = true
            actions.toList().also { actions.clear() }
        }
        callbacks.forEach { runCatching(it) }
    }

    // For blocking setup. Its questions and new sockets then end with this scope, not only the caller's.
    fun <T> run(block: () -> T): T {
        val old = current
        local.set(this)
        try { check(); return block() } finally { local.set(old) }
    }
}

/** One fresh factory per session. Register before connect, including all authentication retries. */
internal class RemoteSockets : SocketFactory(), Closeable {
    private val sockets = mutableListOf<Socket>()
    private var closed = false

    @Synchronized override fun createSocket(): Socket {
        if (closed) throw CancellationException("Connection cancelled")
        return Socket().also { sockets.add(it) }
    }

    private fun connect(address: InetSocketAddress, local: InetSocketAddress? = null): Socket {
        val socket = createSocket()
        try {
            if (local != null) socket.bind(local)
            socket.connect(address, 15_000)
            return socket
        } catch (e: Throwable) {
            socket.close()
            throw e
        }
    }

    override fun createSocket(host: String, port: Int) = connect(InetSocketAddress(host, port))
    override fun createSocket(host: InetAddress, port: Int) = connect(InetSocketAddress(host, port))
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int) =
        connect(InetSocketAddress(host, port), InetSocketAddress(local, localPort))
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int) =
        connect(InetSocketAddress(host, port), InetSocketAddress(local, localPort))

    @Synchronized override fun close() {
        closed = true
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
    }
}
