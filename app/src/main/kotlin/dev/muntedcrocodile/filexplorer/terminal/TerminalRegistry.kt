// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.content.Context
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-level owner of the tabs' shell sessions, so they survive Activity recreation.
 * [TerminalService] keeps the process in the foreground while any shell is running.
 * Main thread only.
 */
object TerminalRegistry {
    private val sessions = LinkedHashMap<String, LocalShellSession>()
    // Hold closing sessions (and the service) until the transport has reaped its supervisor.
    private val retiring = mutableSetOf<LocalShellSession>()
    private var appContext: Context? = null
    private val _liveCount = MutableStateFlow(0)

    /** Number of sessions whose shell is currently running. */
    val liveCount: StateFlow<Int> = _liveCount.asStateFlow()

    /** Returns the tab's session, ready to start in [startDir] after layout. */
    fun getOrStart(context: Context, tabId: String, startDir: String): ShellSession {
        checkMain()
        sessions[tabId]?.let { return it }
        val app = context.applicationContext
        appContext = app
        val session = LocalShellSession(app, tabId, startDir) { changed() }
        sessions[tabId] = session
        changed()
        return session
    }

    fun get(tabId: String): ShellSession? {
        checkMain()
        return sessions[tabId]?.takeUnless { it.exitCode.value == LocalShellSession.CLOSED }
    }

    /** Hangs up the tab's shell and forgets the session. */
    fun close(tabId: String) {
        checkMain()
        retire(sessions.remove(tabId) ?: return)
        changed()
    }

    fun closeAll() {
        checkMain()
        // Keep CLOSED at tab scope across page switches and Activity recreation.
        // These sessions stay counted until reaped. Only tab removal forgets them.
        sessions.values.toList().forEach { it.close() }
        changed()
    }

    internal fun restartClosed(context: Context, tabId: String, startDir: String): ShellSession {
        checkMain()
        if (sessions[tabId]?.exitCode?.value == LocalShellSession.CLOSED) close(tabId)
        return getOrStart(context, tabId, startDir)
    }

    private fun retire(session: LocalShellSession) {
        if (session.isAlive) retiring += session
        session.close()
    }

    private fun changed() {
        retiring.removeAll { !it.isAlive }
        val live = retiring.size + sessions.values.count { it.isAlive }
        _liveCount.value = live
        appContext?.let { TerminalService.sync(it, live) }
    }

    private fun checkMain() = check(Looper.myLooper() == Looper.getMainLooper()) { "TerminalRegistry is main-thread only" }
}
