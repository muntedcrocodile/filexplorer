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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.fs.visibleText
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.remote.Ssh
import dev.muntedcrocodile.filexplorer.remote.SshShellTransport
import dev.muntedcrocodile.filexplorer.ui.Fx
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Adapts the remote package's SSH PTY channel to the terminal module's transport interface. */
internal class SshTransport(
    private val ssh: SshShellTransport,
    private val error: MutableStateFlow<String?>,
    /** Set once the server has started the shell. */
    private val connected: MutableStateFlow<Boolean>,
) : TerminalTransport {
    override fun start(cols: Int, rows: Int, onOutput: (ByteArray, Int) -> Unit, onExit: (Int) -> Unit) {
        thread(name = "fx-ssh-start", isDaemon = true) {
            val exited = AtomicBoolean()
            try {
                ssh.start(cols, rows, { bytes, length ->
                    connected.value = true // Output can arrive before start returns.
                    onOutput(bytes, length)
                }) { code ->
                    exited.set(true)
                    ssh.ioFailure?.let { error.value = it }
                    onExit(code)
                }
                // A cancelled start returns too, but only after it has reported its exit.
                if (!exited.get()) connected.value = true
            } catch (e: Exception) {
                error.value = Ssh.failureText(e, "SSH terminal")
                onExit(-1)
            }
        }
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (!ssh.write(bytes, offset, length)) error.value = "Terminal input full. Input discarded."
    }

    override fun resize(cols: Int, rows: Int) = ssh.resize(cols, rows)
    override fun close() = ssh.close()
}

/** An SSH terminal session owned by a tab (one per tab and connection). */
class SshSession internal constructor(
    val connectionId: String, val fingerprint: String?, val startPath: String?,
    private val transport: (MutableStateFlow<String?>, MutableStateFlow<Boolean>) -> TerminalTransport = { error, connected ->
        SshTransport(SshShellTransport(connectionId, startPath, fingerprint), error, connected)
    },
) {
    val terminal = TerminalSession()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error
    private val _exit = MutableStateFlow<Int?>(null)
    val exitCode: StateFlow<Int?> = _exit
    private val _connected = MutableStateFlow(false)
    /** True once the server has started the shell. Stays true after it ends, until [restart]. */
    val connected: StateFlow<Boolean> = _connected

    /** True while the remote shell runs: not while still connecting, and not after it ended. */
    val isLive: Boolean get() = terminal.isRunning && _connected.value

    init {
        terminal.addListener(object : TerminalSession.Listener {
            override fun onExit(code: Int) { _exit.value = code }
        })
        start()
    }

    private fun start() {
        _error.value = null
        _exit.value = null
        _connected.value = false
        terminal.attach(transport(_error, _connected))
    }

    fun restart() { if (!terminal.isRunning) start() }

    /**
     * Whether the shell ran and then ended. Only then does the server report a status. A lost connection, a failed or
     * cancelled sign-in and a refused key or permission leave a negative one, and may ask the user again.
     */
    internal val hasEnded: Boolean get() = _connected.value && (_exit.value ?: -1) >= 0

    fun close() { terminal.close() }
}

/** Process-level SSH sessions keyed by tab; main thread only. */
object SshSessions {
    private val sessions = HashMap<String, SshSession>()

    private fun serves(session: SshSession, location: Location.Remote) =
        session.connectionId == location.connectionId && session.fingerprint == location.fingerprint

    /** Whether [getOrStart] for [location] would end a live shell in [session], the tab's current one. */
    internal fun endsLiveShell(session: SshSession?, location: Location.Remote): Boolean =
        session != null && session.isLive && !serves(session, location)

    /** Ends the tab's session on any other connection; ask first when [endsLiveShell]. */
    fun getOrStart(tabId: String, location: Location.Remote): SshSession {
        sessions[tabId]?.let { if (serves(it, location)) return it else it.close() }
        return SshSession(location.connectionId, location.fingerprint, location.path).also { sessions[tabId] = it }
    }

    /** The tab whose SSH terminal is on screen. */
    private var onScreen: String? = null

    /** Call it when the [session] of the tab comes on screen. A shell that ended before is started again, once. */
    internal fun entered(tabId: String, session: SshSession) {
        val wasOnScreen = onScreen == tabId
        onScreen = tabId
        if (!wasOnScreen && session.hasEnded) session.restart()
    }

    /**
     * Call it when another page or tab takes the place of the terminal. [activityEnded]: only the Activity went away, as
     * when the phone is turned or Android needs the memory. The user finds the same terminal again.
     */
    internal fun left(activityEnded: Boolean) { if (!activityEnded) onScreen = null }

    fun get(tabId: String): SshSession? = sessions[tabId]
    fun close(tabId: String) { sessions.remove(tabId)?.close() }
}

/** What the pane says about a session that has no running shell, or null while one runs. */
internal fun sshStatus(address: String, connected: Boolean, exit: Int?): String? = when {
    exit == null -> if (connected) null else "Connecting to $address…"
    exit >= 0 -> "Remote shell exited with status $exit"
    connected -> "Disconnected"
    else -> "Could not connect"
}

/**
 * Tells [SshSessions] when the terminal comes on screen and leaves it. Going to the home screen and coming back is
 * neither: a new shell could ask for the password, and the user only came back to the app.
 * False until a shell that ended before has been started again, so that its end does not flash up.
 */
@Composable
internal fun sshTerminalEntered(tabId: String, session: SshSession): Boolean {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var entered by remember(session) { mutableStateOf(false) }
    DisposableEffect(session) {
        SshSessions.entered(tabId, session)
        entered = true
        onDispose { SshSessions.left(activityEnded = lifecycle.currentState == Lifecycle.State.DESTROYED) }
    }
    return entered
}

/** Terminal pane for an SFTP tab: a real remote PTY shell over SSH. */
@Composable
fun SshTerminalPane(tabId: String, location: Location.Remote, modifier: Modifier = Modifier, low: Boolean = false) {
    val session = remember(tabId, location.connectionId, location.fingerprint) { SshSessions.getOrStart(tabId, location) }
    val error by session.error.collectAsState()
    val exit by session.exitCode.collectAsState()
    val connected by session.connected.collectAsState()
    val entered = sshTerminalEntered(tabId, session)
    Column(modifier.background(Fx.bg).imePadding()) {
        if (!low) Text("SSH ${location.label} · Start folder: ${visibleName(session.startPath.toString())} · not synchronised with the explorer",
            color = Fx.muted, fontSize = 10.sp, maxLines = 1,
            modifier = Modifier.fillMaxWidth().background(Fx.panel2).padding(horizontal = 8.dp, vertical = 3.dp))
        error?.let { Text(visibleText(it), color = Fx.danger, fontSize = 11.sp, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.padding(horizontal = 8.dp, vertical = 3.dp)) }
        sshStatus(location.label, connected, exit)?.takeIf { entered }?.let { status ->
            Row(Modifier.fillMaxWidth().background(Fx.panel).semantics { liveRegion = LiveRegionMode.Polite }.padding(horizontal = 8.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(status, color = if (exit == null) Fx.muted else Fx.warn, fontSize = 11.sp, modifier = Modifier.weight(1f))
                if (exit != null) Text("Reconnect", color = Fx.accent, fontSize = 11.sp,
                    modifier = Modifier.clickable(role = Role.Button) { session.restart() }.padding(4.dp))
            }
        }
        TerminalArea(Modifier.weight(1f).fillMaxWidth(), low) { it.bind(session.terminal) }
    }
}

/** Whether a terminal can serve this remote location (null reason when it can). */
fun remoteTerminalUnavailable(location: Location.Remote): String? =
    if (Remote.shellAvailability(location.connectionId) == false) Remote.shellUnavailableReason(location.connectionId) else null
