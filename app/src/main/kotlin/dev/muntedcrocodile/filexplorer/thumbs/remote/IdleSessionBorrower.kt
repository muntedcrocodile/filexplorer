// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.fs.Location
import java.io.InputStream

/** Read access to a borrowed remote session (phase 2: `ProtocolSession::openInput`). */
fun interface RemoteReader {
    fun openInput(path: String, offset: Long): InputStream
}

/**
 * Prompt-free session borrowing for thumbnails. Phase 2 implements it over the TD-6 session
 * pool; nothing here may reach a credential, host-key or consent prompt.
 */
interface IdleSessionBorrower {
    /**
     * Runs [block] on an idle, already authenticated session for [target]'s connection and
     * returns its result. Returns null, without running [block], when no session is usable
     * without opening or signing in (or prompting), when [target]'s endpoint identity (D-1
     * fingerprint) no longer matches the saved connection, or when borrowing would make a user
     * job wait. When the idle session is only busy with another thumbnail fetch, it waits
     * (cancellably) instead of returning null. Never opens a session, never sends a saved
     * secret, never prompts. Cancelling the caller aborts the session's I/O.
     */
    suspend fun <T> withIdleSession(target: Location.Remote, block: suspend (RemoteReader) -> T): T?
}
