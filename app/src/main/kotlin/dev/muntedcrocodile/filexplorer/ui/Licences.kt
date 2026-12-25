// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException

internal const val COPYRIGHT = "Copyright © 2026 FileXplorer contributors"

internal data class Licence(
    val name: String,
    val summary: String,
    val files: List<String>,
    val modules: List<String>,
)

internal fun parseLicences(index: String): List<Licence> {
    val entries = JSONArray(index)
    return List(entries.length()) { i ->
        val entry = entries.getJSONObject(i)
        fun strings(key: String): List<String> {
            val values = entry.getJSONArray(key)
            return List(values.length()) { values.getString(it) }
        }
        Licence(entry.getString("name"), entry.getString("summary"), strings("files"), strings("modules"))
    }
}

@Composable
internal fun rememberLicences(): List<Licence>? {
    val assets = LocalContext.current.assets
    return produceState<List<Licence>?>(null, assets) {
        value = withContext(Dispatchers.IO) {
            try {
                assets.open("notices/index.json").bufferedReader().use { parseLicences(it.readText()) }
            } catch (_: IOException) {
                emptyList()
            } catch (_: JSONException) {
                emptyList()
            }
        }
    }.value
}

@Composable
internal fun LicenceRow(licence: Licence, onClick: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 48.dp).padding(vertical = 4.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(licence.name, fontSize = 12.sp, color = Fx.accent)
        Text(licence.summary, fontSize = 9.sp, color = Fx.muted)
    }
}

@Composable
internal fun LicenceScreen(licence: Licence, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val assets = LocalContext.current.assets
    val paragraphs by produceState<List<String>?>(null, licence) {
        value = withContext(Dispatchers.IO) {
            licence.files.flatMap { path ->
                try {
                    assets.open(path).bufferedReader().use { it.readText().trim().split("\n\n") }
                } catch (_: IOException) {
                    listOf("Could not read $path.")
                }
            }
        }
    }
    Column(Modifier.fillMaxSize().background(Fx.bg)) {
        OverlayHeader(licence.name, onClose)
        LazyColumn(Modifier.padding(10.dp)) {
            items(paragraphs ?: listOf("Loading licence…")) { paragraph ->
                Text(paragraph, color = Fx.fg, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp))
            }
            items(licence.modules) { module ->
                Text(module, color = Fx.muted, fontSize = 11.sp)
            }
        }
    }
}
