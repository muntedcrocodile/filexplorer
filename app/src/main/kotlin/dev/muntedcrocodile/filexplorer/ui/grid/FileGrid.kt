// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui.grid

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridLayoutInfo
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.thumbs.stableKey
import dev.muntedcrocodile.filexplorer.ui.Fx
import dev.muntedcrocodile.filexplorer.workspace.Format
import dev.muntedcrocodile.filexplorer.workspace.Strftime
import dev.muntedcrocodile.filexplorer.workspace.ViewSettings
import kotlin.math.ceil

/** Approved grid constants (spec #15 settings table; not user settings in this milestone). */
object GridSpec {
    const val COLUMNS = 4
    val gap = 2.dp
    val outerPadding = 2.dp
    val tilePadding = 2.dp
    val captionPadding = 2.dp
    private val nameFile = TextStyle(fontFamily = Fx.mono, fontSize = 10.sp, lineHeight = 12.5.sp)
    private val nameFolder = nameFile.copy(fontWeight = FontWeight.SemiBold)
    fun nameStyle(isDirectory: Boolean): TextStyle = if (isDirectory) nameFolder else nameFile
    val metaStyle = TextStyle(fontFamily = Fx.mono, fontSize = 9.sp, lineHeight = 11.7.sp)
    const val NAME_LINES = 2
    val autoscrollEdge = 48.dp

    /** Grid content type of entry tiles; header items use their own. */
    const val ENTRY_CONTENT_TYPE = "fx-grid-entry"
}

/**
 * The approved 4-column grid (mock v1 `Grid`). Header items from [header] come first and span the
 * full width; they are not selectable. Selection is the caller's per-tab set: tap opens (or toggles
 * while [selection] is non-empty), hold adds the item and starts a drag that selects the contiguous
 * range from it to the item under the finger over the selection that existed before the drag, with
 * edge autoscroll. Tiles expose TalkBack actions so nothing depends on dragging.
 *
 * [thumb] renders a file's thumbnail area (normally [ThumbView] for the pipeline's state); folders
 * always show [FolderGlyph].
 */
@Composable
fun FileGrid(
    entries: List<Entry>,
    settings: ViewSettings,
    selection: Set<Location>,
    onOpen: (Entry) -> Unit,
    onToggle: (Location) -> Unit,
    onSetSelection: (Set<Location>) -> Unit,
    onDetails: (Entry) -> Unit,
    thumb: @Composable (Entry, Modifier) -> Unit,
    modifier: Modifier = Modifier,
    state: LazyGridState = rememberLazyGridState(),
    header: LazyGridScope.() -> Unit = {},
) {
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val latestOpen = rememberUpdatedState(onOpen)
    val latestToggle = rememberUpdatedState(onToggle)
    val latestSet = rememberUpdatedState(onSetSelection)
    val input = remember(haptics) { GridInput(haptics, latestOpen, latestToggle, latestSet) }
    SideEffect {
        input.entries = entries
        input.selection = selection
    }

    LaunchedEffect(input.dragging) {
        if (!input.dragging) return@LaunchedEffect
        val edge = with(density) { GridSpec.autoscrollEdge.toPx() }
        var last = withFrameNanos { it }
        while (input.dragging) {
            val now = withFrameNanos { it }
            val dt = (now - last) / 1_000_000_000f
            last = now
            val height = state.layoutInfo.viewportSize.height.toFloat()
            val speed = GridSelection.autoscrollSpeed(input.pointer.y, height, edge, maxSpeed = height)
            if (speed != 0f && dt > 0f) {
                state.scrollBy(speed * dt)
                // Past the edge (over the sort header or the selection bar) the range follows the edge row.
                val at = input.pointer.copy(y = GridSelection.clampToViewport(input.pointer.y, height))
                entryIndexAt(state.layoutInfo, at, input.entries.size)?.let(input::dragTo)
            }
        }
    }

    // Items read these through state, so a selection or settings change recomposes the visible
    // tiles only. Captured directly they would replace the grid's content, and the grid would
    // rebuild its key window and every item span up to the scroll position.
    val latestDetails = rememberUpdatedState(onDetails)
    val latestSettings = rememberUpdatedState(settings)
    val latestSelection = remember { mutableStateOf(selection, referentialEqualityPolicy()) }.apply { value = selection }

    BoxWithConstraints(modifier) {
        val tileWidth = (maxWidth - GridSpec.outerPadding * 2 - GridSpec.gap * (GridSpec.COLUMNS - 1)) / GridSpec.COLUMNS
        val textWidthPx = with(density) { (tileWidth - GridSpec.tilePadding * 2 - GridSpec.captionPadding * 2).roundToPx() }.coerceAtLeast(1)
        val measurer = rememberTextMeasurer()
        val captions = remember(textWidthPx, measurer) { captionFitter(measurer, textWidthPx) }
        val rows = ceil(entries.size / GridSpec.COLUMNS.toDouble()).toInt()
        LazyVerticalGrid(
            columns = GridCells.Fixed(GridSpec.COLUMNS),
            state = state,
            // Plain padding (not contentPadding) keeps pointer and item coordinates identical for hit-testing.
            modifier = Modifier.fillMaxSize().padding(GridSpec.outerPadding)
                .semantics { collectionInfo = CollectionInfo(rows, GridSpec.COLUMNS) }
                .gridGestures(state, input),
            horizontalArrangement = Arrangement.spacedBy(GridSpec.gap),
            verticalArrangement = Arrangement.spacedBy(GridSpec.gap),
        ) {
            header()
            itemsIndexed(entries, key = { _, e -> stableKey(e.location) }, contentType = { _, _ -> GridSpec.ENTRY_CONTENT_TYPE }) { i, e ->
                val current = latestSettings.value
                val selected = latestSelection.value
                FileTile(
                    entry = e, name = remember(e.name, e.isDirectory, captions) { captions.caption(e.name, e.isDirectory) },
                    meta = remember(e, current) { metaLine(e, current) },
                    index = i, selected = e.location in selected, selecting = selected.isNotEmpty(),
                    onTap = { input.tap(e.location) }, onOpen = { latestOpen.value(e) },
                    onToggle = { latestToggle.value(e.location) }, onDetails = { latestDetails.value(e) },
                    thumb = thumb,
                )
            }
        }
    }
}

/** Captions of [GridSpec.NAME_LINES] lines in [widthPx], decided by [measurer]. */
private fun captionFitter(measurer: TextMeasurer, widthPx: Int): CaptionFitter {
    val file by lazy(LazyThreadSafetyMode.NONE) { captionColumns(measurer, GridSpec.nameStyle(false), widthPx) }
    val folder by lazy(LazyThreadSafetyMode.NONE) { captionColumns(measurer, GridSpec.nameStyle(true), widthPx) }
    return CaptionFitter(GridSpec.NAME_LINES, { isDirectory -> if (isDirectory) folder else file }) { text, isDirectory ->
        !measurer.measure(
            text, style = GridSpec.nameStyle(isDirectory), overflow = TextOverflow.Clip, softWrap = true,
            maxLines = GridSpec.NAME_LINES, constraints = Constraints(maxWidth = widthPx),
        ).hasVisualOverflow
    }
}

/** Characters per line in [style], rounded down; 0 when the device's font is not monospaced. */
private fun captionColumns(measurer: TextMeasurer, style: TextStyle, widthPx: Int): Int {
    val probe = 40
    fun width(c: Char) = measurer.measure(c.toString().repeat(probe), style = style, softWrap = false, maxLines = 1).size.width
    val wide = width('W')
    return if (wide <= 0 || width('i') != wide) 0 else widthPx * probe / wide
}

/** Caption's muted line: files "size · date", folders "date", symlinks "→ target". */
internal fun metaLine(e: Entry, s: ViewSettings): String = when {
    e.type == EntryType.SYMLINK -> "→ " + visibleName(e.linkTarget ?: "?")
    e.isDirectory -> Strftime.format(e.modified, s.timeFormat, s.utc)
    else -> Format.size(e.size, s.sizeFormat) + " · " + Strftime.format(e.modified, s.timeFormat, s.utc)
}

/** TalkBack label: "<name>[, folder|, link][, selected]". */
internal fun tileDescription(e: Entry, selected: Boolean): String = buildString {
    append(visibleName(e.name))
    if (e.type == EntryType.SYMLINK) append(", link") else if (e.isDirectory) append(", folder")
    if (selected) append(", selected")
}

@Composable
private fun FileTile(
    entry: Entry,
    name: String,
    meta: String,
    index: Int,
    selected: Boolean,
    selecting: Boolean,
    onTap: () -> Unit,
    onOpen: () -> Unit,
    onToggle: () -> Unit,
    onDetails: () -> Unit,
    thumb: @Composable (Entry, Modifier) -> Unit,
) {
    val shape = RoundedCornerShape(4.dp)
    val scale by animateFloatAsState(if (selected) 0.9f else 1f, tween(120), label = "tile-scale")
    val nameColor = when {
        entry.isDirectory -> Fx.accent
        entry.type == EntryType.SYMLINK -> Fx.warn
        else -> Fx.fg
    }
    Box(
        Modifier.fillMaxWidth()
            .background(if (selected) Fx.selection else Color.Transparent, shape)
            .then(if (selected) Modifier.border(2.dp, Fx.accent, shape) else Modifier)
            .semantics(mergeDescendants = true) {
                contentDescription = tileDescription(entry, selected)
                this.selected = selected
                collectionItemInfo = CollectionItemInfo(index / GridSpec.COLUMNS, 1, index % GridSpec.COLUMNS, 1)
                onClick(label = if (selecting) (if (selected) "Deselect" else "Select") else "Open") { onTap(); true }
                onLongClick(label = "Select") { if (!selected) onToggle(); true }
                customActions = listOf(
                    CustomAccessibilityAction(if (selected) "Deselect" else "Select") { onToggle(); true },
                    CustomAccessibilityAction("Open") { onOpen(); true },
                    CustomAccessibilityAction("Details and actions") { onDetails(); true },
                )
            }
            .onKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyUp) return@onKeyEvent false
                when (ev.key) {
                    Key.Enter, Key.NumPadEnter -> { onTap(); true }
                    Key.Spacebar -> { onToggle(); true }
                    else -> false
                }
            }
            .focusable(),
    ) {
        Column(Modifier.fillMaxWidth().padding(GridSpec.tilePadding)) {
            Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
                Box(
                    Modifier.matchParentSize().graphicsLayer {
                        scaleX = scale; scaleY = scale
                        clip = true; this.shape = RoundedCornerShape(3.dp)
                    },
                ) {
                    if (entry.isDirectory && entry.type != EntryType.SYMLINK) FolderGlyph(entry) else thumb(entry, Modifier.fillMaxSize())
                }
            }
            Text(
                name, style = GridSpec.nameStyle(entry.isDirectory), color = nameColor,
                maxLines = GridSpec.NAME_LINES, overflow = TextOverflow.Clip,
                modifier = Modifier.padding(start = GridSpec.captionPadding, end = GridSpec.captionPadding, top = GridSpec.captionPadding),
            )
            Text(
                meta, style = GridSpec.metaStyle, color = Fx.muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = GridSpec.captionPadding),
            )
        }
        if (selecting) TileCheck(selected, entry, onToggle, Modifier.align(Alignment.TopStart).padding(4.dp))
        // Invisible 32 dp hit area in the tile's top-right corner around the mock's 16x20 dp chip.
        Box(
            Modifier.align(Alignment.TopEnd).size(DETAILS_HIT_AREA)
                .consumeDown()
                .clickable(interactionSource = null, indication = null, onClick = onDetails)
                .semantics { contentDescription = "Details and actions for ${entry.name}"; role = Role.Button },
        ) {
            Box(
                Modifier.align(Alignment.TopEnd).padding(4.dp).size(width = 16.dp, height = 20.dp)
                    .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(2.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Text("⋮", color = Fx.fg, fontSize = 13.sp, lineHeight = 13.sp)
            }
        }
    }
}

/** Touch target of the tile's ⋮ button; the visible chip stays 16x20 dp as in mock v1. */
private val DETAILS_HIT_AREA = 32.dp

/** Mock v1 `Check`: shown only while selecting. */
@Composable
private fun TileCheck(on: Boolean, entry: Entry, onToggle: () -> Unit, modifier: Modifier) {
    Box(
        modifier.size(18.dp)
            .consumeDown()
            .background(if (on) Fx.accent else Fx.bg.copy(alpha = 0.45f), RoundedCornerShape(4.dp))
            .border(2.dp, if (on) Fx.accent else Fx.fg.copy(alpha = 0.85f), RoundedCornerShape(4.dp))
            .toggleable(value = on, role = Role.Checkbox, onValueChange = { onToggle() })
            .semantics { contentDescription = (if (on) "Deselect " else "Select ") + entry.name },
        contentAlignment = Alignment.Center,
    ) {
        if (on) Icon(Icons.Default.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(13.dp))
    }
}

/**
 * Marks presses that start on a tile control (⋮, checkbox) as consumed after the control saw them,
 * so the grid's own recogniser ignores them. Placed outside the control's clickable.
 */
private fun Modifier.consumeDown(): Modifier = pointerInput(Unit) {
    awaitEachGesture { awaitFirstDown(requireUnconsumed = false).consume() }
}

/**
 * Gesture state and actions shared between the grid's recogniser, autoscroll loop and tiles.
 * A refresh may replace [entries] at any moment of a press or drag, so items are held by
 * [Location]; an index is only ever used against the list it was hit-tested on.
 */
internal class GridInput(
    private val haptics: HapticFeedback,
    private val onOpen: State<(Entry) -> Unit>,
    private val onToggle: State<(Location) -> Unit>,
    private val onSetSelection: State<(Set<Location>) -> Unit>,
) {
    /** [base] is the selection the drag extends; [anchorIndex] and [current] index [list]. */
    private class Drag(val anchor: Location, var base: Set<Location>, var list: List<Entry>, var anchorIndex: Int) {
        var current = anchorIndex
    }

    var entries: List<Entry> = emptyList()
    var selection: Set<Location> = emptySet()
    var dragging by mutableStateOf(false)
        private set
    var pointer: Offset = Offset.Zero
    private var drag: Drag? = null

    /** Tap: open, or toggle while a selection exists. Nothing when [target] is no longer listed. */
    fun tap(target: Location) {
        val e = entries.firstOrNull { it.location == target } ?: return
        if (selection.isNotEmpty()) onToggle.value(e.location) else onOpen.value(e)
    }

    /**
     * Hold: add the item (never removes, as in mock v1) and anchor a drag over the current
     * selection. Nothing when [target] is no longer listed.
     */
    fun hold(target: Location) {
        val i = entries.indexOfFirst { it.location == target }
        if (i < 0) return
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        val selected = target in selection
        // Always a copy: the last drag's result reads through to its own base, and must not be extended again.
        drag = Drag(target, selection + target, entries, i)
        dragging = true
        if (!selected) onToggle.value(target)
    }

    /** The finger is over entry [i] of the current [entries]. Ends the drag when its anchor is gone. */
    fun dragTo(i: Int) {
        val d = drag ?: return
        val list = entries
        val refreshed = d.list !== list
        if (refreshed) {
            val anchorIndex = list.indexOfFirst { it.location == d.anchor }
            if (anchorIndex < 0) { endDrag(); return }
            val listed = list.mapTo(HashSet(list.size)) { it.location }
            d.base = d.base.filterTo(LinkedHashSet()) { it in listed }
            d.list = list
            d.anchorIndex = anchorIndex
            d.current = -1
        }
        if (i !in list.indices || i == d.current) return
        d.current = i
        onSetSelection.value(GridSelection.dragSelection(d.base, d.anchorIndex, i) { list[it].location })
    }

    fun endDrag() {
        drag = null
        dragging = false
    }
}

/**
 * One recogniser for the whole grid (mock v1 `usePress`): tap, hold, and hold-then-drag. Runs on
 * the Main pass after tiles and the scroller, so a scroll or a tile control cancels it; once a hold
 * fires it consumes moves on the Initial pass so the grid does not scroll under the finger.
 */
private fun Modifier.gridGestures(state: LazyGridState, input: GridInput): Modifier = pointerInput(state, input) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        if (down.isConsumed) return@awaitEachGesture
        // Held as a Location: the list may be refreshed before the finger lifts or the hold fires.
        val start = entryIndexAt(state.layoutInfo, down.position, input.entries.size)
            ?.let { input.entries.getOrNull(it)?.location } ?: return@awaitEachGesture
        val slop = viewConfiguration.touchSlop
        // true = tap, false = cancelled, null = long press.
        val tapped: Boolean? = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
            var result: Boolean? = null
            while (result == null) {
                val ev = awaitPointerEvent()
                val ch = ev.changes.firstOrNull { it.id == down.id }
                result = when {
                    ch == null || ev.changes.size > 1 -> false
                    ch.changedToUpIgnoreConsumed() -> !ch.isConsumed
                    ch.isConsumed || (ch.position - down.position).getDistance() > slop -> false
                    else -> null
                }
            }
            result
        }
        when (tapped) {
            true -> input.tap(start)
            false -> Unit
            null -> {
                input.pointer = down.position
                input.hold(start)
                try {
                    while (true) {
                        val ev = awaitPointerEvent(PointerEventPass.Initial)
                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                        ev.changes.forEach { it.consume() }
                        if (!ch.pressed) break
                        input.pointer = ch.position
                        entryIndexAt(state.layoutInfo, ch.position, input.entries.size)?.let(input::dragTo)
                    }
                } finally {
                    input.endDrag()
                }
            }
        }
    }
}

/** Entry index under [position] (grid-local px), or null for gaps, headers and empty space. */
private fun entryIndexAt(info: LazyGridLayoutInfo, position: Offset, entryCount: Int): Int? = GridSelection.entryAt(
    position.x, position.y + info.viewportStartOffset, info.totalItemsCount, entryCount,
    info.visibleItemsInfo.asSequence().map { TileBounds(it.index, it.offset.x, it.offset.y, it.size.width, it.size.height) },
)
