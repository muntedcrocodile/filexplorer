// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.workspace.Format
import dev.muntedcrocodile.filexplorer.workspace.SizeFormat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Asks before downloading/copying a file locally so another app can open it. */
object Consent {
    class Request(val name: String, val bytes: Long?, val answer: CompletableDeferred<Boolean>)
    private val requests = ArrayDeque<Request>()
    private val current = MutableStateFlow<Request?>(null)
    val pending = current.asStateFlow()

    suspend fun ask(name: String, bytes: Long?): Boolean {
        val r = Request(name, bytes, CompletableDeferred())
        synchronized(requests) {
            requests.addLast(r)
            current.value = requests.first()
        }
        return try { r.answer.await() } finally {
            synchronized(requests) {
                requests.remove(r)
                current.value = requests.firstOrNull()
            }
        }
    }

    fun dismissAll() = synchronized(requests) {
        val removed = requests.toList()
        requests.clear()
        current.value = null
        removed.forEach { it.answer.complete(false) }
    }
}

@Composable
fun ConsentHost() {
    val pending by Consent.pending.collectAsState()
    val r = pending ?: return
    QuestionDialog(Confirmation("Copy \"${visibleName(r.name)}\" to this device?", "Another app can only open a local copy. This copies " +
        (r.bytes?.let { Format.size(it, SizeFormat.DECIMAL) } ?: "a file of unknown size") +
        " into FileXplorer's cache (clearable in Settings, under Cache).", "Copy and open"),
        onCancel = { r.answer.complete(false) }, onConfirm = { r.answer.complete(true) }, asked = r)
}
