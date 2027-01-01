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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the shell and the explorer know of each other's folder. Every change is published as a whole. */
internal data class ShellFolder(
    /** Last directory confirmed by the shell itself (null until it reports). */
    val cwd: String? = null,
    /** Explorer request waiting for a safe boundary (idle prompt, empty command line). */
    val pending: String? = null,
    /** Why the most recent explorer request failed (cleared by the next success). */
    val error: String? = null,
    /** True once the shell confirmed the directory-sync integration is active. */
    val synced: Boolean = false,
    /** Grows whenever a request ends. A refused one can begin and end between two looks and changes nothing else. */
    val ended: Long = 0,
)

/**
 * A shell can't start in a folder that is gone, such as one in the cleared temporary folder, and
 * Restart would try the same one again.
 */
internal fun firstExisting(vararg folders: String): String? = folders.firstOrNull { File(it).isDirectory }

/** A tab's interactive shell. Owned by [TerminalRegistry] (process lifetime), not by any Activity. Main thread only. */
internal open class LocalShellSession(
    private val context: Context,
    private val startDir: String,
    private val shells: List<LocalShell> = LocalShell.ALL,
    private val onLifecycleChanged: () -> Unit,
    val kind: ShellKind = ShellKind.ANDROID,
    /** Where the tab's first shell of any kind started. */
    private val firstDir: String = startDir,
) {
    /** One try to run [shell] in [dir], from its preparation until its last process has ended. */
    private class Launch(val shell: LocalShell, val dir: String) {
        var transport: LocalPtyTransport? = null
        /** The shell's system is kept for it. */
        var entered = false
        /** True once the shell has shown a prompt, so what ends it later is no failed start. */
        @Volatile var prompted = false
        /** True once the shell has read the app's startup file. */
        @Volatile var reported = false
        var tooSlow = false
    }

    /** The screen; stays the same object across [restart]. */
    val terminal = TerminalSession()
    private val directory = LocalDirectorySync { id, path ->
        val shown = paths.let { if (it == null) path else it.inside(path) }
        shown != null && launch?.transport?.requestCd(id, shown) == true
    }
    val folder = directory.folder
    private val _exitCode = MutableStateFlow<Int?>(null)
    /** Non-null once the shell exited (negative: it could not be started). */
    val exitCode = _exitCode.asStateFlow()

    private var launch: Launch? = null
    private var initial = true
    private var restartIn: String? = null
    private var closed = false
    @Volatile private var paths: LinuxPaths? = null
    private val main by lazy { Handler(Looper.getMainLooper()) }

    /** True while a shell process is running. */
    val isAlive: Boolean get() = launch?.transport != null

    /** True while the system for the shell is being unpacked, and until that ends also after [close]. */
    val isPreparing: Boolean get() = launch != null && !isAlive

    init {
        terminal.addListener(object : TerminalSession.Listener {
            override fun onExit(code: Int) = onShellExit(code)
        })
    }

    /** Launch only after the view has measured the initial PTY size. */
    fun startIfNeeded() {
        if (closed || !initial) return
        initial = false
        start(startDir)
    }

    private fun start(dir: String, shell: LocalShell = shells.first()) {
        val next = Launch(shell, dir)
        launch = next
        shell.system?.let { return enter(next, it) }
        prepared(next, attempt { shell.prepare(context) })
    }

    private fun <T> attempt(block: () -> T): Result<T> = try { Result.success(block()) } catch (e: IOException) { Result.failure(e) }

    /** Away from the main thread, because the system may have to be unpacked, or is being removed. */
    private fun enter(next: Launch, system: ShellSystem) {
        // Nothing takes input yet, so the screen says why. The text is short enough for one line, which goes when the shell runs.
        terminal.printNotice("Starting Linux…")
        _exitCode.value = null
        // A folder that the user opens now is kept until the shell is ready.
        directory.start()
        thread(name = "linux-prepare") {
            var notice: String? = null
            val env = attempt {
                // After an installation or update of the app or a removal of the system.
                if (!system.ready(context)) onMain {
                    if (!closed) terminal.printNotice("${CLEAR_LINE}Preparing Linux…")
                }
                system.enter(context)
                next.entered = true
                notice = system.notice(context)
                next.shell.prepare(context)
            }
            onMain {
                if (!closed) {
                    terminal.printNotice(CLEAR_LINE)
                    if (env.isSuccess) notice?.let(terminal::printNotice)
                }
                prepared(next, env)
            }
        }
    }

    private fun prepared(next: Launch, env: Result<ShellEnvironment>) {
        if (!closed) env.onSuccess { return run(next, it) }
        end(next)
        env.onFailure { if (!closed) return cannotStart(next, it) }
        onLifecycleChanged()
    }

    private fun end(ended: Launch) {
        launch = null
        if (ended.entered) ended.shell.system?.leave(context)
    }

    private fun run(next: Launch, env: ShellEnvironment) {
        paths = env.paths
        val last = folder.value.cwd ?: next.dir
        val visible = env.paths == null || env.paths.inside(next.dir) != null
        val dir = firstExisting(if (visible) next.dir else last, last, startDir, firstDir) ?: File(context.filesDir, "home").path
        val transport = connect(env, dir) {
            next.reported = true
            if (it is ShellProtocol.Message.Idle) next.prompted = true
            directory.handle(env.paths?.outside(it) ?: it)
        }
        next.transport = transport
        _exitCode.value = null
        directory.start()
        if (env.requestFile == null) directory.unavailable()
        terminal.attach(transport)
        onLifecycleChanged()
        if (after(next.shell) != null) main.postDelayed({
            // The startup file reports before the user's config.fish runs, so silence means a hang.
            if (launch === next && !next.reported && !closed) {
                next.tooSlow = true
                terminal.close()
            }
        }, START_LIMIT_MS)
    }

    private fun cannotStart(failed: Launch, e: Throwable) {
        Log.e(TAG, "cannot start ${failed.shell.name}: ${e.message}")
        if (startAfter(failed)) return
        directory.stop()
        stopped(NOT_STARTED, "The local shell could not start. ${shortErrorText(e)}. Use Restart to try again.")
    }

    private fun stopped(code: Int, notice: String) {
        terminal.printNotice("\n[$notice]\n")
        _exitCode.value = code
        onLifecycleChanged()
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

    private fun after(shell: LocalShell) = shells.getOrNull(shells.indexOf(shell) + 1)

    /** Falls back to the next shell and says so. Returns false if there is none. */
    private fun startAfter(failed: Launch): Boolean {
        val next = after(failed.shell) ?: return false
        terminal.printNotice("\n[${failed.shell.name} could not start. This is ${next.name} instead.]\n")
        start(failed.dir, next)
        return true
    }

    /** Queues an absolute directory; applied only at an idle prompt, never typed into the terminal. */
    fun requestCd(path: String) {
        if (paths.let { it != null && it.inside(path) == null }) directory.refuse("Linux cannot see this folder")
        else directory.requestCd(path)
    }

    /** Starts a new shell in [dir], or in the last confirmed directory if the shell cannot start in [dir]. Never replays commands. */
    fun restart(dir: String) {
        if (closed || isPreparing) return
        if (isAlive) {
            restartIn = dir
            terminal.close()
        } else {
            terminal.printNotice("\n[Restarting shell]\n")
            start(dir)
        }
    }

    private fun onShellExit(code: Int) {
        val ended = launch ?: return
        val failure = ended.transport?.startupFailure
        val ioFailure = ended.transport?.ioFailure
        end(ended)
        directory.stop()
        if (closed) return onLifecycleChanged()
        restartIn?.let {
            restartIn = null
            terminal.printNotice("\n[Shell restarted]\n")
            return start(it)
        }
        if (ioFailure == null && !ended.prompted && (code != 0 || ended.tooSlow)) {
            Log.w(TAG, "${ended.shell.name} ended before its first prompt: status $code, ${failure ?: "started"}, too slow: ${ended.tooSlow}")
            if (startAfter(ended)) return
        }
        // Both name the failed system call, never a path.
        if (ioFailure != null) Log.w(TAG, "terminal I/O failed: ${ioFailure.message}")
        else if (failure != null) Log.w(TAG, "shell startup failed: $failure")
        stopped(code, when {
            ioFailure != null -> "The terminal lost its connection to the local shell. Use Restart to start a new one."
            code < 0 -> "The local shell could not start. Use Restart to try again."
            else -> "Shell exited with status $code"
        })
    }

    fun close() {
        if (closed) return
        closed = true
        _exitCode.value = CLOSED
        directory.stop(clearCwd = true)
        terminal.close()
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
    private val _folder = MutableStateFlow(ShellFolder())
    val folder = _folder.asStateFlow()
    private var now by _folder::value // written only under the lock

    private val lock = Any()
    private var nextRequestId = 1L
    private var pendingId = 0L
    /** From the start of a shell until its end or the loss of its report channel. */
    private var open = false

    fun start() = synchronized(lock) {
        open = true
        now = now.copy(error = null)
    }

    fun stop(clearCwd: Boolean = false) = synchronized(lock) {
        open = false
        end(error = null, cwd = if (clearCwd) null else now.cwd, synced = false)
    }

    fun unavailable() = synchronized(lock) {
        if (open) end("Shell directory sync is unavailable", synced = false)
        open = false
    }

    /** Readers stop before the transport can report exit or be replaced. */
    fun handle(message: ShellProtocol.Message): Unit = synchronized(lock) {
        if (!open) return
        if (message is ShellProtocol.Message.Ready) {
            if (now.synced) return
            if (message.version != ShellProtocol.VERSION) return unavailable()
            now = now.copy(synced = true)
            now.pending?.let { sendRequest(pendingId, it) }
            return
        }
        if (!now.synced) return
        when (message) {
            // The user went elsewhere, so an older failure says nothing about this folder.
            is ShellProtocol.Message.Cwd -> now = now.copy(cwd = message.path, error = null)
            is ShellProtocol.Message.CdOk ->
                if (message.id == pendingId) end(error = null, cwd = message.path) else now = now.copy(cwd = message.path)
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

    /** Does nothing for an older, superseded request. */
    fun resolve(id: Long, error: String?) = synchronized(lock) { if (id == pendingId) end(error) }

    private fun end(error: String?, cwd: String? = now.cwd, synced: Boolean = now.synced) {
        pendingId = 0
        now = ShellFolder(cwd, pending = null, error, synced, now.ended + 1)
    }

    fun requestCd(path: String): Unit = synchronized(lock) {
        when {
            !path.startsWith("/") || '\u0000' in path -> now = now.copy(error = "$path: not an absolute path")
            !open -> now = now.copy(error = "Shell directory sync is unavailable")
            now.pending == path -> Unit
            now.pending == null && now.cwd == path -> now = now.copy(error = null)
            else -> {
                pendingId = nextRequestId++
                now = now.copy(pending = path)
                if (now.synced) sendRequest(pendingId, path)
            }
        }
    }

    /** For a request that cannot even be sent. */
    fun refuse(reason: String) = synchronized(lock) { end(reason) }

    private fun sendRequest(id: Long, path: String) {
        if (!deliver(id, path)) resolve(id, "Could not queue directory request")
    }
}
