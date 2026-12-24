// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.KeyboardShortcutInfo
import android.view.Menu
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.muntedcrocodile.filexplorer.ui.AppRoot
import dev.muntedcrocodile.filexplorer.ui.AppState
import dev.muntedcrocodile.filexplorer.ui.FxTheme
import dev.muntedcrocodile.filexplorer.ui.Page
import dev.muntedcrocodile.filexplorer.ui.PageShortcuts
import dev.muntedcrocodile.filexplorer.ui.SHORTCUT_MODIFIERS
import dev.muntedcrocodile.filexplorer.ui.restoreRoute
import dev.muntedcrocodile.filexplorer.ui.saveRoute
import dev.muntedcrocodile.filexplorer.workspace.Workspace

class MainActivity : ComponentActivity() {
    private val pageShortcuts = PageShortcuts()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Workspace.load(this)
        savedInstanceState?.getString("route")?.let { restoreRoute(it) } ?: handle(intent)
        setContent { FxTheme { AppRoot(pageShortcuts, onExit = ::finish) } }
    }

    /** Runs before any view, so the terminal and the editor never see a page shortcut. */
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

    override fun onResume() {
        super.onResume()
        // Access may have changed in Settings while we were away.
        Workspace.refreshShowing(null)
    }

    private fun handle(intent: Intent?) {
        when (intent?.getStringExtra(EXTRA_PAGE)) {
            "jobs" -> AppState.page = Page.JOBS
        }
    }

    companion object {
        const val EXTRA_PAGE = "page"
    }
}
