// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.muntedcrocodile.filexplorer.ui.AppRoot
import dev.muntedcrocodile.filexplorer.ui.AppState
import dev.muntedcrocodile.filexplorer.ui.FxTheme
import dev.muntedcrocodile.filexplorer.ui.Page
import dev.muntedcrocodile.filexplorer.workspace.Workspace

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Workspace.load(this)
        handle(intent)
        setContent { FxTheme { AppRoot() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onResume() {
        super.onResume()
        // Access may have changed in Settings while we were away.
        Workspace.state.value.activeTab?.let { Workspace.refresh(it.id) }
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
