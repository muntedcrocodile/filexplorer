// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext

/**
 * What the user must know about an operation that goes on, such as a test file that the server
 * would not remove. An exception would make a finished or safe step look like a failure.
 */
internal object RemoteNotes {
    private val local = ThreadLocal<((String) -> Unit)?>()

    /** Shows a note where nothing collects it, as for a save in the editor. */
    @Volatile var fallback: (String) -> Unit = {}

    fun tell(note: String) = (local.get() ?: fallback)(note)

    /** Sends the notes of [block] to [collect], so that they can join its result. */
    suspend fun <T> to(collect: (String) -> Unit, block: suspend () -> T): T =
        withContext(local.asContextElement(collect)) { block() }
}
