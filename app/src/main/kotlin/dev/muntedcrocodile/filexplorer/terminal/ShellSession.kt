// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A tab's interactive shell. Owned by [TerminalRegistry] (process lifetime), not by any Activity. */
interface ShellSession {
    val id: String
    /** The screen; stays the same object across [restart]. Main-thread confined. */
    val terminal: TerminalSession
    /** Last directory confirmed by the shell itself (null until it reports). */
    val cwd: StateFlow<String?>
    /** Explorer request waiting for a safe boundary (idle prompt, empty command line). */
    val pendingCd: StateFlow<String?>
    /** Non-null once the shell exited (negative: it could not be started). */
    val exitCode: StateFlow<Int?>
    /** Why the most recent explorer request failed (cleared by the next success). */
    val lastCdError: StateFlow<String?>
    /** True once the shell confirmed the directory-sync integration is active. */
    val syncAvailable: StateFlow<Boolean>

    /** Queues an absolute directory; applied only at an idle prompt, never typed into the terminal. */
    fun requestCd(path: String)
    /** Starts a new shell in the last confirmed directory. Never replays commands. */
    fun restart()
    fun close()
}

internal class LocalShellSession(
    private val context: Context,
    override val id: String,
    private val startDir: String,
    private val onLifecycleChanged: () -> Unit,
) : ShellSession {

    override val terminal = TerminalSession()
    private val _cwd = MutableStateFlow<String?>(null)
    private val _pendingCd = MutableStateFlow<String?>(null)
    private val _exitCode = MutableStateFlow<Int?>(null)
    private val _lastCdError = MutableStateFlow<String?>(null)
    private val _syncAvailable = MutableStateFlow(false)
    override val cwd: StateFlow<String?> = _cwd.asStateFlow()
    override val pendingCd: StateFlow<String?> = _pendingCd.asStateFlow()
    override val exitCode: StateFlow<Int?> = _exitCode.asStateFlow()
    override val lastCdError: StateFlow<String?> = _lastCdError.asStateFlow()
    override val syncAvailable: StateFlow<Boolean> = _syncAvailable.asStateFlow()

    private val lock = Any()
    private var nextRequestId = 1L
    private var pendingId = 0L
    private var transport: LocalPtyTransport? = null
    private var sideWriter: ExecutorService? = null
    private var restartRequested = false
    private var closed = false

    /** True while a shell process is running. */
    val isAlive: Boolean get() = transport != null

    private val terminalListener = object : TerminalSession.Listener {
        override fun onExit(code: Int) = onShellExit(code)
    }

    init {
        terminal.addListener(terminalListener)
        start(startDir)
    }

    private fun start(dir: String) {
        val env = try {
            ShellEnvironment.prepare(context)
        } catch (e: IOException) {
            Log.e(TAG, "cannot start shell: ${e.message}")
            terminal.printNotice("\n[Cannot start the local shell: ${e.message}]\n")
            _exitCode.value = -1
            onLifecycleChanged()
            return
        }
        val workDir = dir.takeIf { File(it).isDirectory } ?: env.home.absolutePath
        val t = LocalPtyTransport(env.executable.absolutePath, env.argv, env.environment, workDir, withSideChannel = true)
        transport = t
        _exitCode.value = null
        _syncAvailable.value = false
        synchronized(lock) { pendingId = 0; _pendingCd.value = null }
        terminal.attach(t)
        if (transport !== t) return // spawn failed and exit was already handled
        val channel = t.sideChannel
        if (channel == null) {
            Log.w(TAG, "shell started without a sync channel")
        } else {
            sideWriter = Executors.newSingleThreadExecutor { r -> Thread(r, "FXTerminal-sync-write").apply { isDaemon = true } }
            Thread({ readReports(channel) }, "FXTerminal-sync-read").apply { isDaemon = true; start() }
        }
        onLifecycleChanged()
    }

    private fun readReports(channel: LocalPtyTransport.SideChannel) {
        val decoder = ShellProtocol.Decoder()
        val buffer = ByteArray(4096)
        while (true) {
            val n = channel.read(buffer)
            if (n < 0) break
            for (message in decoder.feed(buffer, 0, n)) handle(message)
        }
    }

    /** Called on the sync reader thread; StateFlow updates are thread safe. */
    private fun handle(message: ShellProtocol.Message) {
        when (message) {
            is ShellProtocol.Message.Ready -> _syncAvailable.value = message.version == ShellProtocol.VERSION
            is ShellProtocol.Message.Cwd -> _cwd.value = message.path
            is ShellProtocol.Message.CdOk -> {
                _cwd.value = message.path
                resolve(message.id, error = null)
            }
            is ShellProtocol.Message.CdError -> resolve(message.id, "${message.path}: ${describe(message.reason)}")
            is ShellProtocol.Message.CdSkipped -> resolve(message.id, error = null)
            else -> Unit
        }
    }

    private fun describe(reason: String) = when (reason) {
        "missing" -> "no such directory"
        "notdir" -> "not a directory"
        "denied" -> "permission denied"
        else -> "cd failed"
    }

    private fun resolve(id: Long, error: String?) {
        synchronized(lock) {
            if (id != pendingId) return // an older, superseded request
            pendingId = 0
            _pendingCd.value = null
            _lastCdError.value = error
        }
    }

    override fun requestCd(path: String) {
        if (!path.startsWith("/") || '\u0000' in path) {
            _lastCdError.value = "$path: not an absolute path"
            return
        }
        val t = transport
        val channel = t?.sideChannel
        if (t == null || channel == null) {
            _lastCdError.value = "$path: shell directory sync is not available"
            return
        }
        val id: Long
        synchronized(lock) {
            if (_pendingCd.value == path) return
            if (_pendingCd.value == null && _cwd.value == path) return
            id = nextRequestId++
            pendingId = id
            _pendingCd.value = path
        }
        val record = ShellProtocol.encodeCd(id, path)
        sideWriter?.execute {
            if (!channel.write(record)) {
                Log.w(TAG, "sync request not delivered")
                resolve(id, "$path: shell directory sync is not available")
            }
        }
    }

    override fun restart() {
        if (closed) return
        if (transport != null) {
            restartRequested = true
            terminal.close()
        } else {
            terminal.printNotice("\n[Restarting shell]\n")
            start(_cwd.value ?: startDir)
        }
    }

    private fun onShellExit(code: Int) {
        transport = null
        sideWriter?.shutdown()
        sideWriter = null
        _syncAvailable.value = false
        synchronized(lock) { pendingId = 0; _pendingCd.value = null }
        if (closed) return
        if (restartRequested) {
            restartRequested = false
            terminal.printNotice("\n[Shell restarted]\n")
            start(_cwd.value ?: startDir)
            return
        }
        terminal.printNotice(if (code < 0) "\n[Shell could not be started]\n" else "\n[Shell exited with status $code]\n")
        _exitCode.value = code
        onLifecycleChanged()
    }

    override fun close() {
        if (closed) return
        closed = true
        terminal.close() // hang-up; the transport closes its side channel when the shell exits
        terminal.removeListener(terminalListener)
        sideWriter?.shutdown()
        sideWriter = null
        synchronized(lock) { pendingId = 0; _pendingCd.value = null }
    }

    private companion object { const val TAG = "FXTerminal" }
}
