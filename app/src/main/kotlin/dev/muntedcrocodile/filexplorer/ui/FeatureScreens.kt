// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.muntedcrocodile.filexplorer.fs.Location

/** Entry points into feature packages (editor, remote, terminal). */
object FeatureScreens {
    @Composable
    fun Editor(location: Location, onClose: () -> Unit) = Placeholder("Editor", "The editor is being integrated.", onClose)

    @Composable
    fun Connections(onClose: () -> Unit) = Placeholder("Connections", "Remote connections are being integrated.", onClose)

    @Composable
    fun Drafts(onClose: () -> Unit) = Placeholder("Recovery drafts", "Drafts are being integrated.", onClose)

    @Composable
    fun GlobalHosts() {}

    fun terminalAvailable(location: Location?): Boolean = false
    fun terminalState(tabId: String): String? = null

    @Composable
    fun Terminal(tabId: String, location: Location) {
        val (dir, reason) = Integration.shellDirectory(location)
        Column(Modifier.fillMaxSize().background(Fx.bg).padding(12.dp)) {
            Text(if (dir != null) "Terminal is being integrated." else "Terminal unavailable: $reason", color = Fx.muted, fontSize = 12.sp)
        }
    }

    @Composable
    private fun Placeholder(title: String, text: String, onClose: () -> Unit) {
        Column(Modifier.fillMaxSize().background(Fx.bg)) {
            OverlayHeader(title, onClose)
            Text(text, color = Fx.muted, fontSize = 12.sp, modifier = Modifier.padding(12.dp))
        }
    }
}
