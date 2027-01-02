// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.jobs.InvalidCheckpoint
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicLong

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
    /** How the last turn of a connection ended for good, with its number, until one is accepted. */
    private val refused = mutableMapOf<String, Pair<Long, End>>()
    internal val count get() = synchronized(turns) { turns.size }
    private fun key(c: Connection) = "${c.id}:${c.fingerprint}"

    /** Null if [turn] now has the connection. Otherwise the turn that has it. */
    fun take(c: Connection, turn: Turn): Turn? = synchronized(turns) { turns.putIfAbsent(key(c), turn) }

    /** The refusal that came after the one with the number [since], see [refusals]. */
    fun refused(c: Connection, since: Long): End? = synchronized(turns) { refused[key(c)]?.takeIf { it.first > since }?.second }

    fun finish(c: Connection, turn: Turn, end: End) {
        synchronized(turns) {
            turns.remove(key(c), turn)
            if (end.accepted) refused.remove(key(c)) else if (end.refusal != null) refused[key(c)] = numbers.incrementAndGet() to end
        }
        turn.end.complete(end)
    }

    companion object {
        private val numbers = AtomicLong()
        /** The number of the last refusal, of any connection. */
        val refusals: Long get() = numbers.get()
    }
}

/**
 * The user cancelled the question or did not answer it in time, or the sign-in that this one waited
 * for was given up. A job pauses on this cause instead of failing.
 */
internal class SignInGivenUp(private val reason: String, val cancelled: Boolean) :
    InvalidCheckpoint(if (reason == SIGN_IN_UNANSWERED) "Nobody answered the sign-in question in time. Choose Resume to be asked again."
        else "${reason.trimEnd('.')}. Choose Resume to ${if (reason == KEY_NOT_TRUSTED) "check the key again" else "sign in"}.") {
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

/** The server refused the password itself, so another one may be tried. */
internal class PasswordRejected(cause: Throwable? = null) : Exception(cause)

/** Calls [login] with the password, and with a new answer for each [PasswordRejected]. Three in all, because more can lock an account. */
internal fun <T> RemoteCredentials.withPassword(c: Connection, before: () -> Unit = {}, login: (String) -> T): T {
    var refusal: PasswordRejected? = null
    repeat(3) { attempt ->
        before()
        try {
            return login(secret(c, SecretKind.PASSWORD, retry = attempt > 0))
        } catch (e: PasswordRejected) {
            RemoteCancellation.current?.check()
            rejected(c, SecretKind.PASSWORD)
            refusal = e
        }
    }
    throw FsException(FsError.AUTH, "The server did not accept the user name or password.", refusal?.cause)
}
