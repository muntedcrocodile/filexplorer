// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.Remote
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Wipes a connection's thumbnails when it is deleted or its endpoint changes, also after the
 * process has died. Watches the saved connections:
 *
 * - At start, reconciles [scopes] (what may be cached, per identity) against the first list:
 *   a connection that is gone, or whose fingerprint is not the one its thumbnails were made
 *   for, is wiped. This catches deletes and edits made while the process was dead or before a
 *   wipe finished. When the record is missing or unreadable, every remote scope is wiped.
 * - Afterwards, a deleted connection or a fingerprint change (host, port, share, account …) is
 *   wiped as it happens. An interrupted wipe is redone at the next start.
 * - A settings change that needs new sessions without changing identity ([needsReconnect]:
 *   host key, CA, signing or encryption …) calls [reconnect], which stops in-flight reads.
 *
 * Label and other cosmetic edits do nothing. Everything runs on [dispatcher], never Main
 * (a wipe is blocking disk I/O).
 */
class RemoteThumbInvalidation(
    private val connections: Flow<List<Connection>>,
    private val scopes: RemoteThumbScopes,
    /** Throws when files are left. */
    private val wipe: (connectionId: String) -> Unit,
    /** Wipes every remote scope on disk; [live] are the saved connection ids. For an untrusted record. */
    private val wipeAll: (live: Set<String>) -> Unit,
    private val reconnect: (connectionId: String) -> Unit = {},
    private val needsReconnect: (Connection, Connection) -> Boolean = Remote::needsReconnect,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    fun start(scope: CoroutineScope): Job = scope.launch(dispatcher) {
        var previous: Map<String, Connection>? = null
        connections.collect { list ->
            val current = list.associateBy { it.id }
            val before = previous
            if (before == null) {
                // Fail safe: without a trustworthy record of what is cached, nothing remote is kept.
                runCatching { scopes.wipeIfUntrusted { wipeAll(current.keys) } }
                for (id in scopes.outdated(current)) clear(id, current[id])
            } else {
                for ((id, old) in before) {
                    val now = current[id]
                    when {
                        now == null || now.fingerprint != old.fingerprint -> clear(id, now)
                        needsReconnect(old, now) -> runCatching { reconnect(id) }
                    }
                }
            }
            previous = current
        }
    }

    private fun clear(id: String, current: Connection?) {
        runCatching { scopes.wipe(id, current) { wipe(id) } }
    }
}
