// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.ConnectionException
import net.schmizz.sshj.connection.channel.Channel
import net.schmizz.sshj.connection.channel.direct.Session
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * An interactive SSH terminal: a real remote PTY plus an interactive shell (or a single PTY command
 * for tmux / a start folder), streaming output and window-size changes. Uses its own SSH connection,
 * independent of the file-browsing session pool.
 */
class SshShellTransport(
    private val connectionId: String,
    private val startPath: String?,
    /** The opening location's profile fingerprint. A null or different one is refused. */
    private val expectedFingerprint: String?,
    private val lookup: (String) -> Connection? = { Remote.store.get(it) },
    private val credentials: () -> RemoteCredentials = { Remote.credentials },
) {
    private var client: SSHClient? = null
    private var session: Session? = null
    @Volatile private var channel: Channel? = null
    @Volatile private var input: OutputStream? = null
    private val exited = AtomicBoolean()
    private val fence = Any()
    private val setup = RemoteCancellation(fence)
    private val sockets = RemoteSockets()
    private var started = false
    private var closing = false

    companion object {
        const val TERM = "xterm-256color"

        /** The PTY command for a connection, or null for a plain interactive shell request. */
        fun command(conn: Connection, startPath: String?): String? {
            val dir = startPath?.takeIf { it.isNotBlank() }
            val tmux = conn.tmuxSession.takeIf { it.isNotBlank() }
            return when {
                tmux != null -> buildString {
                    append("exec tmux new-session -A -s ").append(RemotePaths.shellQuote(tmux))
                    if (dir != null) append(" -c ").append(RemotePaths.shellQuote(dir))
                }
                dir != null -> "cd -- ${RemotePaths.shellQuote(dir)} && exec \"\${SHELL:-/bin/sh}\" -l"
                else -> null
            }
        }
    }

    /**
     * Connects, allocates the PTY and starts the shell. Blocks until the shell is running (it may
     * ask for a password or host-key trust), so call it off the main thread. Output is delivered on
     * a background thread; the buffer passed to [onOutput] is reused, so copy what you keep.
     * Throws [FsException] (UNSUPPORTED when the server refuses a terminal for this account).
     */
    fun start(cols: Int, rows: Int, onOutput: (ByteArray, Int) -> Unit, onExit: (Int) -> Unit) {
        synchronized(fence) {
            check(!started) { "Already started" }
            started = true
            ensureOpen()
        }
        val conn = lookup(connectionId) ?: throw FsException(FsError.NOT_FOUND, "This saved connection no longer exists")
        if (expectedFingerprint == null || conn.fingerprint != expectedFingerprint) {
            throw FsException(FsError.INVALID, "This connection changed. Reopen the folder to confirm the new server.")
        }
        if (!conn.terminalCapable) throw FsException(FsError.UNSUPPORTED, "A terminal is only available for SSH (SFTP) connections")
        try {
            val c = setup.run { Ssh.connect(conn, credentials(), sockets) }
            publish(c, { it.disconnect() }) { client = it }
            val s = c.startSession()
            publish(s, { it.close() }) { session = it }
            try {
                s.allocatePTY(TERM, cols.coerceAtLeast(1), rows.coerceAtLeast(1), 0, 0, emptyMap())
            } catch (e: ConnectionException) {
                recordRefusal(e, c.isConnected && c.transport.isRunning)
                throw FsException(FsError.UNSUPPORTED, "The server does not allow an interactive terminal for this account (it refused the terminal request).", e)
            }
            val cmd = command(conn, startPath)
            val ch = try {
                if (cmd == null) s.startShell() else s.exec(cmd)
            } catch (e: ConnectionException) {
                recordRefusal(e, c.isConnected && c.transport.isRunning)
                throw FsException(FsError.UNSUPPORTED, "The server does not allow a shell for this account (it refused to start one).", e)
            }
            publish(ch, { it.close() }) {
                channel = it
                input = it.outputStream
                Remote.recordShell(connectionId, true)
                (ch as? Session.Command)?.errorStream?.let { stream -> pump(stream, onOutput, onExit, primary = false) }
                pump(ch.inputStream, onOutput, onExit, primary = true)
            }
        } catch (e: Throwable) {
            close()
            if (e is FsException) throw e
            throw Ssh.networkError(conn, e)
        }
    }

    internal fun recordRefusal(error: ConnectionException, connected: Boolean) = synchronized(fence) {
        ensureOpen()
        Ssh.checkShellRefusal(error, connected)
        Remote.recordShell(connectionId, false)
    }

    private fun ensureOpen() {
        if (closing) throw FsException(FsError.DISCONNECTED, "Terminal closed during setup")
    }

    private fun <T> publish(resource: T, discard: (T) -> Unit, install: (T) -> Unit) {
        synchronized(fence) {
            if (!closing) {
                install(resource)
                return
            }
        }
        runCatching { discard(resource) }
        throw FsException(FsError.DISCONNECTED, "Terminal closed during setup")
    }

    private fun pump(stream: InputStream, onOutput: (ByteArray, Int) -> Unit, onExit: (Int) -> Unit, primary: Boolean) {
        Thread({
            val buf = ByteArray(16 * 1024)
            try {
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    if (n > 0) onOutput(buf, n)
                }
            } catch (_: Exception) {
                // Connection closed or lost; reported through onExit below.
            }
            if (primary) finish(onExit)
        }, if (primary) "ssh-terminal-out" else "ssh-terminal-err").apply { isDaemon = true }.start()
    }

    private fun finish(onExit: (Int) -> Unit) {
        val ch = channel
        runCatching { ch?.join(3, TimeUnit.SECONDS) }
        val status = (ch as? Session.Command)?.let { cmd ->
            cmd.exitStatus ?: cmd.exitSignal?.let { 128 + signalNumber(it.name) }
        } ?: -1
        close()
        if (exited.compareAndSet(false, true)) onExit(status)
    }

    private fun signalNumber(name: String) = when (name) {
        "HUP" -> 1; "INT" -> 2; "QUIT" -> 3; "KILL" -> 9; "SEGV" -> 11; "PIPE" -> 13; "ALRM" -> 14; "TERM" -> 15; else -> 0
    }

    fun write(bytes: ByteArray) {
        val out = input ?: return
        try {
            synchronized(out) { out.write(bytes); out.flush() }
        } catch (e: Exception) {
            throw FsException(FsError.DISCONNECTED, "The terminal connection was lost.", e)
        }
    }

    fun resize(cols: Int, rows: Int) {
        val sh = channel as? Session.Shell ?: return
        runCatching { sh.changeWindowDimensions(cols.coerceAtLeast(1), rows.coerceAtLeast(1), 0, 0) }
    }

    fun close() {
        val resources = synchronized(fence) {
            if (closing) return
            closing = true
            setup.cancel()
            input = null
            Triple(channel, session, client).also {
                channel = null
                session = null
                client = null
            }
        }
        sockets.close()
        runCatching { resources.first?.close() }
        runCatching { resources.second?.close() }
        runCatching { resources.third?.disconnect() }
    }
}
