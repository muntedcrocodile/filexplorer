// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.view.HapticFeedbackConstants
import android.view.WindowManager
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupProperties
import dev.muntedcrocodile.filexplorer.R
import dev.muntedcrocodile.filexplorer.ui.AppState
import dev.muntedcrocodile.filexplorer.ui.Fx
import kotlin.math.abs

internal val ShellKind.tint: Color get() = if (this == ShellKind.ANDROID) Fx.focus else Fx.linux
/** The colour of the key that opens the menu. */
internal val ShellKind.keyTint: Color get() = if (this == ShellKind.ANDROID) Fx.accentText else Fx.linux
@get:DrawableRes
private val ShellKind.picture: Int get() = if (this == ShellKind.ANDROID) R.drawable.ic_shell_android else R.drawable.ic_shell_linux
private val ShellKind.other: ShellKind get() = if (this == ShellKind.ANDROID) ShellKind.LINUX else ShellKind.ANDROID

/** How far a slow swipe has to go in dp, and how far and how fast (dp per ms) a quick one. */
private const val FAR = 64f
private const val QUICK = 24f
private const val FAST = 0.4f

/** The kind that a swipe of [way] dp leads to if the finger lifts now, or null if it changes nothing. Right is Android, left is Linux. */
internal fun swipeTarget(kind: ShellKind, way: Float, millis: Long): ShellKind? {
    val far = abs(way)
    val counts = far >= FAR || far >= QUICK && far / millis.coerceAtLeast(1) >= FAST
    return (if (way > 0) ShellKind.ANDROID else ShellKind.LINUX).takeIf { counts && it != kind }
}

/** Where the marker is, from 0 (Android, the left half) to 1 (Linux, the right half). It moves on to the other half with the swipe. */
internal fun markerAt(kind: ShellKind, way: Float, width: Float): Float =
    ((if (kind == ShellKind.ANDROID) 0f else 1f) - way / (width / 2)).coerceIn(0f, 1f)

/** Whether a touch at [x] belongs to the system's back gesture, which reaches [left] and [right] into the window. */
internal fun inBackArea(x: Float, width: Int, left: Int, right: Int): Boolean = x < left || x > width - right

/** The line with the folder of a local shell. A swipe on it changes to the other kind. */
@Composable
internal fun FolderLine(text: String, kind: ShellKind, onChoose: (ShellKind) -> Unit) {
    val current by rememberUpdatedState(kind)
    val choose by rememberUpdatedState(onChoose)
    val gestures = WindowInsets.systemGestures
    val view = LocalView.current
    var place by remember { mutableStateOf<LayoutCoordinates?>(null) }
    /** How far the finger has gone, in dp, or null without a swipe. */
    var way by remember { mutableStateOf<Float?>(null) }
    // Past the turning point the picture already shows what lifting the finger will do.
    val shown = way?.let { swipeTarget(kind, it, Long.MAX_VALUE) } ?: kind
    Column(Modifier.fillMaxWidth().background(Fx.panel2).onGloballyPositioned { place = it }.pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val line = place?.takeIf { it.isAttached } ?: return@awaitEachGesture
            val root = line.findRootCoordinates()
            if (inBackArea(root.localPositionOf(line, down.position).x, root.size.width,
                    gestures.getLeft(this, LayoutDirection.Ltr), gestures.getRight(this, LayoutDirection.Ltr))) return@awaitEachGesture
            var last = awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ -> change.consume() } ?: return@awaitEachGesture
            fun moved() = last.position - down.position
            try {
                way = moved().x.toDp().value
                val lifted = horizontalDrag(down.id) { it.consume(); last = it; way = moved().x.toDp().value }
                val millis = currentEvent.changes.first().uptimeMillis - down.uptimeMillis
                if (lifted && abs(moved().x) >= abs(moved().y)) swipeTarget(current, moved().x.toDp().value, millis)?.let {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    choose(it)
                }
            } finally {
                way = null
            }
        }
    }) {
        Row(Modifier.fillMaxWidth().heightIn(min = 26.dp).padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text, color = Fx.muted, fontSize = 10.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.StartEllipsis,
                modifier = Modifier.weight(1f).semantics {
                    customActions = listOf(CustomAccessibilityAction("Use ${kind.other.label}") { onChoose(kind.other); true })
                },
            )
            ShellSign(shown, Modifier.width(36.dp))
        }
        ShellMarker(kind, way, shown.tint)
    }
}

/** Shows which kind of shell runs. It does not react to a tap. */
@Composable
internal fun ShellSign(kind: ShellKind, modifier: Modifier) = Box(modifier, contentAlignment = Alignment.Center) {
    Icon(painterResource(kind.picture), "${kind.label} shell", Modifier.size(18.dp).semantics { liveRegion = LiveRegionMode.Polite }, tint = kind.tint)
}

/** Android and Linux as the two halves of a thin line. The lit half is the kind that shows. */
@Composable
internal fun ShellMarker(kind: ShellKind, way: Float? = null, tint: Color = kind.tint) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    val at by animateFloatAsState(markerAt(kind, way ?: 0f, maxWidth.value), if (way == null) tween(150) else snap(), label = "marker")
    Box(Modifier.fillMaxWidth().height(2.dp).background(Fx.border).drawBehind {
        drawRect(tint, Offset(at * size.width / 2, 0f), Size(size.width / 2, size.height))
    })
}

/**
 * The menu with both kinds, at the place where it is called. It opens with [AppState.shellMenu].
 * [low]: there is little height, so what a shell does stands beside its name and not below it.
 */
@Composable
internal fun ShellMenu(tabId: String, startDir: String, low: Boolean = false) {
    val context = LocalContext.current
    // The menu takes the focus, but the keyboard stays open: on its side the phone would else change to the other layout.
    DropdownMenu(AppState.shellMenu, onDismissRequest = { AppState.shellMenu = false }, containerColor = Fx.panel2,
        properties = PopupProperties(flags = WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)) {
        val chosen = TerminalRegistry.kind(tabId)
        for (kind in ShellKind.entries) DropdownMenuItem(
            text = {
                val name = @Composable { Text(kind.label, color = if (kind == chosen) Fx.accentText else Fx.fg, fontSize = 13.sp, maxLines = 1) }
                val state = @Composable { Text(TerminalRegistry.state(tabId, kind), color = Fx.muted, fontSize = 9.sp, maxLines = 1) }
                if (low) Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) { name(); state() }
                else Column { name(); state() }
            },
            leadingIcon = { Icon(painterResource(kind.picture), null, Modifier.size(20.dp), tint = kind.tint) },
            trailingIcon = if (kind == chosen) ({ Text("✓", color = Fx.accentText, fontSize = 13.sp, modifier = Modifier.clearAndSetSemantics {}) }) else null,
            onClick = {
                AppState.shellMenu = false
                if (kind != chosen) TerminalRegistry.choose(context, tabId, kind, startDir)
            },
            modifier = Modifier.semantics { selected = kind == chosen },
        )
    }
}
