// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.terminal.PtyInputQueue
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.ConnectionException
import net.schmizz.sshj.connection.channel.Channel
import net.schmizz.sshj.connection.channel.direct.Session
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.concurrent.thread

/** One tab, one SSH connection. Only the startup worker and then the reader own SSHJ resources.
 * Cancellation aborts the underlying socket independently of blocked SSHJ channel operations. */
class SshShellTransport(
    private val connectionId: String,
    private val startPath: String?,
    private val lookup: (String) -> Connection? = { Remote.store.get(it) },
    private val credentials: () -> RemoteCredentials = { Remote.credentials },
    private val connect: (Connection, RemoteCredentials, SocketFactory) -> SSHClient = Ssh::connect,
) {
    private val lock = Any()
    private val queue = PtyInputQueue()
    private var started = false
    @Volatile private var closed = false
    private var socket: Socket? = null
    private val prompts = mutableSetOf<Thread>()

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
            val tmux = conn.tmuxSession.takeIf { it.isNotEmpty() }
            require(dir?.contains('\u0000') != true) { "Invalid SSH start folder" }
            // Stored profiles may bypass the editor. tmux interprets formats and target separators.
            require(tmux == null || tmux.all { it.isLetterOrDigit() || it == '-' || it == '_' }) {
                "Use only letters, digits, underscores or hyphens in a tmux session name."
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
        override fun createSocket(): Socket = synchronized(lock) {
            checkOpen()
            Socket().also { socket = it }
        }
        override fun createSocket(host: String, port: Int): Socket = unsupported()
        override fun createSocket(host: InetAddress, port: Int): Socket = unsupported()
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = unsupported()
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = unsupported()
        private fun unsupported(): Nothing = throw SocketException("Expected an unconnected SSH socket")
    }

    // Host-key verification may wait on SSHJ's reader, independently of the login worker.
    private fun <T> prompt(block: () -> T): T {
        val caller = Thread.currentThread()
        synchronized(lock) {
            checkOpen()
            prompts.add(caller)
        }
        try {
            return block().also { checkOpen() }
        } finally {
            synchronized(lock) { prompts.remove(caller) }
        }
    }

    private fun cancellable(source: RemoteCredentials) = object : RemoteCredentials by source {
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
        }
        var client: SSHClient? = null
        var session: Session? = null
        var channel: Channel? = null
        try {
            checkOpen()
            val conn = lookup(connectionId) ?: throw FsException(FsError.NOT_FOUND, "This saved connection no longer exists")
            if (!conn.terminalCapable) throw FsException(FsError.UNSUPPORTED, "A terminal is only available for SSH (SFTP) connections")
            val cmd = command(conn, startPath)
            checkOpen()
            val c = connect(conn, cancellable(credentials()), sockets)
            client = c
            checkOpen()
            val s = try {
                c.startSession()
            } catch (e: Exception) {
                throw Ssh.networkError(conn, e)
            }
            session = s
            checkOpen()
            try {
                s.allocatePTY(TERM, cols.coerceAtLeast(1), rows.coerceAtLeast(1), 0, 0, emptyMap())
            } catch (e: ConnectionException) {
                if (!closed) Remote.recordShell(connectionId, false)
                throw FsException(FsError.UNSUPPORTED, "The server refused the interactive terminal request.", e)
            }
            checkOpen()
            val ch = try {
                if (cmd == null) s.startShell() else s.exec(cmd)
            } catch (e: ConnectionException) {
                if (!closed) Remote.recordShell(connectionId, false)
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
        val outputLock = Any()
        fun pump(stream: InputStream) {
            val buf = ByteArray(16 * 1024)
            try {
                while (!closed) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    if (n > 0) synchronized(outputLock) { if (!closed) onOutput(buf, n) }
                }
            } catch (_: Exception) {
                close()
            }
        }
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
                close()
            }
        }
        val cmd = ch as? Session.Command
        var stderr: Thread? = null
        try {
            cmd?.errorStream?.let { stream ->
                stderr = thread(name = "fx-ssh-err", isDaemon = true) { pump(stream) }
            }
            pump(ch.inputStream)
            stderr?.join()
            runCatching { ch.join(3, TimeUnit.SECONDS) }
            return cmd?.exitStatus ?: cmd?.exitSignal?.let { 128 + signalNumber(it.name) } ?: -1
        } finally {
            close()
            // A writer can be waiting for SSH channel window credit, even on normal EOF.
            writer.interrupt()
            stderr?.join()
            writer.join()
        }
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

    fun close() {
        val active = synchronized(lock) {
            if (closed) return
            closed = true
            queue.close()
            prompts.forEach { it.interrupt() }
            socket.also { socket = null }
        }
        if (active != null) thread(name = "fx-ssh-close", isDaemon = true) { runCatching { active.close() } }
    }

    private fun release(client: SSHClient?, session: Session?, channel: Channel?) {
        close()
        runCatching { channel?.close() }
        if (channel !== session) runCatching { session?.close() }
        runCatching { client?.disconnect() }
    }
}
