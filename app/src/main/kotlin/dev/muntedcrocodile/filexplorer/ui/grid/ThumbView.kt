// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui.grid

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.thumbs.ThumbState
import dev.muntedcrocodile.filexplorer.ui.Fx
import kotlin.math.min
import kotlin.math.roundToInt

/** Edge of the list-row thumbnail square (mock v1 List with listThumbs on). */
val ListThumbSize: Dp = 36.dp

/**
 * Renders one [ThumbState] for [entry], filling [modifier]'s bounds (callers clip and size it):
 * Ready -> bitmap cropped to fill; Loading -> shimmer, dimmed type icon and spinner; Icon -> type
 * icon; Failed -> type icon marked "!". Decorative: the tile or row carries the semantics.
 */
@Composable
fun ThumbView(state: ThumbState, entry: Entry, modifier: Modifier = Modifier) {
    when (state) {
        is ThumbState.Ready -> {
            val image = remember(state.bitmap) { state.bitmap.asImageBitmap() }
            Image(image, contentDescription = null, contentScale = ContentScale.Crop, modifier = modifier.fillMaxSize().background(Fx.panel))
        }
        ThumbState.Loading -> LoadingThumb(entry, modifier)
        is ThumbState.Icon -> Box(modifier.fillMaxSize().background(Fx.panel)) {
            TypeIcon(entry, maxSize = 48.dp, fraction = 0.46f, showLabel = true, modifier = Modifier.fillMaxSize())
        }
        is ThumbState.Failed -> Box(modifier.fillMaxSize().background(Fx.panel)) {
            TypeIcon(entry, maxSize = 48.dp, fraction = 0.46f, showLabel = true, modifier = Modifier.fillMaxSize())
            Box(Modifier.align(Alignment.TopEnd).padding(2.dp).size(14.dp).clip(CircleShape).background(Fx.warn), contentAlignment = Alignment.Center) {
                Text("!", color = Fx.accentFg, fontSize = 9.sp, fontWeight = FontWeight.Bold, fontFamily = Fx.mono, lineHeight = 9.sp)
            }
        }
    }
}

/** Folder tile content: the folder glyph (no thumbnail, no background), as in mock v1 FolderThumb. */
@Composable
fun FolderGlyph(entry: Entry, modifier: Modifier = Modifier) {
    TypeIcon(entry, maxSize = 56.dp, fraction = 0.55f, showLabel = false, modifier = modifier.fillMaxSize())
}

/**
 * 36 dp rounded square for a list row's type-glyph column. Folders keep the folder glyph; files
 * render [thumb] (normally a [ThumbView], which shows the type icon when there is no preview).
 * Mock placement: 2 dp from the row top, 6 dp before the name.
 */
@Composable
fun ListThumb(entry: Entry, thumb: @Composable (Entry, Modifier) -> Unit, modifier: Modifier = Modifier) {
    Box(modifier.size(ListThumbSize).clip(RoundedCornerShape(3.dp)), contentAlignment = Alignment.Center) {
        if (entry.isDirectory && entry.type != EntryType.SYMLINK) FolderGlyph(entry)
        else thumb(entry, Modifier.fillMaxSize())
    }
}

/**
 * Type icon centred in the available box: the glyph is min([maxSize], [fraction] x shorter edge),
 * with the extension label under it when [showLabel] and the glyph is at least 26 dp (mock rule).
 */
@Composable
internal fun TypeIcon(entry: Entry, maxSize: Dp, fraction: Float, showLabel: Boolean, modifier: Modifier = Modifier) {
    val kind = remember(entry) { FileKinds.of(entry) }
    val color = kindColor(kind)
    val label = if (showLabel) remember(entry, kind) { FileKinds.label(entry, kind).uppercase() } else ""
    Layout(
        modifier = modifier,
        content = {
            Canvas(Modifier) { drawGlyph(kind, color) }
            if (label.isNotEmpty()) {
                Text(label, color = color, fontSize = 9.sp, lineHeight = 9.sp, fontFamily = Fx.mono, maxLines = 1,
                    overflow = TextOverflow.Clip, modifier = Modifier.padding(horizontal = 4.dp))
            }
        },
    ) { measurables, constraints ->
        val w = if (constraints.hasBoundedWidth) constraints.maxWidth else maxSize.roundToPx()
        val h = if (constraints.hasBoundedHeight) constraints.maxHeight else maxSize.roundToPx()
        val icon = min(maxSize.toPx(), fraction * min(w, h)).roundToInt().coerceAtLeast(0)
        val glyph = measurables[0].measure(Constraints.fixed(icon, icon))
        val text = if (measurables.size > 1 && icon >= 26.dp.toPx()) measurables[1].measure(Constraints(maxWidth = w)) else null
        val gap = if (text != null) 2.dp.roundToPx() else 0
        val total = glyph.height + gap + (text?.height ?: 0)
        layout(w, h) {
            val top = (h - total) / 2
            glyph.place((w - glyph.width) / 2, top)
            text?.place((w - text.width) / 2, top + glyph.height + gap)
        }
    }
}

// Hues copied from the owner-approved mock v1 Thumb.tsx kindColor (the approved design), not new colours.
/** Mock v1 kindColor: Fx tokens for folder, link, APK and other; the mock's approved hues for media and documents. */
internal fun kindColor(kind: FileKind): Color = when (kind) {
    FileKind.DIRECTORY -> Fx.accent
    FileKind.SYMLINK -> Fx.warn
    FileKind.IMAGE -> Color(0xFF60A5FA)
    FileKind.VIDEO -> Color(0xFFC084FC)
    FileKind.AUDIO -> Color(0xFFF472B6)
    FileKind.PDF -> Color(0xFFF87171)
    FileKind.APK -> Fx.focus
    FileKind.ARCHIVE -> Color(0xFFFBBF24)
    FileKind.TEXT -> Color(0xFF94A3B8)
    FileKind.OTHER -> Fx.muted
}

/** Glyph paths in the mock's 48-unit viewBox, parsed once. */
private object Glyphs {
    private fun p(d: String): Path = PathParser().parsePathString(d).toPath()
    val page by lazy { p("M14 6h13l9 9v27H14z") }
    val fold by lazy { p("M27 6v9h9") }
    val folder by lazy { p("M6 13h13l4 4h19v22H6z") }
    val linkArrow by lazy { p("M19 33c0-7 4-10 11-10m-4-4 4 4-4 4") }
    val mountains by lazy { p("M18 36l6-8 4 5 3-3 4 6z") }
    val play by lazy { p("M21 18v12l10-6z") }
    val note by lazy { p("M20 30V13l15-3v17") }
    val zipper by lazy { p("M24 10v4m0 2v4m0 2v4") }
    val robotHead by lazy { p("M13 22a11 11 0 0 1 22 0z") }
    val antennae by lazy { p("M17 12l3 5m11-5-3 5") }
    val lines by lazy { p("M19 24h12M19 29h12M19 34h8") }
}

private fun stroke(w: Float, cap: StrokeCap = StrokeCap.Butt, effect: PathEffect? = null) =
    Stroke(width = w, cap = cap, join = StrokeJoin.Round, pathEffect = effect)

private fun DrawScope.drawGlyph(kind: FileKind, color: Color) {
    val k = min(size.width, size.height) / 48f
    if (k <= 0f) return
    withTransform({ scale(k, k, pivot = Offset.Zero) }) {
        fun page(w: Float = 2.2f, cap: StrokeCap = StrokeCap.Butt) = drawPath(Glyphs.page, color, style = stroke(w, cap))
        fun fold() = drawPath(Glyphs.fold, color, style = stroke(2.2f))
        when (kind) {
            FileKind.DIRECTORY -> {
                drawPath(Glyphs.folder, color.copy(alpha = color.alpha * 0.18f))
                drawPath(Glyphs.folder, color, style = stroke(2.2f))
            }
            FileKind.SYMLINK -> {
                page(2.4f, StrokeCap.Round)
                drawPath(Glyphs.linkArrow, color, style = stroke(2.4f, StrokeCap.Round))
            }
            FileKind.IMAGE -> {
                page(); fold()
                drawPath(Glyphs.mountains, color)
                drawCircle(color, radius = 2.4f, center = Offset(21f, 22f))
            }
            FileKind.VIDEO -> {
                drawRoundRect(color, topLeft = Offset(7f, 12f), size = Size(34f, 24f), cornerRadius = CornerRadius(3f), style = stroke(2.2f))
                drawPath(Glyphs.play, color)
            }
            FileKind.AUDIO -> {
                drawPath(Glyphs.note, color, style = stroke(2.4f))
                drawCircle(color, radius = 4f, center = Offset(17f, 31f))
                drawCircle(color, radius = 4f, center = Offset(32f, 28f))
            }
            FileKind.ARCHIVE -> {
                drawRoundRect(color, topLeft = Offset(9f, 10f), size = Size(30f, 30f), cornerRadius = CornerRadius(2f), style = stroke(2.2f))
                drawPath(Glyphs.zipper, color, style = stroke(2.2f, effect = PathEffect.dashPathEffect(floatArrayOf(2f, 2f))))
                drawRoundRect(color.copy(alpha = color.alpha * 0.4f), topLeft = Offset(21f, 27f), size = Size(6f, 6f), cornerRadius = CornerRadius(1f))
                drawRoundRect(color, topLeft = Offset(21f, 27f), size = Size(6f, 6f), cornerRadius = CornerRadius(1f), style = stroke(2.2f))
            }
            FileKind.APK -> {
                drawPath(Glyphs.robotHead, color)
                drawRoundRect(color, topLeft = Offset(13f, 24f), size = Size(22f, 14f), cornerRadius = CornerRadius(2f))
                drawPath(Glyphs.antennae, color, style = stroke(2f))
                drawCircle(Fx.bg, radius = 1.3f, center = Offset(19.5f, 18.5f))
                drawCircle(Fx.bg, radius = 1.3f, center = Offset(28.5f, 18.5f))
            }
            FileKind.PDF, FileKind.TEXT -> {
                page(); fold()
                drawPath(Glyphs.lines, color, style = stroke(2f))
            }
            FileKind.OTHER -> { page(); fold() }
        }
    }
}

/** Mock v1 fx-shimmer: a soft highlight sweeping across the panel colour (Fx.panel2 as the highlight). */
@Composable
private fun LoadingThumb(entry: Entry, modifier: Modifier) {
    val transition = rememberInfiniteTransition(label = "thumb-shimmer")
    val t by transition.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1300, easing = LinearEasing), RepeatMode.Restart), label = "thumb-shimmer-x",
    )
    Box(
        modifier.fillMaxSize().drawBehind {
            drawRect(Fx.panel)
            val w = size.width
            val cx = -0.5f * w + t * 2f * w
            drawRect(Brush.horizontalGradient(listOf(Fx.panel, Fx.panel2, Fx.panel), startX = cx - 0.6f * w, endX = cx + 0.6f * w))
        },
    ) {
        TypeIcon(entry, maxSize = 40.dp, fraction = 0.42f, showLabel = false, modifier = Modifier.fillMaxSize().alpha(0.35f))
        CircularProgressIndicator(
            modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp).size(12.dp),
            color = Fx.focus, trackColor = Fx.border, strokeWidth = 1.5.dp,
        )
    }
}
