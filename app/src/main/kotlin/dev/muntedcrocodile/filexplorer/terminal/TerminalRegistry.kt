// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.content.Context
import android.os.Looper
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-level owner of the tabs' shell sessions, so they survive Activity recreation.
 * [TerminalService] keeps the process in the foreground while any shell is running.
 * Main thread only.
 */
object TerminalRegistry {
    private data class Key(val tabId: String, val kind: ShellKind)

    private val sessions = LinkedHashMap<Key, LocalShellSession>()
    /**
     * The kind each tab shows. A tab can keep a running shell of the other kind. The entry of a closed tab stays:
     * a pane that is still drawn would take its loss for a change and start another shell.
     */
    private val shown = mutableStateMapOf<String, ShellKind>()
    /** Where each tab's first shell started. */
    private val firstDirs = mutableMapOf<String, String>()
    // Hold closing sessions (and the service) until the transport has reaped its supervisor. One that
    // is still being prepared uses the temporary folder, so it is held too.
    private val retiring = mutableSetOf<LocalShellSession>()
    /** The terminal that the user sees. */
    private var onScreen: Key? = null
    private var appContext: Context? = null
    internal var temp: ShellTemp? = null // tests replace this and [create]
    internal var create: (Context, String, String, ShellKind, String, () -> Unit) -> LocalShellSession =
        { app, tabId, startDir, kind, firstDir, changed -> LocalShellSession(app, tabId, startDir, kind.shells, changed, kind, firstDir) }
    private val _liveCount = MutableStateFlow(0)

    /** Number of sessions whose shell is currently running. */
    val liveCount: StateFlow<Int> = _liveCount.asStateFlow()

    /** Clears what the shells of an earlier process left. Call it at the start of the app, before any shell. */
    fun start(context: Context) {
        checkMain()
        temp = ShellTemp(context.applicationContext.cacheDir).also { it.clear() }
    }

    /** Returns the session of the kind that the tab shows, ready to start in [startDir] after layout. */
    fun getOrStart(context: Context, tabId: String, startDir: String): ShellSession {
        checkMain()
        val key = Key(tabId, shown.getOrPut(tabId) { ShellKind.preferred(context) })
        sessions[key]?.let { return it }
        val app = context.applicationContext
        appContext = app
        val session = create(app, tabId, startDir, key.kind, firstDirs.getOrPut(tabId) { startDir }) { changed() }
        sessions[key] = session
        changed()
        return session
    }

    /**
     * Shows this kind in the tab, and first in new ones. A shell that runs keeps running. A new one starts
     * in the folder of the shell that showed before, or in [startDir].
     */
    fun choose(context: Context, tabId: String, kind: ShellKind, startDir: String) {
        checkMain()
        val folder = sessions[Key(tabId, kind(tabId))]?.cwd?.value ?: startDir
        shown[tabId] = kind
        ShellKind.prefer(context, kind)
        getOrStart(context, tabId, folder)
    }

    /** What the menu says about this kind of shell in the tab. */
    fun state(tabId: String, kind: ShellKind): String {
        val session = sessions[Key(tabId, kind)]
        return when {
            kind == kind(tabId) -> "On screen"
            session == null -> "Not started yet"
            session.exitCode.value == null -> "Still running"
            else -> "Stopped"
        }
    }

    /** The kind that the tab shows. Compose sees when it changes. */
    fun kind(tabId: String): ShellKind = shown[tabId] ?: ShellKind.ANDROID

    /** The session that the tab shows. */
    fun get(tabId: String): ShellSession? {
        checkMain()
        return sessions[Key(tabId, kind(tabId))]?.takeUnless { it.exitCode.value == LocalShellSession.CLOSED }
    }

    /** Every session of the tab, also one that is not shown. */
    fun all(tabId: String): List<ShellSession> {
        checkMain()
        return sessions.filterKeys { it.tabId == tabId }.values.toList()
    }

    /** False for a shell that was told to end, even before its process is gone. */
    fun isRunning(tabId: String) =
        all(tabId).any { it.terminal.isRunning && it.exitCode.value != LocalShellSession.CLOSED }

    /** True while a shell of this kind runs, starts or is still being stopped. */
    internal fun inUse(kind: ShellKind): Boolean {
        checkMain()
        return (retiring + sessions.values).any { it.kind == kind && (it.isAlive || it.isPreparing) }
    }

    /** Hangs up the tab's shells and forgets the sessions. */
    fun close(tabId: String) {
        checkMain()
        firstDirs.remove(tabId)
        val ending = sessions.keys.filter { it.tabId == tabId }.mapNotNull(sessions::remove)
        if (ending.isEmpty()) return
        ending.forEach(::retire)
        changed()
    }

    fun closeAll() {
        checkMain()
        // Keep CLOSED at tab scope across page switches and Activity recreation.
        // These sessions stay counted until reaped. Only tab removal forgets them.
        sessions.values.toList().forEach { it.close() }
        changed()
    }

    /** Starts the shell that the tab shows again, in the folder of the tab. A closed session never runs again, so a new one takes its place. */
    internal fun restart(context: Context, tabId: String, startDir: String): ShellSession {
        checkMain()
        val key = Key(tabId, kind(tabId))
        val closed = sessions[key]?.takeIf { it.exitCode.value == LocalShellSession.CLOSED }
            ?: return getOrStart(context, tabId, startDir).also { it.restart(startDir) }
        sessions.remove(key)
        retire(closed)
        changed()
        return getOrStart(context, tabId, startDir)
    }

    /**
     * Call it when the tab's terminal comes on screen. A shell that ended before is started again, once.
     * One that could not start stays, so that the user can read why.
     */
    internal fun entered(context: Context, tabId: String, startDir: String): ShellSession {
        checkMain()
        val key = Key(tabId, kind(tabId))
        val wasOnScreen = onScreen == key
        onScreen = key
        val exitCode = sessions[key]?.exitCode?.value
        return if (wasOnScreen || exitCode == null || exitCode == LocalShellSession.NOT_STARTED) getOrStart(context, tabId, startDir)
        else restart(context, tabId, startDir)
    }

    /** Call it when the terminal leaves the screen. [recreating]: Android only replaces the Activity, and the terminal is back at once. */
    internal fun left(recreating: Boolean) {
        checkMain()
        if (!recreating) onScreen = null
    }

    private fun retire(session: LocalShellSession) {
        if (session.isAlive || session.isPreparing) retiring += session
        session.close()
    }

    private fun changed() {
        retiring.removeAll { !it.isAlive && !it.isPreparing }
        val all = retiring + sessions.values
        val live = all.count { it.isAlive }
        _liveCount.value = live
        temp?.running(live + all.count { it.isPreparing })
        appContext?.let { TerminalService.sync(it, live) }
    }

    private fun checkMain() = check(Looper.myLooper() == Looper.getMainLooper()) { "TerminalRegistry is main-thread only" }
}
