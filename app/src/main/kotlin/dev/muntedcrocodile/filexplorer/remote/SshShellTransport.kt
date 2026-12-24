// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.terminal.PtyInputQueue
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.SSHException
import net.schmizz.sshj.common.SSHPacket
import net.schmizz.sshj.connection.ConnectionException
import net.schmizz.sshj.connection.channel.Channel
import net.schmizz.sshj.connection.channel.ChannelInputStream
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.connection.channel.direct.SessionChannel
import net.schmizz.sshj.transport.Transport
import net.schmizz.sshj.transport.TransportException
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import javax.net.SocketFactory
import kotlin.concurrent.withLock
import kotlin.concurrent.thread

/** Merge data and extended data at dispatch, retaining SSHJ's packet checks and receive window. */
internal class TerminalChannel(
    client: SSHClient,
    windowTransport: Transport = client.transport,
) : SessionChannel(client.connection, client.remoteCharset) {
    // Only this input stream uses the adapter. Its sole outbound message is WINDOW_ADJUST.
    // SSHJ copies bytes to the caller before sending that message. Defer a failed send to
    // the stream's normal error path, which returns those bytes and drains its buffer first.
    private val adjustments = object : Transport by windowTransport {
        override fun write(packet: SSHPacket): Long = try {
            windowTransport.write(packet)
        } catch (e: TransportException) {
            terminalInput.notifyError(e)
            -1L // ChannelInputStream ignores the sequence number.
        }
    }
    private val terminalInput: ChannelInputStream =
        ChannelInputStream(this, adjustments, lwin, trans.config.channelReadTimeoutMs)

    override fun getInputStream() = terminalInput

    override fun receiveInto(stream: ChannelInputStream, packet: SSHPacket) =
        super.receiveInto(terminalInput, packet)

    override fun eofInputStreams() {
        terminalInput.eof()
        super.eofInputStreams()
    }

    override fun closeAllStreams() {
        terminalInput.close()
        super.closeAllStreams()
    }

    override fun notifyError(error: SSHException) {
        terminalInput.notifyError(error)
        super.notifyError(error)
    }
}

/** Order cancellation at the socket, including requests still buffered inside SSHJ.
 * The UI only signals cancellation. A packet admitted under the send lock is in flight
 * and may already have reached the server (including a persistent tmux launch). */
internal open class TerminalSocket(private val checkOpen: () -> Unit) : Socket() {
    private val send = ReentrantLock()
    private val disposal = Any()
    @Volatile private var closing = false

    override fun getOutputStream(): OutputStream {
        val wire = super.getOutputStream()
        return object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()))
            override fun write(bytes: ByteArray, offset: Int, length: Int) = send.withLock {
                checkOpen()
                if (closing) throw SocketException("SSH socket closed")
                wire.write(bytes, offset, length)
            }
            override fun close() = this@TerminalSocket.close()
        }
    }

    final override fun close(): Unit = synchronized(disposal) {
        if (closing) return
        closing = true
        // Wait for an admitted packet off the UI thread. If TCP is stalled, abort that
        // in-flight write too. No subsequent packet can pass the admission check.
        val acquired = try {
            send.tryLock(250, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (acquired) send.unlock()
        dispose()
    }

    protected open fun dispose() = super.close()
}

/** One tab, one SSH connection. Only the startup worker and then the reader own SSHJ resources.
 * Cancellation aborts the underlying socket independently of blocked SSHJ channel operations. */
class SshShellTransport internal constructor(
    private val connectionId: String,
    private val startPath: String?,
    /** The opening location's profile fingerprint. A null or different one is refused. */
    private val expectedFingerprint: String?,
    private val lookup: (String) -> Connection? = { Remote.store.get(it) },
    private val credentials: () -> RemoteCredentials = { Remote.credentials },
    private val newSocket: (() -> Unit) -> TerminalSocket = ::TerminalSocket,
    private val openSession: (SSHClient) -> Session = { client ->
        check(client.isConnected && client.isAuthenticated)
        TerminalChannel(client).apply { open() }
    },
    private val connect: (Connection, RemoteCredentials, SocketFactory) -> SSHClient = Ssh::connect,
) {
    private val lock = Any()
    private val queue = PtyInputQueue()
    private var started = false
    @Volatile private var closed = false
    private var socket: Socket? = null
    private var abort: Thread? = null
    @Volatile internal var ioFailure: String? = null
        private set
    private val prompts = mutableSetOf<Thread>()
    private var worker: Thread? = null
    private val setup = RemoteCancellation()

    companion object {
        const val TERM = "xterm-256color"

        /**
         * sshd passes exec to the account shell. Use only single-quoted fixed syntax and
         * octal byte escapes there (also literal in fish and csh), then decode with /bin/sh.
         * The trailing dot preserves trailing newlines across command substitution.
         * ADR-0010 helper deferred by PM decision (TD scope); see issue #3.
         */
        fun command(conn: Connection, startPath: String?): String? {
            val dir = startPath?.takeIf { it.isNotEmpty() }
            // tmux normalizes dots to underscores before new-session -A looks up a session.
            // Preserve that mapping for saved profiles while keeping target syntax off the wire.
            val tmux = conn.tmuxSession.takeIf { it.isNotEmpty() }?.replace('.', '_')
            require(dir?.contains('\u0000') != true) { "Invalid SSH start folder" }
            // Stored profiles may bypass the editor. tmux interprets formats and target separators.
            require(tmux == null || tmux.all { it.isLetterOrDigit() || it == '-' || it == '_' }) {
                "Use only letters, digits, dots, underscores or hyphens in a tmux session name."
            }
            if (dir == null && tmux == null) return null
            val script = buildString {
                if (dir != null) {
                    append("d=\$(printf \"%b.\" \"\$1\") && cd -- \"\${d%.}\" && shift && ")
                }
                if (tmux != null) append("exec tmux new-session -A -s \"\$1\"")
                else append("exec \"\${SHELL:-/bin/sh}\" -l")
            }
            return buildString {
                append("/bin/sh -c '").append(script).append("' filexplorer")
                if (dir != null) {
                    // Bypass CDPATH and the special "cd -" for relative paths.
                    val path = if (dir.startsWith('/')) dir else "./$dir"
                    append(" '")
                    for (byte in path.toByteArray()) {
                        append("\\0").append((byte.toInt() and 255).toString(8).padStart(3, '0'))
                    }
                    append("'")
                }
                if (tmux != null) append(" '").append(tmux).append("'")
            }
        }
    }

    private fun checkOpen() {
        if (closed) throw SocketException("Terminal closed")
    }

    // SSHJ requests an unconnected socket for each attempt, including authentication retries.
    private val sockets = object : SocketFactory() {
        override fun createSocket(): Socket {
            // Retire the preceding attempt even if SSHJ disconnected only partially.
            val prior = synchronized(lock) { checkOpen(); socket }
            prior?.close()
            return synchronized(lock) {
                checkOpen()
                newSocket(::checkOpen).also { socket = it }
            }
        }
        override fun createSocket(host: String, port: Int): Socket = unsupported()
        override fun createSocket(host: InetAddress, port: Int): Socket = unsupported()
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = unsupported()
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = unsupported()
        private fun unsupported(): Nothing = throw SocketException("Expected an unconnected SSH socket")
    }

    // Host-key verification may wait on SSHJ's reader, independently of the login worker.
    // Interrupt only the worker. SSHJ's reader stops silently when interrupted, without
    // failing the key exchange, which leaves connect blocked. The tab's cancellation scope
    // dismisses a reader-thread prompt instead, and the reader then fails the exchange.
    private fun <T> prompt(block: () -> T): T {
        val caller = Thread.currentThread()
        synchronized(lock) {
            checkOpen()
            if (caller === worker) prompts.add(caller)
        }
        try {
            return block().also { checkOpen() }
        } finally {
            synchronized(lock) { prompts.remove(caller) }
        }
    }

    private fun cancellable(source: RemoteCredentials): RemoteCredentials = object : RemoteCredentials by source {
        // Each login attempt gets its own state. Keep that state behind the same gates.
        override fun forAttempt() = cancellable(source.forAttempt())
        override fun authenticated(c: Connection) {
            checkOpen()
            source.authenticated(c)
        }
        override fun rejected(c: Connection, password: Boolean, privateKey: Boolean, passphrase: Boolean) {
            checkOpen()
            source.rejected(c, password, privateKey, passphrase)
        }
        override fun password(c: Connection, retry: Boolean) = prompt { source.password(c, retry) }
        override fun privateKey(c: Connection, retry: Boolean) = prompt { source.privateKey(c, retry) }
        override fun passphrase(c: Connection, retry: Boolean) = prompt { source.passphrase(c, retry) }
        override fun trustNewHostKey(c: Connection, key: TrustedHostKey) = prompt { source.trustNewHostKey(c, key) }
    }

    /** Blocking startup for background callers. Throws on startup failure. A cancelled attempt
     * reports a single exit, including when cancelled before the worker even entered start(). */
    fun start(cols: Int, rows: Int, onOutput: (ByteArray, Int) -> Unit, onExit: (Int) -> Unit) {
        synchronized(lock) {
            check(!started) { "Already started" }
            started = true
            worker = Thread.currentThread()
        }
        var client: SSHClient? = null
        var session: Session? = null
        var channel: Channel? = null
        try {
            checkOpen()
            val conn = lookup(connectionId) ?: throw FsException(FsError.NOT_FOUND, "This saved connection no longer exists")
            if (expectedFingerprint == null || conn.fingerprint != expectedFingerprint) {
                throw FsException(FsError.INVALID, "This connection changed. Reopen the folder to confirm the new server.")
            }
            if (!conn.terminalCapable) throw FsException(FsError.UNSUPPORTED, "A terminal is only available for SSH (SFTP) connections")
            val cmd = try { command(conn, startPath) } catch (e: IllegalArgumentException) {
                throw FsException(FsError.INVALID, e.message ?: "Check the start folder and tmux session in the connection settings.", e)
            }
            checkOpen()
            // Prompts, host-key checks and credential commits observe the tab's cancellation.
            val c = setup.run { connect(conn, cancellable(credentials()), sockets) }
            client = c
            checkOpen()
            val s = try {
                openSession(c)
            } catch (e: Exception) {
                throw Ssh.networkError(conn, e)
            }
            session = s
            checkOpen()
            try {
                s.allocatePTY(TERM, cols.coerceAtLeast(1), rows.coerceAtLeast(1), 0, 0, emptyMap())
            } catch (e: ConnectionException) {
                recordRefusal(e, c.isConnected && c.transport.isRunning)
                throw FsException(FsError.UNSUPPORTED, "The server refused the interactive terminal request.", e)
            }
            checkOpen()
            val ch = try {
                if (cmd == null) s.startShell() else s.exec(cmd)
            } catch (e: ConnectionException) {
                recordRefusal(e, c.isConnected && c.transport.isRunning)
                throw FsException(FsError.UNSUPPORTED, "The server refused to start a shell for this account.", e)
            }
            channel = ch
            checkOpen()
            // SSHJ SessionChannel implements both views for the allocated PTY, even on exec.
            val window = s as? Session.Shell
                ?: throw FsException(FsError.UNSUPPORTED, "The SSH client cannot resize this terminal.")
            Remote.recordShell(connectionId, true)
            thread(name = "fx-ssh-out", isDaemon = true) {
                var status = -1
                try {
                    status = runChannel(ch, window, onOutput)
                } finally {
                    release(c, s, ch)
                    onExit(status)
                }
            }
        } catch (e: Throwable) {
            val cancelled = closed
            release(client, session, channel)
            if (!cancelled || e !is Exception) throw e
            onExit(-1)
        }
    }

    private fun runChannel(ch: Channel, window: Session.Shell, onOutput: (ByteArray, Int) -> Unit): Int {
        val writer = thread(name = "fx-ssh-in", isDaemon = true) {
            try {
                val out = ch.outputStream
                while (!closed) {
                    val entry = queue.take() ?: break
                    if (closed) break
                    if (entry.requestId != null) {
                        val size = ByteBuffer.wrap(entry.data)
                        window.changeWindowDimensions(size.int, size.int, 0, 0)
                    } else {
                        out.write(entry.data)
                        out.flush()
                    }
                }
            } catch (_: Exception) {
                if (!closed) {
                    ioFailure = "Could not send terminal input or window size."
                    queue.close()
                    // Stop the network without cancelling TerminalChannel's buffered drain.
                    abortSocket()
                }
            }
        }
        val cmd = ch as? Session.Command
        var status = -1
        try {
            val stream = ch.inputStream
            val buf = ByteArray(16 * 1024)
            while (!closed) {
                val n = stream.read(buf)
                if (n < 0) break
                if (n > 0 && !closed) onOutput(buf, n)
            }
            if (!closed) {
                ch.join(3, TimeUnit.SECONDS)
                status = cmd?.exitStatus ?: cmd?.exitSignal?.let { 128 + signalNumber(it.name) } ?: -1
            }
        } catch (_: Exception) {
            if (!closed && ioFailure == null) ioFailure = "The SSH terminal connection was interrupted."
        } finally {
            close()
            writer.interrupt()
            writer.join()
        }
        return if (ioFailure == null) status else -1
    }

    private fun signalNumber(name: String) = when (name) {
        "HUP" -> 1; "INT" -> 2; "QUIT" -> 3; "KILL" -> 9; "SEGV" -> 11; "PIPE" -> 13; "ALRM" -> 14; "TERM" -> 15; else -> 0
    }

    fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): Boolean =
        closed || queue.input(bytes, offset, length)

    fun resize(cols: Int, rows: Int) {
        if (closed) return
        // The replaceable control slot keeps only the latest pending size, in input order.
        queue.request(0, ByteBuffer.allocate(8).putInt(cols.coerceAtLeast(1)).putInt(rows.coerceAtLeast(1)).array())
    }

    private fun abortSocket() = synchronized(lock) {
        socket?.let { active ->
            socket = null
            abort = thread(name = "fx-ssh-close", isDaemon = true) { runCatching { active.close() } }
        }
    }

    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            queue.close()
            prompts.forEach { it.interrupt() }
            abortSocket()
        }
        setup.cancel()
    }

    /** Only a live server's bare channel-request failure records that shells are refused. */
    internal fun recordRefusal(error: ConnectionException, connected: Boolean) = synchronized(lock) {
        if (closed) throw FsException(FsError.DISCONNECTED, "Terminal closed during setup")
        Ssh.checkShellRefusal(error, connected)
        Remote.recordShell(connectionId, false)
    }

    private fun release(client: SSHClient?, session: Session?, channel: Channel?) {
        close()
        // Credential waits can restore the interrupted flag. Still wait for disposal
        // before SSHJ cleanup or reporting exit to the tab.
        var interrupted = Thread.interrupted()
        val closer = synchronized(lock) { abort }
        while (closer != null && closer.isAlive) {
            try { closer.join() } catch (_: InterruptedException) { interrupted = true }
        }
        runCatching { channel?.close() }
        if (channel !== session) runCatching { session?.close() }
        runCatching { client?.disconnect() }
        if (interrupted) Thread.currentThread().interrupt()
    }
}
