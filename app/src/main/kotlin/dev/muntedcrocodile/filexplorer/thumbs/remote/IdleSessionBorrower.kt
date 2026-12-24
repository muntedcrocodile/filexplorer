// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.fs.Location
import java.io.InputStream

/** Read access to a borrowed remote session (`ProtocolSession::openInput`). */
fun interface RemoteReader {
    fun openInput(path: String, offset: Long): InputStream

    /**
     * Runs one fetch attempt in its own cancellation scope: cancelling [block] (a deadline, the
     * caller) aborts whatever blocking connect, sign-in, open or read it is in. Default: no scope.
     */
    suspend fun <T> attempt(block: suspend () -> T): T = block()
}

/**
 * Thrown by [IdleSessionBorrower.withIdleSession] when the connection's session settings changed
 * mid-fetch (host key, CA, encryption …) and the fetch was stopped. Not a failure: the caller
 * re-queues and the next attempt uses the new settings.
 */
class SessionChanged : Exception("The connection's settings changed during the fetch")

/** Prompt-free session borrowing for thumbnails. Nothing here may reach a credential, host-key or consent prompt. */
interface IdleSessionBorrower {
    /**
     * Runs [block] on a thumbnail session for [target]'s connection and returns its result.
     *
     * The guarantee is about what a thumbnail may send, not whether a session already exists:
     * an implementation may sign in, but only with the secrets the store already holds for
     * [target]'s exact endpoint identity (D-1 fingerprint), only to a pinned host key, at most
     * once per stored-credential revision, and never with a prompt. It never borrows or holds a
     * session that user jobs or browsing use.
     *
     * Returns null, without running [block], when [target] has no fingerprint or no longer
     * matches the saved connection, when signing in would need the user (nothing usable is
     * saved, or this credential revision was already refused), or when borrowing would make a
     * user job wait. A fetch for a connection that is busy with another thumbnail waits
     * (cancellably) rather than returning null. Cancelling the caller aborts the session's I/O.
     * Throws [SessionChanged] when the connection's settings change mid-fetch.
     */
    suspend fun <T> withIdleSession(target: Location.Remote, block: suspend (RemoteReader) -> T): T?
}
