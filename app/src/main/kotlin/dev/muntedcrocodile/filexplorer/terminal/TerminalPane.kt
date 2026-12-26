// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.widget.LinearLayout
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.doOnLayout
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.muntedcrocodile.filexplorer.NotificationPermission
import dev.muntedcrocodile.filexplorer.fs.visibleName
import kotlinx.coroutines.flow.filterNotNull

private val Bg = Color(TerminalTheme.BG)
private val Panel2 = Color(TerminalTheme.PANEL2)
private val Fg = Color(TerminalTheme.FG)
private val Muted = Color(TerminalTheme.MUTED)
private val Border = Color(TerminalTheme.BORDER)
private val Warn = Color(TerminalTheme.WARN)
private val Danger = Color(TerminalTheme.DANGER)

/**
 * The tab's live terminal: typing goes straight to the shell (no command field), the
 * extra-key strip sits above the soft keyboard. The shell is owned by [TerminalRegistry]
 * and survives this composable and its Activity.
 *
 * [startDir] is only used when the tab has no shell yet. To follow explorer navigation
 * call `TerminalRegistry.get(tabId)?.requestCd(dir)`; [onCwdChanged] reports every
 * directory the shell confirms (including the current one when the pane is shown).
 */
@Composable
fun TerminalPane(tabId: String, startDir: String, onCwdChanged: (String) -> Unit, modifier: Modifier = Modifier, onShown: (ShellSession) -> Unit = {}) {
    val context = LocalContext.current
    var session by remember(tabId) { mutableStateOf(TerminalRegistry.getOrStart(context, tabId, startDir)) }
    val cwd by session.cwd.collectAsState()
    val pending by session.pendingCd.collectAsState()
    val exitCode by session.exitCode.collectAsState()
    val cdError by session.lastCdError.collectAsState()
    val latestOnCwd by rememberUpdatedState(onCwdChanged)
    SideEffect { onShown(session) }
    LaunchedEffect(session) { session.cwd.filterNotNull().collect { latestOnCwd(it) } }
    RequestNotificationPermissionOnce()

    Column(modifier.background(Bg).imePadding()) {
        Row(
            Modifier.fillMaxWidth().background(Panel2).padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                visibleName(cwd ?: if (exitCode != null) "Shell stopped" else if (cdError != null) startDir else "Starting shell…"), color = Muted, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
                maxLines = 1, overflow = TextOverflow.StartEllipsis, modifier = Modifier.weight(1f),
            )
            KindChoice(TerminalRegistry.kind(tabId)) { kind ->
                TerminalRegistry.choose(context, tabId, kind)
                session = TerminalRegistry.getOrStart(context, tabId, cwd ?: startDir)
            }
        }
        pending?.let { Banner("Waiting for an idle prompt to cd to ${visibleName(it)} — typing still goes to the running program", Warn) }
        cdError?.let { Banner("Directory sync failed: ${visibleName(it)}", Danger) }
        exitCode?.let { code ->
            Banner(
                when (code) {
                    LocalShellSession.CLOSED -> "Shell closed"
                    -1 -> "The shell could not be started"
                    else -> "Shell exited with status $code"
                },
                Warn, action = "Restart", onAction = {
                    if (code == LocalShellSession.CLOSED) {
                        session = TerminalRegistry.restartClosed(context, tabId, startDir)
                    } else session.restart()
                },
            )
        }
        AndroidView(
            factory = { ctx -> TerminalWorkspace(ctx) },
            update = { workspace ->
                val bound = session
                workspace.bind(bound.terminal)
                workspace.terminal.doOnLayout {
                    if (workspace.terminal.session === bound.terminal) bound.startIfNeeded()
                }
            },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
    }
}

/** Android or Linux, in the look of the other choices of the app. */
@Composable
private fun KindChoice(selected: ShellKind, onSelect: (ShellKind) -> Unit) {
    Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (kind in ShellKind.entries) Text(
            kind.label, color = if (kind == selected) Bg else Fg, fontSize = 11.sp,
            modifier = Modifier.background(if (kind == selected) Fg else Bg, RoundedCornerShape(5.dp))
                .selectable(kind == selected, role = Role.RadioButton) { if (kind != selected) onSelect(kind) }
                .padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun Banner(text: String, color: Color, action: String? = null, onAction: () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().background(color.copy(alpha = 0.09f)).padding(horizontal = 8.dp, vertical = 3.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(text, color = color, fontSize = 11.sp, modifier = Modifier.weight(1f))
        if (action != null) {
            Text(
                action, color = color, fontSize = 11.sp,
                modifier = Modifier.border(1.dp, color, RoundedCornerShape(5.dp))
                    .clickable(role = Role.Button, onClick = onAction)
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }
    }
}

/** Shares the app-wide request for POST_NOTIFICATIONS (the running-shell notification); denial is fine. */
@Composable
private fun RequestNotificationPermissionOnce() {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val permission = Manifest.permission.POST_NOTIFICATIONS
            if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                NotificationPermission.request(context) { launcher.launch(permission) }
            }
        }
    }
}

/** TerminalView above the extra-key strip, wired together. */
internal class TerminalWorkspace(context: Context) : LinearLayout(context) {
    val terminal = TerminalView(context)
    val keys = ExtraKeysView(context)

    init {
        orientation = VERTICAL
        addView(terminal, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(keys, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        keys.terminalView = terminal
    }

    fun bind(session: TerminalSession) {
        terminal.attach(session)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Focus (without forcing the keyboard) so hardware keyboards type immediately.
        terminal.post { terminal.requestFocus() }
    }
}
