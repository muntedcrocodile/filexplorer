// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.ui.Fx
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun describe(e: Throwable): String = (e as? FsException)?.userMessage ?: e.message ?: e.javaClass.simpleName

/** Fixed-size blocks read on demand and kept in a small LRU cache, so memory stays bounded. */
private class BlockCache(private val fs: FileSystem, private val location: Location, private val scope: CoroutineScope) {
    private val map = object : LinkedHashMap<Long, Deferred<ByteArray>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Deferred<ByteArray>>) = size > MAX_BLOCKS
    }

    fun block(index: Long): Deferred<ByteArray> = synchronized(map) {
        map.getOrPut(index) {
            scope.async(Dispatchers.IO) { fs.openInput(location, index * BLOCK).use { Documents.readUpTo(it, BLOCK.toLong()) } }
        }
    }

    fun forget(index: Long) = synchronized(map) { map.remove(index) }

    companion object {
        const val BLOCK = 64 * 1024
        const val MAX_BLOCKS = 16
    }
}

/** Read-only hex dump of a binary file: offset, hex bytes and printable ASCII. */
@Composable
internal fun HexViewer(location: Location, size: Long?, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val scope = rememberCoroutineScope()
    val tabId = LocalArchiveTab.current
    val fs = remember(location, tabId) { sourceFs(location, tabId) }
    if (size == null) {
        UnknownHexViewer(location, fs, onClose)
        return
    }
    val cache = remember(location) { BlockCache(fs, location, scope) }
    val listState = rememberLazyListState()
    var menu by remember { mutableStateOf(false) }
    var goTo by remember { mutableStateOf(false) }
    val knownSize = size
    val digits = HexFormat.offsetDigits(knownSize)

    Column(Modifier.fillMaxSize().background(Fx.bg)) {
        EditorTopBar(location.name, "Binary file · ${formatBytes(size)} · read-only", onClose) {
            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "More", tint = Fx.fg) }
            DropdownMenu(menu, { menu = false }, containerColor = Fx.panel) {
                DropdownMenuItem(text = { Text("Go to offset…") }, onClick = { menu = false; goTo = true })
            }
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val fontSize = 12.sp
            val charWidth = with(LocalDensity.current) { (fontSize.toPx() * 0.6f).toDp() }
            val perRow = if (maxWidth >= charWidth * (digits + 2 + 16 * 3 + 2 + 16 + 2)) 16 else 8
            val rows = ((knownSize + perRow - 1) / perRow).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val style = TextStyle(fontFamily = Fx.mono, fontSize = fontSize, color = Fx.fg)
            Column {
                Text(
                    " ".repeat(digits + 2) + (0 until perRow).joinToString(" ") { "%02x".format(it) }.let {
                        if (perRow > 8) it.substring(0, 8 * 3) + " " + it.substring(8 * 3) else it
                    },
                    style = style.copy(color = Fx.muted), maxLines = 1, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                )
                HorizontalDivider(color = Fx.border)
                if (rows == 0) CenterNote("The file is empty.")
                run {
                    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                        items(rows, key = { it }) { row ->
                            val offset = row.toLong() * perRow
                            val line by produceState<String?>(null, row, perRow) {
                                val blockIndex = offset / BlockCache.BLOCK
                                value = try {
                                    val block = cache.block(blockIndex).await()
                                    val from = (offset - blockIndex * BlockCache.BLOCK).toInt()
                                    val count = minOf(perRow, block.size - from).coerceAtLeast(0)
                                    HexFormat.row(offset, block, from, count, digits, perRow)
                                } catch (e: Exception) {
                                    cache.forget(blockIndex)
                                    "Couldn't read at offset $offset: ${describe(e)}"
                                }
                            }
                            Text(line ?: "", style = style, maxLines = 1, overflow = TextOverflow.Clip, modifier = Modifier.padding(horizontal = 8.dp))
                        }
                    }
                }
            }
            if (goTo) {
                NumberDialog("Go to offset", "Offset (decimal or 0x hex)", "File size: $knownSize bytes", onValue = { input ->
                    val target = parseOffset(input)
                    when {
                        target == null -> "Enter a number such as 4096 or 0x1000"
                        target < 0 || (knownSize > 0 && target >= knownSize) -> "Outside the file (0–${knownSize - 1})"
                        else -> { goTo = false; scope.launch { listState.scrollToItem((target / perRow).toInt()) }; null }
                    }
                }, onDismiss = { goTo = false })
            }
        }
    }
}

/** Probe one extra byte, including for an exact multiple of the block size. */
internal class HexPage(val start: Long, val bytes: ByteArray) {
    val count = minOf(bytes.size, BLOCK)
    val hasNext = bytes.size > BLOCK
    val end = start + count

    companion object {
        const val BLOCK = 64 * 1024

        fun load(target: Long, read: (Long, Int) -> ByteArray): HexPage? {
            if (target !in 0..Long.MAX_VALUE - BLOCK) return null
            val start = target / BLOCK * BLOCK
            val page = HexPage(start, read(start, BLOCK + 1))
            return page.takeIf { target == 0L || target < it.end }
        }
    }
}

@Composable
private fun UnknownHexViewer(location: Location, fs: FileSystem, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    var page by remember(location) { mutableStateOf<HexPage?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var goTo by remember { mutableStateOf(false) }
    val perRow = 8

    fun load(target: Long) {
        if (loading) return
        loading = true
        scope.launch {
            try {
                val next = withContext(Dispatchers.IO) {
                    HexPage.load(target) { offset, length ->
                        fs.openInput(location, offset).use { Documents.readUpTo(it, length.toLong()) }
                    }
                }
                if (next == null) error = "Offset outside the file"
                else {
                    page = next
                    error = null
                    list.scrollToItem(((target - next.start) / perRow).toInt())
                }
            } catch (e: Exception) {
                error = "Couldn't read the file: ${describe(e)}"
            } finally { loading = false }
        }
    }
    LaunchedEffect(location) { load(0) }
    val p = page
    Column(Modifier.fillMaxSize().background(Fx.bg)) {
        EditorTopBar(location.name, "Binary file · read-only", onClose) {
            TextButton(onClick = { goTo = true }, enabled = !loading) { Text("Go to offset…") }
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let { Banner(it, Fx.danger) }
        LazyColumn(state = list, modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (p != null) items((p.count + perRow - 1) / perRow) { row ->
                val from = row * perRow
                Text(HexFormat.row(p.start + from, p.bytes, from, minOf(perRow, p.count - from),
                    HexFormat.offsetDigits(p.end), perRow), fontFamily = Fx.mono, fontSize = 12.sp, color = Fx.fg)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { if (p != null) load(p.start - HexPage.BLOCK) }, enabled = !loading && p != null && p.start > 0) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "Previous page")
            }
            Text(if (p == null) "" else "Bytes ${p.start}–${p.end}" + if (p.hasNext) "" else " · End of file",
                modifier = Modifier.weight(1f), color = Fx.muted)
            IconButton(onClick = { if (p != null) load(p.end) }, enabled = !loading && p?.hasNext == true) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "Next page")
            }
        }
    }
    if (goTo) NumberDialog("Go to offset", "Offset (decimal or 0x hex)", null, onValue = {
        val target = parseOffset(it)
        if (target == null || target < 0) "Enter a non-negative offset"
        else { goTo = false; load(target); null }
    }, onDismiss = { goTo = false })
}

private fun parseOffset(s: String): Long? = when {
    s.startsWith("0x", ignoreCase = true) -> s.substring(2).toLongOrNull(16)
    else -> s.replace(",", "").replace("_", "").toLongOrNull()
}

/** Read-only streamed viewer for text above the edit limit; holds one page in memory. */
@Composable
internal fun LargeTextViewer(location: Location, size: Long?, initialEncoding: TextEncoding, editLimit: Long, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val scope = rememberCoroutineScope()
    val tabId = LocalArchiveTab.current
    val fs = remember(location, tabId) { sourceFs(location, tabId) }
    var encoding by remember { mutableStateOf(initialEncoding) }
    val pager = remember(encoding) {
        TextPager({ off -> fs.openInput(location, off) }, size, encoding)
    }
    var page by remember { mutableStateOf<TextPage?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf(false) }
    var goTo by remember { mutableStateOf(false) }
    var pickEncoding by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    fun load(block: (() -> Unit) -> TextPage) {
        loading = true
        scope.launch {
            try {
                page = withContext(Dispatchers.IO) { block { ensureActive() } }
                error = null
                listState.scrollToItem(0)
            } catch (e: Exception) { error = "Couldn't read the file: ${describe(e)}" } finally { loading = false }
        }
    }
    LaunchedEffect(pager) { load { pager.pageAt(page?.start ?: 0, checkActive = it) } }

    Column(Modifier.fillMaxSize().background(Fx.bg)) {
        EditorTopBar(location.name, "${formatBytes(size)} · read-only (edit limit ${formatBytes(editLimit)} or memory safety limit reached)", onClose) {
            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "More", tint = Fx.fg) }
            DropdownMenu(menu, { menu = false }, containerColor = Fx.panel) {
                DropdownMenuItem(text = { Text("Go to position…") }, onClick = { menu = false; goTo = true })
                DropdownMenuItem(text = { Text("Show with another encoding…") }, onClick = { menu = false; pickEncoding = true })
            }
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Fx.accent, trackColor = Fx.panel2)
        error?.let { Banner(it, Fx.danger) }
        val p = page
        LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (p != null) itemsIndexed(p.rows) { _, row ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp)) {
                    Text(
                        row.offset?.toString() ?: "↪",
                        style = TextStyle(fontFamily = Fx.mono, fontSize = 10.sp, color = Fx.muted),
                        maxLines = 1, modifier = Modifier.width(72.dp).padding(top = 2.dp),
                    )
                    SelectionContainer(Modifier.weight(1f)) {
                        Text(row.text, style = TextStyle(fontFamily = Fx.mono, fontSize = 12.sp, color = Fx.fg))
                    }
                }
            }
        }
        HorizontalDivider(color = Fx.border)
        Row(Modifier.fillMaxWidth().background(Fx.panel).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            val atStart = p == null || p.start <= encoding.bomBytes().size
            val atEnd = p == null || (size != null && p.end >= size) || (size == null && p.rows.isEmpty())
            IconButton(onClick = { p?.let { cur -> load { pager.pageBefore(cur.start, checkActive = it) } } }, enabled = !atStart && !loading) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "Previous page", tint = if (atStart) Fx.muted else Fx.fg)
            }
            Text(
                if (p == null) "" else "Bytes ${p.start}–${p.end}" + (size?.let { " of $it (${if (it == 0L) 100 else p.end * 100 / it}%)" } ?: ""),
                style = MaterialTheme.typography.labelMedium, color = Fx.muted, modifier = Modifier.weight(1f),
            )
            Text(encoding.label, style = MaterialTheme.typography.labelMedium, color = Fx.fg, modifier = Modifier.clickable { pickEncoding = true }.padding(8.dp))
            IconButton(onClick = { p?.let { cur -> load { pager.pageAt(cur.end, checkActive = it) } } }, enabled = !atEnd && !loading) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "Next page", tint = if (atEnd) Fx.muted else Fx.fg)
            }
        }
    }
    if (goTo) {
        NumberDialog("Go to position", "Percent (e.g. 50%) or byte offset", size?.let { "File size: $it bytes" }, onValue = { input ->
            val target = if (input.endsWith("%")) input.dropLast(1).trim().toDoubleOrNull()?.takeIf { it in 0.0..100.0 }?.let { pct ->
                size?.let { (it * pct / 100).toLong() }
            } else parseOffset(input)
            when {
                target == null -> if (input.endsWith("%") && size == null) "The file size is unknown; enter a byte offset" else "Enter a percentage or a byte offset"
                target < 0 || (size != null && target > size) -> "Outside the file"
                else -> { goTo = false; load { pager.pageAt(target, align = true, checkActive = it) }; null }
            }
        }, onDismiss = { goTo = false })
    }
    if (pickEncoding) {
        EncodingPicker("Show as", "Changes only how this read-only view decodes the bytes.", encoding, onPick = { encoding = it; pickEncoding = false }, onDismiss = { pickEncoding = false })
    }
}
