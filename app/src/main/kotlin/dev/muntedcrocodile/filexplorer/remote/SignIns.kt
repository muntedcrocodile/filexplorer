// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.jobs.InvalidCheckpoint
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

/**
 * One sign-in at a time per connection, so that a folder, a terminal and a job that start together
 * ask once. The others wait without a connection and then use what [ConnectionStore] holds.
 * Nothing in here ever holds a password or a key.
 */
internal class SignIns {
    /** How a turn ended. Neither [accepted] nor [refusal]: nobody knows yet whether the answer was right. */
    class End(
        /** The credentials' revision after it. */
        val revision: Long,
        val accepted: Boolean = false,
        /** Why it ended for good. The others then end too, without a new question. */
        val refusal: String? = null,
        val cancelled: Boolean = false,
    )

    class Turn {
        internal val end = CompletableFuture<End>()

        /** Ends early when this thread is interrupted or its [RemoteCancellation] is cancelled. The turn itself goes on. */
        fun await(): End {
            val mine = end.thenApply { it }
            val hook = RemoteCancellation.current?.onCancel { mine.cancel(false) }
            try {
                return mine.get()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw FsException(FsError.AUTH, "Sign-in was cancelled", SignInCancelled())
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            } finally {
                hook?.close()
            }
        }
    }

    private val turns = mutableMapOf<String, Turn>()
    internal val count get() = synchronized(turns) { turns.size }
    private fun key(c: Connection) = "${c.id}:${c.fingerprint}"

    /** Null if [turn] now has the connection. Otherwise the turn that has it. */
    fun take(c: Connection, turn: Turn): Turn? = synchronized(turns) { turns.putIfAbsent(key(c), turn) }

    fun finish(c: Connection, turn: Turn, end: End) {
        synchronized(turns) { turns.remove(key(c), turn) }
        turn.end.complete(end)
    }
}

/**
 * The user cancelled the question or did not answer it in time, or the sign-in that this one waited
 * for was given up. A job pauses on this cause instead of failing.
 */
internal class SignInGivenUp(private val reason: String, val cancelled: Boolean) :
    InvalidCheckpoint(if (reason == SIGN_IN_UNANSWERED) "Nobody answered the sign-in question in time. Choose Resume to be asked again."
        else "${reason.trimEnd('.')}. Choose Resume to sign in.") {
    fun toError() = FsException(FsError.AUTH, reason, this)
}

/** Only this reason goes past code that otherwise tolerates a failed look at a server. */
internal fun Throwable.signInGivenUp() = cause is SignInGivenUp

/**
 * Like [signInGivenUp], or the permission for the local network is missing. Only for steps that a
 * job does again after Resume. A server that merely can't be reached is not meant, see [LocalNetworkPause].
 */
internal fun Throwable.waitsForUser() = signInGivenUp() || cause is LocalNetworkPause

/**
 * Runs one protocol login. If another sign-in to [c] has the turn, [login] fails and its connection
 * closes, so that no server waits while the user types. It then starts again after that turn.
 */
internal fun <T> RemoteCredentials.signIn(c: Connection, login: (RemoteCredentials) -> T): T {
    val attempt = forAttempt()
    var failure: Throwable? = null
    try {
        while (true) {
            try {
                return login(attempt)
            } catch (e: Throwable) {
                if (!attempt.awaitTurn(c)) throw e
            }
        }
    } catch (e: Throwable) {
        failure = e
        throw e
    } finally {
        attempt.ended(c, failure)
    }
}
