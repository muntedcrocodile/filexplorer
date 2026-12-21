// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.remote.SshShellTransport
import dev.muntedcrocodile.filexplorer.ui.Fx
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.Executors

/** Adapts the remote package's SSH PTY channel to the terminal module's transport interface. */
private class SshTransport(private val ssh: SshShellTransport, private val error: MutableStateFlow<String?>) : TerminalTransport {
    // Network writes happen off the caller's thread, in order.
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "fx-ssh-io").apply { isDaemon = true } }

    override fun start(cols: Int, rows: Int, onOutput: (bytes: ByteArray, length: Int) -> Unit, onExit: (code: Int) -> Unit) {
        io.execute {
            try {
                ssh.start(cols, rows, onOutput, onExit)
            } catch (e: Exception) {
                error.value = (e as? FsException)?.userMessage ?: e.message ?: e.javaClass.simpleName
                onExit(-1)
            }
        }
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        val copy = bytes.copyOfRange(offset, offset + length)
        io.execute { runCatching { ssh.write(copy) }.onFailure { error.value = it.message } }
    }

    override fun resize(cols: Int, rows: Int) { io.execute { ssh.resize(cols, rows) } }

    override fun close() {
        // Disconnect from another thread so a blocked start/write is interrupted.
        Thread({ ssh.close() }, "fx-ssh-close").start()
        io.shutdown()
    }
}

/** An SSH terminal session owned by a tab (one per tab and connection). */
class SshSession internal constructor(val connectionId: String, val fingerprint: String?, private val startPath: String?) {
    val terminal = TerminalSession()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error
    private val _exit = MutableStateFlow<Int?>(null)
    val exitCode: StateFlow<Int?> = _exit

    init {
        terminal.addListener(object : TerminalSession.Listener {
            override fun onExit(code: Int) { _exit.value = code }
        })
        start()
    }

    private fun start() {
        _error.value = null
        _exit.value = null
        terminal.attach(SshTransport(SshShellTransport(connectionId, startPath, fingerprint), _error))
    }

    fun restart() { if (!terminal.isRunning) start() }
    fun close() { terminal.close() }
}

/** Process-level SSH sessions keyed by tab; main thread only. */
object SshSessions {
    private val sessions = HashMap<String, SshSession>()

    fun getOrStart(tabId: String, location: Location.Remote): SshSession {
        sessions[tabId]?.let {
            if (it.connectionId == location.connectionId && it.fingerprint == location.fingerprint) return it else it.close()
        }
        return SshSession(location.connectionId, location.fingerprint, location.path).also { sessions[tabId] = it }
    }

    fun get(tabId: String): SshSession? = sessions[tabId]
    fun close(tabId: String) { sessions.remove(tabId)?.close() }
}

/** Terminal pane for an SFTP tab: a real remote PTY shell over SSH. */
@Composable
fun SshTerminalPane(tabId: String, location: Location.Remote, modifier: Modifier = Modifier) {
    val session = remember(tabId, location.connectionId, location.fingerprint) { SshSessions.getOrStart(tabId, location) }
    val error by session.error.collectAsState()
    val exit by session.exitCode.collectAsState()
    Column(modifier.background(Fx.bg).imePadding()) {
        Text("SSH ${location.label} · started in ${location.path} · not synchronised with the explorer",
            color = Fx.muted, fontSize = 10.sp, maxLines = 1,
            modifier = Modifier.fillMaxWidth().background(Fx.panel2).padding(horizontal = 8.dp, vertical = 3.dp))
        error?.let { Text(it, color = Fx.danger, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)) }
        exit?.let { code ->
            Row(Modifier.fillMaxWidth().background(Fx.panel).padding(horizontal = 8.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (code < 0) "Disconnected" else "Remote shell exited with status $code", color = Fx.warn, fontSize = 11.sp, modifier = Modifier.weight(1f))
                Text("Reconnect", color = Fx.accent, fontSize = 11.sp, modifier = Modifier.clickable { session.restart() }.padding(4.dp))
            }
        }
        AndroidView(factory = { ctx -> TerminalWorkspace(ctx).also { it.bind(session.terminal) } },
            update = { it.bind(session.terminal) }, modifier = Modifier.weight(1f).fillMaxWidth())
    }
}

/** Whether a terminal can serve this remote location (null reason when it can). */
fun remoteTerminalUnavailable(location: Location.Remote): String? =
    if (Remote.shellAvailability(location.connectionId) == false) Remote.shellUnavailableReason(location.connectionId) else null
