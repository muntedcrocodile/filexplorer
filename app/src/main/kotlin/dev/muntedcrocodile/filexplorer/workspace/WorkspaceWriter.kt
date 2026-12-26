// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.workspace

import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** A single consumer owns the temporary file. A newer complete snapshot subsumes queued changes. */
internal class WorkspaceWriter(scope: CoroutineScope, write: (WorkspaceState) -> Unit) {
    private class Revision(val state: WorkspaceState)
    private val queue = Channel<Revision>(Channel.CONFLATED)
    private var latest: Revision? = null
    private val _status = MutableStateFlow(SaveStatus.SAVED)
    val status = _status.asStateFlow()

    init {
        scope.launch {
            for (revision in queue) {
                val ok = runCatching { write(revision.state) }.isSuccess
                synchronized(this@WorkspaceWriter) {
                    if (latest === revision) _status.value = if (ok) SaveStatus.SAVED else SaveStatus.FAILED
                }
            }
        }
    }

    @Synchronized
    fun save(state: WorkspaceState) {
        val revision = Revision(state)
        latest = revision
        _status.value = SaveStatus.SAVING
        queue.trySend(revision).getOrThrow()
    }
}

enum class SaveStatus { SAVING, SAVED, FAILED }

internal fun writeWorkspace(file: File, s: WorkspaceState) {
    val json = JSONObject().put("tabs", JSONArray(s.tabs.map { it.toJson() })).put("active", s.active ?: "")
        .put("split", s.split ?: "").put("defaults", s.defaults.toJson())
        .put("bookmarks", JSONArray(s.bookmarks.map { JSONObject().put("name", it.name).put("location", it.location.toJson()) }))
        .put("presets", JSONObject().also { p -> s.presets.forEach { (k, v) -> p.put(k, v.toJson()) } })
        .put("transfer", s.transfer.toJson())
    val tmp = File(file.parentFile, file.name + ".tmp")
    tmp.outputStream().use {
        it.write(json.toString().toByteArray())
        it.fd.sync()
    }
    Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    // The rename is already published. A platform that cannot fsync a directory must not
    // turn a completed save into a reported failure.
    runCatching { FileChannel.open(requireNotNull(file.parentFile).toPath(), READ).use { it.force(true) } }
}
