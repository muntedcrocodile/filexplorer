// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.muntedcrocodile.filexplorer.ui.AppDialog
import dev.muntedcrocodile.filexplorer.ui.dialogList
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.fs.visibleText
import dev.muntedcrocodile.filexplorer.ui.Fx
import dev.muntedcrocodile.filexplorer.ui.PromptGuard
import dev.muntedcrocodile.filexplorer.ui.ReadInFront
import java.text.DateFormat
import java.util.Date

@Composable
internal fun EditorTopBar(title: String, subtitle: String?, onBack: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().background(Fx.panel).height(48.dp).padding(end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Close", tint = Fx.fg) }
        Column(Modifier.weight(1f)) {
            Text(visibleName(title), style = MaterialTheme.typography.titleSmall, color = Fx.fg, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
            if (subtitle != null) Text(visibleName(subtitle), style = MaterialTheme.typography.labelSmall, color = Fx.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        actions()
    }
    HorizontalDivider(color = Fx.border)
}

@Composable
internal fun Banner(text: String, color: Color = Fx.warn, action: String? = null, onAction: () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().background(Fx.panel2).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(visibleText(text), style = MaterialTheme.typography.bodyMedium, color = color, modifier = Modifier.weight(1f))
        if (action != null) TextButton(onClick = onAction) { Text(action, color = Fx.focus) }
    }
}

@Composable
internal fun MessageDialog(title: String, text: String, onDismiss: () -> Unit) {
    // It can appear by itself, and may be the only place that names a kept copy.
    val shown = remember(title, text) { Any() }
    val answers = remember { PromptGuard<Any>() }
    val dismiss: () -> Unit = { answers.answer(shown, onDismiss) }
    AppDialog(
        onDismissRequest = dismiss,
        title = { ReadInFront(answers, shown); Text(title) },
        text = { Text(visibleText(text)) },
        confirmButton = { TextButton(onClick = dismiss) { Text("OK") } },
        containerColor = Fx.panel,
    )
}

/**
 * Ignores an answer until the user can have read the question. [question] must differ from the one
 * asked just before in the same place.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChoiceDialog(
    question: Any,
    title: String,
    text: String,
    choices: List<String>,
    onChoice: (Int) -> Unit,
    onDismiss: () -> Unit,
    destructive: Set<Int> = emptySet(),
) {
    // An equal question may be passed as another object, but the guard goes by identity.
    val asked = remember(question) { Any() }
    val answers = remember { PromptGuard<Any>() }
    AppDialog(
        onDismissRequest = { answers.answer(asked, onDismiss) },
        title = { ReadInFront(answers, asked); Text(title) },
        text = { Text(text) },
        confirmButton = {
            FlowRow(horizontalArrangement = Arrangement.End) { // Wraps only with large text.
                choices.forEachIndexed { i, label ->
                    TextButton(onClick = { answers.answer(asked) { onChoice(i) } }) { Text(label, color = if (i in destructive) Fx.danger else Fx.focus) }
                }
            }
        },
        containerColor = Fx.panel,
    )
}

/** Picks an encoding: Unicode choices first, then every legacy charset the device supports. */
@Composable
internal fun EncodingPicker(title: String, note: String?, current: TextEncoding?, onPick: (TextEncoding) -> Unit, onDismiss: () -> Unit) {
    val all = remember { TextEncoding.unicodeChoices + TextEncoding.legacyChoices() }
    var filter by remember { mutableStateOf("") }
    val shown = remember(filter) { if (filter.isBlank()) all else all.filter { it.label.contains(filter.trim(), ignoreCase = true) } }
    AppDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                if (note != null) Text(note, style = MaterialTheme.typography.bodyMedium, color = Fx.muted, modifier = Modifier.padding(bottom = 8.dp))
                OutlinedTextField(filter, { filter = it }, singleLine = true, placeholder = { Text("Filter") }, modifier = Modifier.fillMaxWidth())
                LazyColumn(Modifier.dialogList(360.dp).padding(top = 8.dp)) {
                    items(shown, key = { it.charset + it.bom }) { enc ->
                        Text(
                            enc.label + if (enc == current) "  (current)" else "",
                            color = if (enc == current) Fx.focus else Fx.fg,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.fillMaxWidth().clickable { onPick(enc) }.padding(vertical = 10.dp, horizontal = 4.dp),
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        containerColor = Fx.panel,
    )
}

/** [inWindow] runs inside the dialog's own window and shows nothing. */
@Composable
internal fun NumberDialog(
    title: String, label: String, hint: String?, onValue: (String) -> String?, onDismiss: () -> Unit, confirmText: String = "Go",
    inWindow: @Composable () -> Unit = {},
) {
    var value by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    AppDialog(
        onDismissRequest = onDismiss,
        title = { inWindow(); Text(title) },
        text = {
            Column {
                OutlinedTextField(value, { value = it; error = null }, singleLine = true, label = { Text(label) }, isError = error != null, modifier = Modifier.fillMaxWidth())
                val line = error ?: hint
                if (line != null) Text(line, color = if (error != null) Fx.danger else Fx.muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
            }
        },
        confirmButton = { TextButton(onClick = { error = onValue(value.trim()) }) { Text(confirmText) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        containerColor = Fx.panel,
    )
}

@Composable
internal fun CenterNote(text: String, color: Color = Fx.muted, content: @Composable () -> Unit = {}) {
    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(visibleText(text), color = color, style = MaterialTheme.typography.bodyLarge)
            content()
        }
    }
}

internal fun formatBytes(bytes: Long?): String {
    if (bytes == null) return "unknown size"
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KiB", "MiB", "GiB", "TiB")
    var v = bytes / 1024.0
    var u = 0
    while (v >= 1024 && u < units.size - 1) { v /= 1024; u++ }
    return "%.1f %s".format(v, units[u])
}

internal fun formatTime(millis: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(millis))

@Composable
internal fun Tool(icon: ImageVector, label: String, tint: Color = Fx.fg, enabled: Boolean = true, onClick: () -> Unit) =
    IconButton(onClick, enabled = enabled) { Icon(icon, contentDescription = label, tint = if (enabled) tint else Fx.border) }

/** What a [Menu] offers. Each item closes the menu first. */
internal class MenuItems(private val close: () -> Unit) {
    @Composable
    fun Item(label: String, enabled: Boolean = true, trailingIcon: (@Composable () -> Unit)? = null, onClick: () -> Unit) =
        DropdownMenuItem(text = { Text(label) }, enabled = enabled, trailingIcon = trailingIcon, onClick = { close(); onClick() })
}

/** A menu that opens at its [button]. */
@Composable
internal fun Menu(button: @Composable (open: () -> Unit) -> Unit, items: @Composable MenuItems.() -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        button { open = true }
        DropdownMenu(open, { open = false }, containerColor = Fx.panel) { MenuItems { open = false }.items() }
    }
}

@Composable
internal fun MoreMenu(items: @Composable MenuItems.() -> Unit) = Menu({ Tool(Icons.Filled.MoreVert, "More", onClick = it) }, items)
