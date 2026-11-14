// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.sp
import dev.muntedcrocodile.filexplorer.workspace.Format
import dev.muntedcrocodile.filexplorer.workspace.SizeFormat
import kotlinx.coroutines.CompletableDeferred

/** Asks before downloading/copying a file locally so another app can open it. */
object Consent {
    class Request(val name: String, val bytes: Long?, val answer: CompletableDeferred<Boolean>)
    var pending by mutableStateOf<Request?>(null)

    suspend fun ask(name: String, bytes: Long?): Boolean {
        val r = Request(name, bytes, CompletableDeferred())
        pending = r
        return try { r.answer.await() } finally { if (pending === r) pending = null }
    }
}

@Composable
fun ConsentHost() {
    val r = Consent.pending ?: return
    AlertDialog(onDismissRequest = { r.answer.complete(false) },
        title = { Text("Copy \"${r.name}\" to this device?", fontSize = 14.sp) },
        text = {
            Text("Another app can only open a local copy. This copies " +
                (r.bytes?.let { Format.size(it, SizeFormat.DECIMAL) } ?: "a file of unknown size") +
                " into FileXplorer's cache (clearable in View).", fontSize = 12.sp)
        },
        confirmButton = { TextButton({ r.answer.complete(true) }) { Text("Copy and open") } },
        dismissButton = { TextButton({ r.answer.complete(false) }) { Text("Cancel") } })
}
