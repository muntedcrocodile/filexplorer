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
import java.util.concurrent.ConcurrentHashMap
import javax.net.SocketFactory

/**
 * Wrap the job or UI operation that owns the synchronous FileSystem calls, including
 * stream use. Preserves the dispatcher across suspension. The cancelling hook must run
 * before completion, since completion may be waiting on the very socket it closes.
 */
suspend fun <T> withRemoteCancellation(block: suspend () -> T): T = withRemoteCancellation(RemoteCancellation(), block)

@OptIn(InternalCoroutinesApi::class)
internal suspend fun <T> withRemoteCancellation(cancellation: RemoteCancellation, block: suspend () -> T): T {
    return withContext(RemoteCancellation.local.asContextElement(cancellation)) {
        val hook = coroutineContext.job.invokeOnCompletion(onCancelling = true) { cause ->
            if (cause != null) cancellation.cancel()
        }
        try { block() } finally { hook.dispose() }
    }
}

/**
 * Cancelling aborts everything at once. A job uses [unwind] instead (ADR-0025): it aborts the
 * job's ordinary calls, but not a [shelter], and lets cleanup open new ones until [abort].
 */
internal class RemoteCancellation(
    private val parent: RemoteCancellation? = null,
    private val job: Boolean = false,
    private val refusals: Long? = null,
) {
    private val fence = Any()
    companion object {
        val local = ThreadLocal<RemoteCancellation>()
        val current: RemoteCancellation? get() = local.get()

        /**
         * Runs [block] in a scope of its own that ends with the job, even when called from a
         * [shelter]. It never unwinds, so after Cancel no call in it counts as cleanup: a blocked
         * one is closed and the next one is refused.
         */
        fun <T> interruptible(block: () -> T): T {
            var job = current ?: return block()
            while (true) job = job.parent ?: break
            val scope = RemoteCancellation(parent = job)
            return job.onCancel(scope::cancel).use {
                scope.run {
                    try { block() } catch (e: Throwable) {
                        scope.check() // whatever a closed connection reported, the cause is the cancellation
                        throw e
                    }
                }
            }
        }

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
    private val shelters = mutableSetOf<RemoteCancellation>()
    @Volatile private var cancelled = false
    @Volatile private var stopRequested = false

    /** Cleanup may still run, in shelters only. */
    @Volatile var unwinding = false
        private set

    /**
     * Set by the job queue: pauses the job with a message and waits for Resume, on the calling thread.
     * False if it can't wait. Only for the job's own scope. A [shelter] has files to put back first.
     */
    @Volatile var hold: ((String) -> Boolean)? = null
    @Volatile private var holding = true

    /** How often the job waited in [hold]. A stream that stayed open meanwhile may be dead. */
    @Volatile var holds = 0
        private set

    /**
     * A step that the job's saved state already names, although nothing of it was sent yet. While the
     * job waits, or if it has to start over, the state is as it was before the step.
     */
    class Unsent(val takeBack: () -> Unit, val restore: () -> Unit)
    @Volatile var unsent: Unsent? = null

    /**
     * Waits until the user resumes the job that [pause] stops. False if nobody waits: then it is a
     * failure. Only for a request that was not sent.
     */
    fun waitedFor(pause: LocalNetworkPause): Boolean {
        if (cancelled) return false
        val step = unsent
        unsent = null
        step?.takeBack()
        val wait = hold?.takeIf { holding } ?: return false
        if (!wait(pause.prompt)) return false
        holds++
        check()
        step?.restore()
        unsent = step
        return true
    }

    /** In [block] a missing permission is thrown at once, because the job has more to say about it. */
    inline fun <T> withoutHold(block: () -> T): T {
        val before = setHolding(false)
        try { return block() } finally { setHolding(before) }
    }

    fun setHolding(value: Boolean): Boolean = holding.also { holding = value }

    private val givenUp = ConcurrentHashMap<String, SignInGivenUp>()
    private val outermost: RemoteCancellation get() = generateSequence(this) { it.parent }.last()

    /** Whether a job runs the operation. It can pause. */
    val inJob: Boolean get() = outermost.job

    /** The operation asks nothing about a server whose sign-in was given up after this one of [SignIns.refusals]. */
    val refusalsSeen: Long? get() = outermost.refusals

    /** The whole operation asks no more about the connection with this [fingerprint], even where a failed call is tolerated. */
    fun giveUp(fingerprint: String, reason: SignInGivenUp) { outermost.givenUp[fingerprint] = reason }
    fun givenUp(fingerprint: String): SignInGivenUp? = outermost.givenUp[fingerprint]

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

    /** For steps inside a shelter that can stop safely. An interruption that will resume does not count. */
    fun checkStopRequested() {
        var scope: RemoteCancellation? = this
        while (scope != null) {
            if (scope.stopRequested) throw CancellationException("Cancellation requested")
            scope = scope.parent
        }
    }

    /** The owner's coroutine was cancelled. While unwinding that is already known. */
    fun cancel() { if (!unwinding) abort() }

    fun unwind() {
        val callbacks = synchronized(fence) {
            if (cancelled) return
            stopRequested = true
            unwinding = true
            cancelled = true
            actions.toList().also { actions.clear() }
        }
        callbacks.forEach { runCatching(it) }
    }

    /** Ends unwinding too. Nothing remote runs in this scope or its shelters afterwards. */
    fun abort() {
        val sheltered: List<RemoteCancellation>
        val callbacks = synchronized(fence) {
            cancelled = true
            unwinding = false
            sheltered = shelters.toList().also { shelters.clear() }
            actions.toList().also { actions.clear() }
        }
        callbacks.forEach { runCatching(it) }
        sheltered.forEach { it.abort() }
    }

    /** A scope that [unwind] leaves alone and [abort] ends. Call [leave] when done. */
    fun shelter(): RemoteCancellation = synchronized(fence) {
        if (!unwinding) check()
        RemoteCancellation(parent = this).also { shelters.add(it) }
    }

    fun leave() {
        val outer = parent ?: return
        synchronized(outer.fence) { outer.shelters.remove(this) }
    }

    // SSHJ invokes the host-key verifier on its own reader thread.
    fun <T> run(block: () -> T): T {
        val old = current
        local.set(this)
        try { check(); return block() } finally { local.set(old) }
    }
}

/** Gives [open] the sockets of one session. They close when the caller is cancelled and when it fails. */
internal inline fun <T> withRemoteSockets(open: (RemoteSockets) -> T): T {
    val sockets = RemoteSockets()
    val hook = RemoteCancellation.current?.onCancel(sockets::close)
    try { return open(sockets) }
    catch (e: Throwable) { sockets.close(); throw e }
    finally { hook?.close() }
}

/** One fresh factory per session. Register before connect, including all authentication retries. */
internal class RemoteSockets : SocketFactory(), Closeable {
    private val sockets = mutableListOf<Socket>()
    private var closed = false

    @Synchronized override fun createSocket(): Socket {
        if (closed) throw CancellationException("Connection cancelled")
        return LocalNetworkSocket().also { sockets.add(it) }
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
