// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.KeyboardShortcutInfo
import android.view.Menu
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.JobNotifications
import dev.muntedcrocodile.filexplorer.terminal.SshSessions
import dev.muntedcrocodile.filexplorer.terminal.TerminalRegistry
import dev.muntedcrocodile.filexplorer.ui.AppRoot
import dev.muntedcrocodile.filexplorer.ui.AppState
import dev.muntedcrocodile.filexplorer.ui.FeatureScreens
import dev.muntedcrocodile.filexplorer.ui.FxTheme
import dev.muntedcrocodile.filexplorer.ui.Overlay
import dev.muntedcrocodile.filexplorer.ui.Page
import dev.muntedcrocodile.filexplorer.ui.PageShortcuts
import dev.muntedcrocodile.filexplorer.ui.SHORTCUT_MODIFIERS
import dev.muntedcrocodile.filexplorer.ui.answerConflict
import dev.muntedcrocodile.filexplorer.ui.restoreRoute
import dev.muntedcrocodile.filexplorer.ui.saveRoute
import dev.muntedcrocodile.filexplorer.workspace.Tab
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import dev.muntedcrocodile.filexplorer.workspace.WorkspaceState

class MainActivity : ComponentActivity() {
    private val pageShortcuts = PageShortcuts()

    override fun onCreate(savedInstanceState: Bundle?) {
        // The app is always dark: light system-bar icons whatever the phone's theme.
        val bars = SystemBarStyle.dark(Color.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        super.onCreate(savedInstanceState)
        Workspace.load(this)
        savedInstanceState?.getString("route")?.let { restoreRoute(it) } ?: handle(intent)
        setContent { FxTheme { AppRoot(pageShortcuts, onExit = ::finish) } }
        // Deliberate hang to prove that smoke sees it. Android gives an ordered broadcast 10 seconds.
        val action = "$packageName.HANG"
        val hang = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
                android.util.Log.e("SmokeProof", "Deliberate hang starts")
                while (true) Thread.sleep(1_000)
            }
        }
        registerReceiver(hang, android.content.IntentFilter(action), RECEIVER_NOT_EXPORTED)
        window.decorView.postDelayed({
            sendOrderedBroadcast(
                android.content.Intent(action).setPackage(packageName).addFlags(android.content.Intent.FLAG_RECEIVER_FOREGROUND),
                null,
            )
        }, 3_000)
    }

    /** Runs before any view, so the terminal and the editor never see a page shortcut. */
    @SuppressLint("RestrictedApi") // Android's own public method. Only androidx's copy of it is restricted.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        pageShortcuts.onKey(event.action, event.keyCode, event.repeatCount, event.metaState) || super.dispatchKeyEvent(event)

    override fun onProvideKeyboardShortcuts(data: MutableList<KeyboardShortcutGroup>, menu: Menu?, deviceId: Int) {
        super.onProvideKeyboardShortcuts(data, menu, deviceId)
        val shortcuts = pageShortcuts.listed().map { (label, key) -> KeyboardShortcutInfo(label, key, SHORTCUT_MODIFIERS) }
        if (shortcuts.isNotEmpty()) data.add(KeyboardShortcutGroup("Bottom bar", shortcuts))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("route", saveRoute(AppState.page, AppState.overlays.lastOrNull(), AppState.dialog))
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        if (isFinishing) dev.muntedcrocodile.filexplorer.ui.Integration.close()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onStart() {
        super.onStart()
        JobNotifications.activityStarted()
    }

    override fun onStop() {
        JobNotifications.activityStopped()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        // Access may have changed in Settings while we were away.
        Workspace.refreshShowing(null)
    }

    private fun handle(intent: Intent?) {
        when (intent?.getStringExtra(EXTRA_PAGE)) {
            Page.JOBS.name -> { showPage(Page.JOBS); answerConflict() }
            Page.TERMINAL.name -> showRunningShell()
        }
    }

    companion object {
        private const val EXTRA_PAGE = "page"

        /**
         * For notifications. Reuses the open activity: a second one would start its own editor
         * beside the unsaved text of the first.
         */
        internal fun openPage(context: Context, page: Page): PendingIntent = PendingIntent.getActivity(
            context, page.ordinal, // Extras do not tell pending intents apart; the request code does.
            Intent(context, MainActivity::class.java).putExtra(EXTRA_PAGE, page.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}

/** What the user must close to see the page behind [overlay], or null if it holds nothing that closing it would lose. */
private fun kept(overlay: Overlay): String? = when (overlay) {
    is Overlay.Editor -> "the editor"
    is Overlay.Drafts -> "\"Unsaved changes\"" // Opens drafts in an editor of its own.
    is Overlay.Search -> "Search"
    is Overlay.Connections -> "Connections"
    is Overlay.About -> null
}

/** Brings [page] to the front, or says what is in front of it: only the user may close typed text or a search. */
internal fun showPage(page: Page) {
    AppState.page = page
    AppState.overlays.retainAll(AppState.overlays.filter { kept(it) != null })
    val inFront = AppState.overlays.mapNotNull(::kept).reversed().distinct()
    if (inFront.isNotEmpty()) AppState.show("Close ${inFront.joinToString(" and ")} to see ${page.label}.")
}

/** A tab's running shells; one that is still connecting counts. [ssh] is the id and fingerprint of its connection. */
internal data class TabShells(val local: Boolean = false, val ssh: Pair<String, String?>? = null)

/**
 * The tab whose terminal page shows a shell that already runs: the active one if it does. Null means
 * that opening the page would start a shell or a connection, or show neither. A tab can hold a shell
 * its page does not show, because the page follows the tab's location.
 */
internal fun tabWithShell(ws: WorkspaceState, sshAvailable: (Location.Remote) -> Boolean, shells: (String) -> TabShells): Tab? {
    fun shows(tab: Tab) = when (val at = tab.location) {
        is Location.Local -> shells(tab.id).local
        is Location.Remote -> shells(tab.id).ssh == (at.connectionId to at.fingerprint) && sshAvailable(at)
        is Location.Document, is Location.Archive -> false
    }
    ws.activeTab?.takeIf(::shows)?.let { return it }
    val tabs = ws.tabs.filter(::shows)
    // The notification counts local shells.
    return tabs.firstOrNull { it.location is Location.Local } ?: tabs.firstOrNull()
}

private fun showRunningShell() = showShell(Workspace::activate) {
    tabWithShell(Workspace.state.value, FeatureScreens::terminalAvailable) { id ->
        TabShells(
            local = TerminalRegistry.get(id)?.terminal?.isRunning == true,
            ssh = SshSessions.get(id)?.takeIf { it.terminal.isRunning }?.let { it.connectionId to it.fingerprint },
        )
    }
}

/**
 * Shows the terminal of [find]'s tab. Without one, or behind a screen that stays open, the tap only
 * brings the app forward: Connections opens a server in the active tab, on the current page, so
 * changing either one behind it would open the server in the wrong tab and start a shell there.
 */
internal fun showShell(activate: (String) -> Unit, find: () -> Tab?) {
    if (AppState.overlays.any { kept(it) != null }) return
    val tab = find() ?: return
    activate(tab.id) // First, so that the page is never composed for the previous tab.
    showPage(Page.TERMINAL)
}
