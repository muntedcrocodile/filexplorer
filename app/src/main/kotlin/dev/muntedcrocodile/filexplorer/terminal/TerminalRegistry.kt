// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.content.Context
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-level owner of the tabs' shell sessions, so they survive Activity recreation.
 * [TerminalService] keeps the process in the foreground while any shell is running.
 * Main thread only.
 */
internal object TerminalRegistry {
    /**
     * The local shells of a tab. It can keep a running one of the kind that it does not show. The record of a closed
     * tab stays: a pane that is still drawn would take its loss for a change and start another shell.
     */
    private class Tab(kind: ShellKind) {
        /** The kind that the tab shows. Compose sees when it changes. */
        var kind by mutableStateOf(kind)
        /** Where the tab's first shell started. */
        var firstDir: String? = null
        val sessions = LinkedHashMap<ShellKind, LocalShellSession>()
        val shown get() = sessions[kind]
    }

    private val tabs = mutableStateMapOf<String, Tab>()
    /** Sessions that left their tab. Each stays here until its shell is prepared or the transport has reaped its supervisor. */
    private val retiring = mutableSetOf<LocalShellSession>()
    /** The terminal that the user sees. */
    private var onScreen: Pair<String, ShellKind>? = null
    private var appContext: Context? = null
    internal var temp: ShellTemp? = null // tests replace this and [create]
    internal var create: (Context, String, ShellKind, String, () -> Unit) -> LocalShellSession =
        { app, startDir, kind, firstDir, changed -> LocalShellSession(app, startDir, kind.shells, changed, kind, firstDir) }
    private val _liveCount = MutableStateFlow(0)

    /** Number of sessions whose shell is currently running. */
    val liveCount: StateFlow<Int> = _liveCount.asStateFlow()

    /** Clears what the shells of an earlier process left. Call it at the start of the app, before any shell. */
    fun start(context: Context) {
        checkMain()
        temp = ShellTemp(context.applicationContext.cacheDir).also { it.clear() }
    }

    private fun tab(context: Context, tabId: String): Tab {
        checkMain()
        return tabs.getOrPut(tabId) { Tab(ShellKind.preferred(context)) }
    }

    /** Returns the session of the kind that the tab shows, ready to start in [startDir] after layout. */
    fun getOrStart(context: Context, tabId: String, startDir: String): LocalShellSession {
        val tab = tab(context, tabId)
        return tab.sessions.getOrPut(tab.kind) {
            val app = context.applicationContext
            appContext = app
            create(app, startDir, tab.kind, tab.firstDir ?: startDir.also { tab.firstDir = it }, ::changed)
        }
    }

    /**
     * Shows this kind in the tab, and first in new ones. A shell that runs keeps running. A new one starts
     * in the folder of the shell that showed before, or in [startDir].
     */
    fun choose(context: Context, tabId: String, kind: ShellKind, startDir: String) {
        val tab = tab(context, tabId)
        val folder = tab.shown?.folder?.value?.cwd ?: startDir
        tab.kind = kind
        ShellKind.prefer(context, kind)
        getOrStart(context, tabId, folder)
    }

    /** What the menu says about this kind of shell in the tab. */
    fun state(tabId: String, kind: ShellKind): String {
        val session = tabs[tabId]?.sessions?.get(kind)
        return when {
            kind == kind(tabId) -> "On screen"
            session == null -> "Not started yet"
            session.exitCode.value == null -> "Still running"
            else -> "Stopped"
        }
    }

    fun kind(tabId: String): ShellKind = tabs[tabId]?.kind ?: ShellKind.ANDROID

    /** The session that the tab shows. */
    fun get(tabId: String): LocalShellSession? {
        checkMain()
        return tabs[tabId]?.shown?.takeUnless { it.exitCode.value == LocalShellSession.CLOSED }
    }

    /** Every session of the tab, also one that is not shown. */
    fun all(tabId: String): List<LocalShellSession> {
        checkMain()
        return tabs[tabId]?.sessions?.values.orEmpty().toList()
    }

    /** False for a shell that was told to end, even before its process is gone. */
    fun isRunning(tabId: String) =
        all(tabId).any { it.terminal.isRunning && it.exitCode.value != LocalShellSession.CLOSED }

    /** True while a shell of this kind runs, starts or is still being stopped. */
    fun inUse(kind: ShellKind): Boolean {
        checkMain()
        return held().any { it.kind == kind }
    }

    /** Hangs up the tab's shells and forgets the sessions. */
    fun close(tabId: String) {
        val ending = all(tabId)
        retiring += ending
        tabs[tabId]?.firstDir = null
        tabs[tabId]?.sessions?.clear()
        ending.forEach { it.close() }
        changed()
    }

    /** The sessions stay CLOSED across page switches and Activity recreation. Only the end of the tab forgets them. */
    fun closeAll() {
        checkMain()
        tabs.keys.toList().flatMap(::all).forEach { it.close() }
        changed()
    }

    /** Starts the shell that the tab shows again, in the folder of the tab. A closed session never runs again, so a new one takes its place. */
    fun restart(context: Context, tabId: String, startDir: String): LocalShellSession {
        val session = getOrStart(context, tabId, startDir)
        if (session.exitCode.value != LocalShellSession.CLOSED) return session.also { it.restart(startDir) }
        retiring += session
        tabs[tabId]?.sessions?.remove(kind(tabId))
        return getOrStart(context, tabId, startDir)
    }

    /**
     * Call it when the tab's terminal comes on screen. A shell that ended before is started again, once.
     * One that could not start stays, so that the user can read why.
     */
    fun entered(context: Context, tabId: String, startDir: String): LocalShellSession {
        val session = getOrStart(context, tabId, startDir)
        val entered = tabId to kind(tabId)
        val wasOnScreen = onScreen == entered
        onScreen = entered
        val exitCode = session.exitCode.value
        return if (wasOnScreen || exitCode == null || exitCode == LocalShellSession.NOT_STARTED) session
        else restart(context, tabId, startDir)
    }

    /** Call it when the terminal leaves the screen. [recreating]: Android only replaces the Activity, and the terminal is back at once. */
    fun left(recreating: Boolean) {
        checkMain()
        if (!recreating) onScreen = null
    }

    /** The sessions that keep the temporary folder and the Linux system: their shell is being prepared, runs or is not reaped yet. */
    private fun held() = (retiring + tabs.values.flatMap { it.sessions.values }).filter { it.isAlive || it.isPreparing }

    /** A session calls it whenever its shell runs, is gone or could not be prepared. */
    private fun changed() {
        val held = held()
        retiring.retainAll(held.toSet())
        val live = held.count { it.isAlive }
        _liveCount.value = live
        temp?.running(held.size)
        appContext?.let { TerminalService.sync(it, live) }
    }

    private fun checkMain() = check(Looper.myLooper() == Looper.getMainLooper()) { "TerminalRegistry is main-thread only" }
}
