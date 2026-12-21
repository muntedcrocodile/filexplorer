// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.remote.Connection
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * D-1 wipe: watches the saved connections and calls [wipe] with a connection's id when it is
 * deleted or its endpoint fingerprint changes (host, port, share, account …). Label and other
 * cosmetic edits keep the fingerprint and wipe nothing. [wipe] runs on [dispatcher], never Main
 * (`Thumbnails.clearScope` is blocking disk I/O).
 */
class RemoteThumbInvalidation(
    private val connections: Flow<List<Connection>>,
    private val wipe: (connectionId: String) -> Unit,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    fun start(scope: CoroutineScope): Job = scope.launch(dispatcher) {
        var previous: Map<String, String>? = null
        connections.collect { list ->
            val current = list.associate { it.id to it.fingerprint }
            previous?.forEach { (id, fingerprint) ->
                if (current[id] != fingerprint) runCatching { wipe(id) }
            }
            previous = current
        }
    }
}
