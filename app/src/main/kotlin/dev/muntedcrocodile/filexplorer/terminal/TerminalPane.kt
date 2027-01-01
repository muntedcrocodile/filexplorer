// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.view.MotionEvent
import android.view.TouchDelegate
import android.widget.LinearLayout
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.muntedcrocodile.filexplorer.NotificationPermission
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.ui.AppState
import dev.muntedcrocodile.filexplorer.ui.Fx
import dev.muntedcrocodile.filexplorer.ui.onItsSide
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.filterNotNull

private val Bg = Color(TerminalTheme.BG)
private val Border = Color(TerminalTheme.BORDER)
private val Warn = Color(TerminalTheme.WARN)
private val Danger = Color(TerminalTheme.DANGER)

/**
 * The tab's live terminal: typing goes straight to the shell (no command field), the
 * extra-key strip sits above the soft keyboard. The shell is owned by [TerminalRegistry]
 * and survives this composable and its Activity.
 *
 * [startDir] is where a new shell starts, the first one or one after an end. To follow explorer navigation
 * call `TerminalRegistry.get(tabId)?.requestCd(dir)`; [onCwdChanged] reports every
 * directory the shell confirms (including the current one when the pane is shown).
 * [low]: there is little height, so the line with the folder is left out. The sign of the shell is then in
 * the corner, and a key opens the menu that the bottom bar opens otherwise.
 */
@Composable
fun TerminalPane(tabId: String, startDir: String, onCwdChanged: (String) -> Unit, modifier: Modifier = Modifier, low: Boolean = false, onShown: (ShellSession) -> Unit = {}) {
    val context = LocalContext.current
    var session by remember(tabId, TerminalRegistry.kind(tabId)) { mutableStateOf(TerminalRegistry.getOrStart(context, tabId, startDir)) }
    val kind = TerminalRegistry.kind(tabId)
    val cwd by session.cwd.collectAsState()
    val pending by session.pendingCd.collectAsState()
    val lastExit by session.exitCode.collectAsState()
    val cdError by session.lastCdError.collectAsState()
    val latestOnCwd by rememberUpdatedState(onCwdChanged)
    val latestStartDir by rememberUpdatedState(startDir)
    val activity = LocalActivity.current
    // False until a shell that ended before has been started again, so that its end does not flash up.
    var entered by remember(tabId, kind) { mutableStateOf(false) }
    val exitCode = lastExit.takeIf { entered }
    LifecycleStartEffect(tabId, kind) {
        session = TerminalRegistry.entered(context, tabId, latestStartDir)
        entered = true
        onStopOrDispose {
            entered = false
            TerminalRegistry.left(recreating = activity?.isChangingConfigurations == true)
        }
    }
    SideEffect { onShown(session) }
    LaunchedEffect(session) { session.cwd.filterNotNull().collect { latestOnCwd(it) } }
    RequestNotificationPermissionOnce()

    Column(modifier.background(Bg).imePadding()) {
        if (low) ShellMarker(kind) else FolderLine(
            visibleName(cwd ?: if (exitCode != null) "Shell stopped" else if (cdError != null) startDir else "Starting shell…"),
            kind, onChoose = { TerminalRegistry.choose(context, tabId, it, startDir) },
        )
        pending?.let { Banner("Waiting for an idle prompt to cd to ${visibleName(it)} — typing still goes to the running program", Warn) }
        cdError?.let { Banner("Directory sync failed: ${visibleName(it)}", Danger) }
        exitCode?.let { code ->
            Banner(
                when (code) {
                    LocalShellSession.CLOSED -> "Shell closed"
                    LocalShellSession.NOT_STARTED -> "The shell could not be started"
                    else -> "Shell exited with status $code"
                },
                Warn, action = "Restart", onAction = { session = TerminalRegistry.restart(context, tabId, startDir) },
            )
        }
        val bound = session
        TerminalArea(Modifier.weight(1f).fillMaxWidth(), low, kind.takeIf { low }, menu = { ShellMenu(tabId, startDir, low) }) { workspace ->
            workspace.bind(bound.terminal)
            workspace.terminal.doOnLayout {
                if (workspace.terminal.session === bound.terminal) bound.startIfNeeded()
            }
        }
    }
}

/** What a [TerminalWorkspace] shows: [rows] of keys below the text, or the keys on a [side] of it. */
private data class KeysShown(val low: Boolean, val rows: Int, val side: KeySide?)

/**
 * The terminal and its keys. With [low] on a phone on its side the keys stand beside the text if there is room for
 * that, otherwise below it, with as many rows as the height allows. [corner] has a key for its menu then.
 */
@Composable
internal fun TerminalArea(
    modifier: Modifier, low: Boolean = false, corner: ShellKind? = null, menu: @Composable () -> Unit = {}, update: (TerminalWorkspace) -> Unit,
) = BoxWithConstraints(modifier) {
    val width = constraints.maxWidth
    val height = constraints.maxHeight
    val density = LocalDensity.current
    val context = LocalContext.current
    val chosenSide = remember { KeySideSetting.get(context) }
    val side = chosenSide.takeIf { low && onItsSide(LocalWindowInfo.current.containerSize) }
    val gestures = WindowInsets.systemGestures
    val safe = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    fun WindowInsets.atKeys() = if (side == KeySide.LEFT) getLeft(density, LayoutDirection.Ltr) else getRight(density, LayoutDirection.Ltr)
    val margin = if (side == null) 0 else keysMargin(gestures.atKeys(), safe.atKeys(), with(density) { 4.dp.roundToPx() })
    var shown by remember { mutableStateOf<KeysShown?>(null) }
    AndroidView(factory = { TerminalWorkspace(it) }, update = {
        // The room at the end of the text follows at once: a frame later, the shell's size would change twice.
        it.onKeys = { rows, beside ->
            shown = KeysShown(corner != null, rows, beside)
            val room = when { corner == null || beside != null -> 0.dp; rows > 0 -> 36.dp; else -> 76.dp }
            it.keepFree(with(density) { room.roundToPx() })
        }
        it.keys.showMenuKey(corner?.let { kind -> menuKeyLabel(kind) }, (corner ?: ShellKind.ANDROID).keyTint.toArgb()) { AppState.shellMenu = true }
        it.fit(width, height, side, margin)
        update(it)
    }, modifier = Modifier.fillMaxSize())
    if (corner == null) return@BoxWithConstraints
    val keys = shown?.takeIf { it.low } ?: return@BoxWithConstraints
    if (keys.side != null) {
        // The menu opens at its key: the second one of the lower row on the right, the last one on the left.
        val before = with(density) { margin.toDp() }
        val key = ExtraKeysView.SIDE_KEY_DP.dp
        Box(if (keys.side == KeySide.RIGHT) Modifier.align(AbsoluteAlignment.BottomRight).absolutePadding(right = before + key * 3).size(key)
            else Modifier.align(AbsoluteAlignment.BottomLeft).absolutePadding(left = before + key * 4).size(key)) { menu() }
        return@BoxWithConstraints
    }
    val rows = keys.rows
    Row(Modifier.align(Alignment.TopEnd)) {
        ShellSign(corner, if (rows > 0) Modifier.size(36.dp, 28.dp) else Modifier.size(28.dp, 48.dp))
        if (rows == 0) Box(
            Modifier.size(48.dp).clickable(role = Role.Button) { AppState.shellMenu = true }
                .semantics { contentDescription = menuKeyLabel(corner) },
            contentAlignment = Alignment.Center,
        ) {
            Text(ExtraKeysView.MENU_KEY, color = corner.keyTint, fontSize = 11.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, modifier = Modifier.clearAndSetSemantics {})
            menu()
        }
    }
    if (rows > 0) Box(Modifier.align(Alignment.BottomEnd).size(48.dp)) { menu() }
}

private fun menuKeyLabel(kind: ShellKind) = "Shell: ${kind.label}"

/**
 * Rows of keys that fit into [height] below the text. Reading the terminal comes first: one row needs [least] lines of
 * text above it.
 */
internal fun keyRows(height: Int, textHeight: (lines: Int) -> Int, keysHeight: (rows: Int) -> Int, least: Int = 3): Int = when {
    height - keysHeight(2) >= textHeight(5) -> 2
    height - keysHeight(1) >= textHeight(least) -> 1
    else -> 0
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

internal fun clipboardNotice(changes: Int) =
    if (changes == 1) "A program in the terminal changed the clipboard"
    else "Programs in the terminal changed the clipboard $changes times"

/** TerminalView above or beside its extra keys, wired together. */
internal class TerminalWorkspace(context: Context) : LinearLayout(context) {
    val terminal = TerminalView(context)
    val keys = ExtraKeysView(context)

    init {
        orientation = VERTICAL
        addView(terminal, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(keys, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        keys.terminalView = terminal
        terminal.onProgramCopy = { AppState.show(clipboardNotice(it)) }
        terminal.onTextSize = { fit(fitWidth, fitHeight, fitSide, fitMargin) }
    }

    fun bind(session: TerminalSession) {
        terminal.attach(session)
    }

    /** Hears how many rows of keys show, or on which side they stand. */
    var onKeys: (rows: Int, side: KeySide?) -> Unit = { _, _ -> }

    private var fitWidth = 0
    private var fitHeight = 0
    private var fitSide: KeySide? = null
    private var fitMargin = 0

    /** Places the keys for [width] by [height]: on [side] with [margin] to the edge if it is given and they fit, else below. */
    fun fit(width: Int, height: Int, side: KeySide?, margin: Int) {
        fitWidth = width
        fitHeight = height
        fitSide = side
        fitMargin = margin
        val (beside, rows) = placeKeys(
            side, width, height, keys.widthBeside(margin), keys.leastHeightBeside, terminal::columnsIn, terminal::heightOf, keys::heightOf,
        )
        place(beside, margin)
        keys.standBeside(beside, margin, height)
        if (beside == null) keys.rows = rows
        onKeys(keys.rows, beside)
    }

    /** Never takes the terminal out of the window: that would close the keyboard and end a selection. */
    private fun place(side: KeySide?, margin: Int) {
        layoutDirection = directionBeside(side)
        val terminalAt = terminalIndex(side)
        if (indexOfChild(terminal) != terminalAt) {
            removeView(keys)
            addView(keys, 1 - terminalAt)
        }
        if (side != keys.side) {
            orientation = if (side == null) VERTICAL else HORIZONTAL
            isBaselineAligned = side == null
            val end = (terminal.layoutParams as LayoutParams).marginEnd
            terminal.layoutParams = (if (side == null) LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f) else LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
                .apply { marginEnd = end }
        }
        val wide = if (side == null) LayoutParams.MATCH_PARENT else keys.widthBeside(margin)
        val high = if (side == null) LayoutParams.WRAP_CONTENT else LayoutParams.MATCH_PARENT
        if (keys.layoutParams.width != wide || keys.layoutParams.height != high) keys.layoutParams = LayoutParams(wide, high)
    }

    /** Leaves [width] pixels at the end of the text free. */
    fun keepFree(width: Int) {
        val params = terminal.layoutParams as LayoutParams
        if (params.marginEnd == width) return
        params.marginEnd = width
        terminal.layoutParams = params
    }

    /** The key for the menu also takes touches in the free space just above it, up to 48 dp. Keys and text keep their own. */
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val key = keys.menuKey?.takeIf { keys.side == null && keys.rows == 1 && it.isVisible }
        reach.setEmpty()
        if (key != null) {
            key.getDrawingRect(reach)
            offsetDescendantRectToMyCoords(key, reach)
            reach.left = maxOf(reach.left, terminal.right)
            reach.right = width
            reach.bottom = height
            reach.top = height - (48 * resources.displayMetrics.density).roundToInt()
        }
        touchDelegate = key?.let { TouchDelegate(reach, it) }
    }

    private val reach = Rect()

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean =
        event.actionMasked == MotionEvent.ACTION_DOWN && reach.contains(event.x.toInt(), event.y.toInt())

    /**
     * The terminal always gets some height, if need be outside the visible part. Android takes the focus away
     * from a view without any, and what is typed would then press the app's buttons.
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val least = (if (keys.side == null) keys.heightOf(keys.rows) else 0) + terminal.heightOf(1)
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxOf(height, least), MeasureSpec.EXACTLY))
        setMeasuredDimension(measuredWidth, height)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Focus (without forcing the keyboard) so hardware keyboards type immediately.
        terminal.post { terminal.requestFocus() }
    }
}
