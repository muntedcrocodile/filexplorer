// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.sp
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.workspace.rebound
import dev.muntedcrocodile.filexplorer.workspace.remoteOrigin

@Composable
internal fun unavailable(location: Location): Boolean {
    val origin = location.remoteOrigin() ?: return false
    val profiles by Remote.store.connections.collectAsState()
    return remember(profiles, origin) { !Remote.store.matches(origin) }
}

@Composable
internal fun RebindLocation(location: Location, freshPlan: Boolean = false, onConfirm: (Location) -> Unit) {
    val origin = location.remoteOrigin() ?: return
    val profiles by Remote.store.connections.collectAsState()
    val profile = profiles.firstOrNull { it.id == origin.connectionId }
    Column {
        // Locations saved before endpoint identity checks have no fingerprint; they need the
        // same explicit confirmation as a changed endpoint, never an automatic upgrade.
        Text(if (origin.fingerprint == null) "This location was saved by an older version. Confirm its address to use it."
            else "Remote location unavailable", color = Fx.warn, fontSize = 11.sp)
        if (profile == null) {
            Text("The saved connection was removed.", color = Fx.muted, fontSize = 10.sp)
            return@Column
        }
        var confirm by remember(location, profile) { mutableStateOf(false) }
        BarButton(if (freshPlan) "Start again in a new tab…" else "Use current connection…") { confirm = true }
        if (confirm) RebindDialog(location, profile, freshPlan, onConfirm) { confirm = false }
    }
}

/** Asks before [location] uses the changed connection [profile]. It closes if that connection changes again. */
@Composable
internal fun RebindDialog(location: Location, profile: Connection, freshPlan: Boolean = false, onConfirm: (Location) -> Unit, close: () -> Unit) {
    val profiles by Remote.store.connections.collectAsState()
    if (profile !in profiles) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val next = location.rebound(profile)
    val account = listOf(profile.domain, profile.username).filter { it.isNotBlank() }.joinToString("\\")
    val asked = remember(location, profile) { Any() }
    val answers = remember { PromptGuard<Any>() }
    val cancel: () -> Unit = { answers.answer(asked) { close() } }
    AlertDialog(
        onDismissRequest = cancel,
        title = { ReadInFront(answers, asked); Text("Use this connection?") },
        text = {
            DialogBody {
                Text("Previous address\n" + visibleName(location.display))
                Text("New address\n" + visibleName(next.display))
                Text("Account " + visibleName(account.ifBlank { "(default)" }))
                Text("This location will use the connection's current sign-in.")
                if (freshPlan) Text("Open a new tab to start the operation again. This job stays paused.")
            }
        },
        confirmButton = {
            TextButton({
                answers.answer(asked) {
                    close()
                    if (Remote.store.matches(checkNotNull(next.remoteOrigin()))) onConfirm(next)
                    else AppState.show("Connection changed again. Check the new address.")
                }
            }) { Text(if (freshPlan) "Open new tab" else "Use connection") }
        },
        dismissButton = { TextButton(cancel) { Text("Cancel") } },
    )
}
