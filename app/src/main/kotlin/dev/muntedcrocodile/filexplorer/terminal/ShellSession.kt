// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import dev.muntedcrocodile.filexplorer.fs.shortErrorText
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine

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
    /** Grows whenever an explorer request ends, whatever its result. */
    val endedRequests: StateFlow<Long>

    /** Queues an absolute directory; applied only at an idle prompt, never typed into the terminal. */
    fun requestCd(path: String)
    /** Launch only after the view has measured the initial PTY size. */
    fun startIfNeeded()
    /** Starts a new shell in [dir], or in the last confirmed directory if the shell cannot start in [dir]. Never replays commands. */
    fun restart(dir: String)
    fun close()
}

/**
 * Tells when to look at the session again. A refused request can begin and end between two looks and then leaves the
 * other states as they were, so only [ShellSession.endedRequests] shows it.
 */
internal fun ShellSession.changes(): Flow<Unit> = combine(cwd, pendingCd, syncAvailable, endedRequests) { _, _, _, _ -> }

/**
 * A shell can't start in a folder that is gone, such as one in the cleared temporary folder, and
 * Restart would try the same one again.
 */
internal fun firstExisting(vararg folders: String): String? = folders.firstOrNull { File(it).isDirectory }

internal open class LocalShellSession(
    private val context: Context,
    override val id: String,
    private val startDir: String,
    private val shells: List<LocalShell> = LocalShell.ALL,
    private val onLifecycleChanged: () -> Unit,
    val kind: ShellKind = ShellKind.ANDROID,
    /** Where the tab's first shell of any kind started. */
    private val firstDir: String = startDir,
) : ShellSession {

    override val terminal = TerminalSession()
    private val directory = LocalDirectorySync { id, path ->
        val shown = paths.let { if (it == null) path else it.inside(path) }
        shown != null && transport?.requestCd(id, shown) == true
    }
    private val _exitCode = MutableStateFlow<Int?>(null)
    override val exitCode = _exitCode.asStateFlow()
    override val cwd = directory.cwd
    override val pendingCd = directory.pendingCd
    override val lastCdError = directory.lastCdError
    override val syncAvailable = directory.syncAvailable
    override val endedRequests = directory.endedRequests

    private var transport: LocalPtyTransport? = null
    private var initial = true
    private var folder = startDir // of the shell that runs or was tried last
    private var restartRequested = false
    private var preparing = false
    /** The system that the running shell uses, until its last process has ended. */
    private var system: ShellSystem? = null
    private var closed = false
    @Volatile private var paths: LinuxPaths? = null
    private val main by lazy { Handler(Looper.getMainLooper()) }

    /** The shell that runs or was tried last. */
    private var shell = shells.first()
    /** True once the shell has shown a prompt, so what ends it later is no failed start. */
    @Volatile private var prompted = false
    /** True once the shell has read the app's startup file. */
    @Volatile private var reported = false
    private var tooSlow = false

    /** True while a shell process is running. */
    val isAlive: Boolean get() = transport != null

    /** True while the system for the shell is being unpacked, and until that ends also after [close]. */
    val isPreparing: Boolean get() = preparing

    private val terminalListener = object : TerminalSession.Listener {
        override fun onExit(code: Int) = onShellExit(code)
    }

    init {
        terminal.addListener(terminalListener)
    }

    override fun startIfNeeded() {
        if (closed || !initial) return
        initial = false
        start(startDir)
    }

    private fun start(dir: String, choice: LocalShell = shells.first()) {
        folder = dir
        shell = choice
        choice.system?.let { return enter(it, dir, choice) }
        run(dir, try {
            choice.prepare(context)
        } catch (e: IOException) {
            return cannotStart(dir, choice, e)
        })
    }

    private fun run(dir: String, env: ShellEnvironment) {
        paths = env.paths
        val last = cwd.value ?: dir
        val visible = env.paths == null || env.paths.inside(dir) != null
        val t = connect(env, firstExisting(if (visible) dir else last, last, startDir, firstDir) ?: File(context.filesDir, "home").path) {
            reported = true
            if (it is ShellProtocol.Message.Idle) prompted = true
            directory.handle(env.paths?.outside(it) ?: it)
        }
        transport = t
        prompted = false
        reported = false
        tooSlow = false
        _exitCode.value = null
        directory.start()
        if (env.requestFile == null) directory.unavailable()
        terminal.attach(t)
        onLifecycleChanged()
        if (nextShell() != null) main.postDelayed({
            // The startup file reports before the user's config.fish runs, so silence means a hang.
            if (transport === t && !reported && !closed) {
                tooSlow = true
                terminal.close()
            }
        }, START_LIMIT_MS)
    }

    private fun cannotStart(dir: String, choice: LocalShell, e: IOException) {
        Log.e(TAG, "cannot start ${choice.name}: ${e.message}")
        if (startNext(dir)) return
        directory.stop()
        terminal.printNotice("\n[The local shell could not start. ${shortErrorText(e)}. Use Restart to try again.]\n")
        _exitCode.value = NOT_STARTED
        onLifecycleChanged()
    }

    /** Away from the main thread, because the system may have to be unpacked, or is being removed. */
    private fun enter(system: ShellSystem, dir: String, choice: LocalShell) {
        preparing = true
        // Nothing takes input yet, so the screen says why. The text is short enough for one line, which goes when the shell runs.
        terminal.printNotice("Starting Linux…")
        _exitCode.value = null
        // A folder that the user opens now is kept until the shell is ready.
        directory.start()
        thread(name = "linux-prepare") {
            var entered = false
            var notice: String? = null
            var failure: IOException? = null
            val env = try {
                // After an installation or update of the app or a removal of the system.
                if (!system.ready(context)) onMain {
                    if (!closed) terminal.printNotice("${CLEAR_LINE}Preparing Linux…")
                }
                system.enter(context)
                entered = true
                notice = system.notice(context)
                choice.prepare(context)
            } catch (e: IOException) {
                failure = e
                null
            }
            onMain {
                preparing = false
                if (!closed) terminal.printNotice(CLEAR_LINE)
                if (entered && !closed && env != null) {
                    this.system = system
                    notice?.let(terminal::printNotice)
                    run(dir, env)
                } else {
                    if (entered) system.leave(context)
                    if (closed) onLifecycleChanged() else cannotStart(dir, choice, failure ?: IOException("no system"))
                }
            }
        }
    }

    protected open fun onMain(action: () -> Unit) {
        main.post(action)
    }

    protected open fun connect(env: ShellEnvironment, dir: String, onReport: (ShellProtocol.Message) -> Unit) =
        LocalPtyTransport(
            env.executable.absolutePath, env.argv(dir), env.environment, dir, withSideChannel = env.requestFile != null,
            requestFile = env.requestFile,
            onReport = onReport,
            onSyncLost = directory::unavailable,
            onRequestFailed = { directory.resolve(it, "Could not deliver directory request") },
            onInputRejected = {
                Toast.makeText(context, "Terminal input full. Input discarded.", Toast.LENGTH_SHORT).show()
            },
        )

    private fun nextShell() = shells.getOrNull(shells.indexOf(shell) + 1)

    /** Falls back to the next shell and says so. Returns false if there is none. */
    private fun startNext(dir: String): Boolean {
        val next = nextShell() ?: return false
        terminal.printNotice("\n[${shell.name} could not start. This is ${next.name} instead.]\n")
        start(dir, next)
        return true
    }

    override fun requestCd(path: String) {
        if (paths.let { it != null && it.inside(path) == null }) directory.refuse("Linux cannot see this folder")
        else directory.requestCd(path)
    }

    override fun restart(dir: String) {
        if (closed || preparing) return
        if (transport != null) {
            folder = dir
            restartRequested = true
            terminal.close()
        } else {
            terminal.printNotice("\n[Restarting shell]\n")
            start(dir)
        }
    }

    private fun onShellExit(code: Int) {
        val failure = transport?.startupFailure
        val ioFailure = transport?.ioFailure
        transport = null
        system?.leave(context)
        system = null
        directory.stop()
        if (closed) {
            terminal.removeListener(terminalListener)
            onLifecycleChanged()
            return
        }
        if (restartRequested) {
            restartRequested = false
            terminal.printNotice("\n[Shell restarted]\n")
            start(folder)
            return
        }
        if (ioFailure == null && !prompted && (code != 0 || tooSlow)) {
            Log.w(TAG, "${shell.name} ended before its first prompt: status $code, ${failure ?: "started"}, too slow: $tooSlow")
            if (startNext(folder)) return
        }
        // Both name the failed system call, never a path.
        if (ioFailure != null) Log.w(TAG, "terminal I/O failed: ${ioFailure.message}")
        else if (failure != null) Log.w(TAG, "shell startup failed: $failure")
        terminal.printNotice(when {
            ioFailure != null -> "\n[The terminal lost its connection to the local shell. Use Restart to start a new one.]\n"
            code < 0 -> "\n[The local shell could not start. Use Restart to try again.]\n"
            else -> "\n[Shell exited with status $code]\n"
        })
        _exitCode.value = code
        onLifecycleChanged()
    }

    override fun close() {
        if (closed) return
        closed = true
        _exitCode.value = CLOSED
        directory.stop(clearCwd = true)
        terminal.close()
        if (!isAlive) terminal.removeListener(terminalListener)
    }

    companion object {
        const val CLOSED = -2
        const val NOT_STARTED = -1
        private const val CLEAR_LINE = "\r\u001b[K"
        private const val START_LIMIT_MS = 15_000L
        private const val TAG = "FXTerminal"
    }
}

/** A single outstanding request, gated on the root shell's ready record. */
internal class LocalDirectorySync(private val deliver: (Long, String) -> Boolean) {
    private val _cwd = MutableStateFlow<String?>(null)
    private val _pendingCd = MutableStateFlow<String?>(null)
    private val _lastCdError = MutableStateFlow<String?>(null)
    private val _syncAvailable = MutableStateFlow(false)
    private val _endedRequests = MutableStateFlow(0L)
    val cwd: StateFlow<String?> = _cwd.asStateFlow()
    val pendingCd: StateFlow<String?> = _pendingCd.asStateFlow()
    val lastCdError: StateFlow<String?> = _lastCdError.asStateFlow()
    val syncAvailable: StateFlow<Boolean> = _syncAvailable.asStateFlow()
    val endedRequests: StateFlow<Long> = _endedRequests.asStateFlow()

    private val lock = Any()
    private var nextRequestId = 1L
    private var pendingId = 0L
    private var closed = true
    private var syncLost = false

    fun start() = synchronized(lock) {
        closed = false
        syncLost = false
        _lastCdError.value = null
    }

    fun stop(clearCwd: Boolean = false) = synchronized(lock) {
        closed = true
        _syncAvailable.value = false
        end(error = null)
        if (clearCwd) _cwd.value = null
    }

    fun unavailable() {
        synchronized(lock) {
            if (closed) return
            syncLost = true
            _syncAvailable.value = false
            end("Shell directory sync is unavailable")
        }
    }

    /** Readers stop before the transport can report exit or be replaced. */
    fun handle(message: ShellProtocol.Message): Unit = synchronized(lock) {
        if (closed || syncLost) return
        if (message is ShellProtocol.Message.Ready) {
            if (_syncAvailable.value) return
            if (message.version != ShellProtocol.VERSION) return unavailable()
            _syncAvailable.value = true
            _pendingCd.value?.let { sendRequest(pendingId, it) }
            return
        }
        if (!_syncAvailable.value) return
        when (message) {
            is ShellProtocol.Message.Cwd -> {
                _cwd.value = message.path
                // The user went elsewhere, so an older failure says nothing about this folder.
                _lastCdError.value = null
            }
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
        // The shell cannot tell these two apart.
        "missing" -> "no such directory, or no permission to see it"
        "notdir" -> "not a directory"
        "denied" -> "permission denied"
        else -> "cd failed"
    }

    fun resolve(id: Long, error: String?) {
        synchronized(lock) {
            if (id != pendingId) return // an older, superseded request
            end(error)
        }
    }

    /** The reason comes first, so that whoever sees the end of a request also sees why. */
    private fun end(error: String?) {
        _lastCdError.value = error
        pendingId = 0
        _pendingCd.value = null
        _endedRequests.value++
    }

    fun requestCd(path: String) {
        if (!path.startsWith("/") || '\u0000' in path) {
            _lastCdError.value = "$path: not an absolute path"
            return
        }
        synchronized(lock) {
            if (closed || syncLost) {
                _lastCdError.value = "Shell directory sync is unavailable"
                return
            }
            if (_pendingCd.value == path) return
            if (_pendingCd.value == null && _cwd.value == path) {
                _lastCdError.value = null
                return
            }
            pendingId = nextRequestId++
            _pendingCd.value = path
            if (_syncAvailable.value) sendRequest(pendingId, path)
        }
    }

    /** For a request that cannot even be sent. */
    fun refuse(reason: String) = synchronized(lock) { end(reason) }

    private fun sendRequest(id: Long, path: String) {
        if (!deliver(id, path)) resolve(id, "Could not queue directory request")
    }
}
