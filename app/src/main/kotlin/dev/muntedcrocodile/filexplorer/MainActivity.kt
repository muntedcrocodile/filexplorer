// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.muntedcrocodile.filexplorer.jobs.JobNotifications
import dev.muntedcrocodile.filexplorer.ui.AppRoot
import dev.muntedcrocodile.filexplorer.ui.AppState
import dev.muntedcrocodile.filexplorer.ui.FxTheme
import dev.muntedcrocodile.filexplorer.ui.Overlay
import dev.muntedcrocodile.filexplorer.ui.Page
import dev.muntedcrocodile.filexplorer.ui.restoreRoute
import dev.muntedcrocodile.filexplorer.ui.saveRoute
import dev.muntedcrocodile.filexplorer.workspace.Workspace

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Workspace.load(this)
        JobNotifications.start(this)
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
        val page = intent?.getStringExtra(EXTRA_PAGE) ?: return
        Page.entries.find { it.name.lowercase() == page }?.let(::showPage)
    }

    companion object {
        private const val EXTRA_PAGE = "page"

        /**
         * For notifications. Reuses the open activity: a second one would start its own editor
         * beside the unsaved text of the first.
         */
        internal fun openPage(context: Context, page: Page): PendingIntent = PendingIntent.getActivity(
            context, page.ordinal, // Extras do not tell pending intents apart; the request code does.
            Intent(context, MainActivity::class.java).putExtra(EXTRA_PAGE, page.name.lowercase())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}

/**
 * Brings [page] to the front. Screens that may hold typed text (the editor and the connection form)
 * stay open, because only the user may close them; the page is then behind them.
 */
internal fun showPage(page: Page) {
    AppState.page = page
    val (kept, closed) = AppState.overlays.partition { it is Overlay.Editor || it is Overlay.Connections }
    closed.forEach { (it as? Overlay.Search)?.session?.close() }
    AppState.overlays.retainAll(kept)
    when (kept.lastOrNull()) {
        null -> Unit
        is Overlay.Editor -> AppState.show("Close the editor to see ${page.label}.")
        else -> AppState.show("Close Connections to see ${page.label}.")
    }
}
