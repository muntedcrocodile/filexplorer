// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.muntedcrocodile.filexplorer.ui.AppRoot
import dev.muntedcrocodile.filexplorer.ui.AppState
import dev.muntedcrocodile.filexplorer.ui.FxTheme
import dev.muntedcrocodile.filexplorer.ui.Page
import dev.muntedcrocodile.filexplorer.ui.restoreRoute
import dev.muntedcrocodile.filexplorer.ui.saveRoute
import dev.muntedcrocodile.filexplorer.workspace.Workspace

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // The app is always dark: light system-bar icons whatever the phone's theme.
        val bars = SystemBarStyle.dark(Color.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        super.onCreate(savedInstanceState)
        Workspace.load(this)
        savedInstanceState?.getString("route")?.let { restoreRoute(it) } ?: handle(intent)
        setContent { FxTheme { AppRoot(onExit = ::finish) } }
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
