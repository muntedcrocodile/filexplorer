// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import android.os.Looper
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.CompletableFuture
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

/** A question a remote backend needs the user to answer before it can continue. */
sealed class RemotePrompt {
    abstract val id: Long
    /** The connection's name as the user saved it. */
    abstract val connectionName: String
    abstract val address: String

    data class Password(
        override val id: Long, override val connectionName: String, override val address: String,
        val username: String, val retry: Boolean, val canSave: Boolean,
    ) : RemotePrompt()

    data class KeyPassphrase(
        override val id: Long, override val connectionName: String, override val address: String,
        val retry: Boolean, val canSave: Boolean,
    ) : RemotePrompt()

    data class PrivateKey(
        override val id: Long, override val connectionName: String, override val address: String,
        val retry: Boolean, val canSave: Boolean,
    ) : RemotePrompt()

    data class TrustHostKey(
        override val id: Long, override val connectionName: String, override val address: String,
        val algorithm: String, val fingerprint: String,
    ) : RemotePrompt()
}

sealed class PromptAnswer {
    /** [save] = also keep it encrypted on this device. */
    data class Text(val value: String, val save: Boolean) : PromptAnswer() { override fun toString() = "Text(redacted)" }
    data object Accept : PromptAnswer()
    data object Cancel : PromptAnswer()
    /** Nobody answered. Unlike [Cancel], the user has not chosen this. */
    data object TimedOut : PromptAnswer()
}

/** The typed answer. A question that was closed or that nobody answered ends the sign-in, each with its own reason. */
internal fun PromptAnswer.typed(): PromptAnswer.Text = when (this) {
    is PromptAnswer.Text -> this
    PromptAnswer.TimedOut -> throw FsException(FsError.AUTH, SIGN_IN_UNANSWERED)
    else -> throw FsException(FsError.AUTH, "Sign-in was cancelled", SignInCancelled())
}

internal const val SIGN_IN_UNANSWERED = "Sign-in was not answered in time. Try again."
internal const val KEY_NOT_TRUSTED = "You did not trust the server's identity, so the connection was not made."

/** Marks a sign-in that the user cancelled in the dialog. It carries nothing about the connection. */
internal class SignInCancelled : Exception()

/** True when [error] only reports the user's own cancel, which needs no error message. */
internal fun isSignInCancelled(error: Throwable): Boolean = generateSequence(error) { it.cause }.any {
    it is SignInCancelled || (it is SignInGivenUp && it.cancelled)
}

/**
 * Pending questions for the UI. Backend threads call [ask] and block until [RemotePromptHost]
 * (or anything else) calls [answer]. Never call [ask] on the main thread.
 *
 * Cancelling the current [RemoteCancellation] or interrupting the thread ends a question too.
 * Nothing else ends [RemotePrompt.TrustHostKey]: no connection is open while the user checks the key.
 */
object RemotePrompts {
    private class Pending(val prompt: RemotePrompt, val future: CompletableFuture<PromptAnswer>)

    private val ids = AtomicLong()
    internal class TrustGate {
        val lock = ReentrantLock()
        /** The key the user just declined, for those who waited for that answer. */
        var declined: TrustedHostKey? = null
        var users = 0
    }
    private val trustLocks = mutableMapOf<String, TrustGate>()
    internal val trustGateCount get() = synchronized(trustLocks) { trustLocks.size }

    internal fun <T> withTrustLock(c: Connection, block: (TrustGate) -> T): T {
        val gate = synchronized(trustLocks) {
            trustLocks.getOrPut(c.fingerprint) { TrustGate() }.also { it.users++ }
        }
        try {
            while (!gate.lock.tryLock(100, TimeUnit.MILLISECONDS)) RemoteCancellation.current?.check()
            try {
                RemoteCancellation.current?.check()
                return block(gate)
            } finally {
                gate.lock.unlock()
            }
        } finally {
            synchronized(trustLocks) { if (--gate.users == 0) trustLocks.remove(c.fingerprint) }
        }
    }

    private val waiting = MutableStateFlow<List<Pending>>(emptyList())
    private val _pending = MutableStateFlow<List<RemotePrompt>>(emptyList())

    /** Questions waiting for an answer, oldest first. */
    val pending: StateFlow<List<RemotePrompt>> = _pending

    fun nextId() = ids.incrementAndGet()

    fun ask(prompt: RemotePrompt, timeoutMinutes: Long = 10): PromptAnswer {
        val main = Looper.getMainLooper()
        check(main == null || main.thread !== Thread.currentThread()) { "Remote prompts cannot block the main thread" }
        val p = Pending(prompt, CompletableFuture())
        val cancellation = RemoteCancellation.current
        val hook = cancellation?.onCancel { p.future.complete(PromptAnswer.Cancel) }
        waiting.update { it + p }
        publish()
        return try {
            val answer = if (prompt is RemotePrompt.TrustHostKey) p.future.get() else p.future.get(timeoutMinutes, TimeUnit.MINUTES)
            answer.also { cancellation?.check() }
        } catch (e: TimeoutException) {
            PromptAnswer.TimedOut
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            PromptAnswer.Cancel
        } finally {
            hook?.close()
            waiting.update { list -> list.filter { it !== p } }
            publish()
        }
    }

    fun answer(id: Long, answer: PromptAnswer) {
        waiting.value.firstOrNull { it.prompt.id == id }?.future?.complete(answer)
    }

    @Synchronized private fun publish() { _pending.value = waiting.value.map { it.prompt } }
}

/** Supplies credentials and trust decisions to protocol sessions. */
interface RemoteCredentials {
    /** State for one protocol login, including its bounded retries. */
    fun forAttempt(): RemoteCredentials = this
    fun authenticated(c: Connection) {}
    /** After a failed login: waits if another sign-in to [c] had the turn. True = start the login again. */
    fun awaitTurn(c: Connection): Boolean = false
    /** The login is over, whatever the outcome. [failure] = why it did not succeed. */
    fun ended(c: Connection, failure: Throwable?) {}
    /**
     * WebDAV only: a request is about to carry the password, and none that did has succeeded yet.
     * Called on the requesting thread. The other protocols send it as part of their sign-in.
     */
    fun sendingPassword(c: Connection) {}
    /** Password for [c]; [retry] = the previous one was rejected. Throws AUTH when the user cancels. */
    fun password(c: Connection, retry: Boolean): String
    fun privateKey(c: Connection, retry: Boolean): String
    fun passphrase(c: Connection, retry: Boolean): String
    /** Forget a credential the server rejected. */
    fun rejected(c: Connection, password: Boolean = false, privateKey: Boolean = false, passphrase: Boolean = false)
    /** Unknown server key: ask the user. True = trusted (and remembered). */
    fun trustNewHostKey(c: Connection, key: TrustedHostKey): Boolean
}

/** Uses session/saved credentials first, then asks through [RemotePrompts]. */
class InteractiveCredentials(private val store: ConnectionStore) : RemoteCredentials {
    override fun forAttempt() = InteractiveCredentials(store)

    /** Which credentials this sign-in began with. */
    private class Mark(val revision: Long, val edit: Long) {
        constructor(from: ConnectionStore.CredentialSnapshot) : this(from.revision, from.edit)
    }
    private var original: Mark? = null
    private var entered = Secrets()
    private var optedIn = Secrets()
    /** This sign-in's turn, while it has one. */
    private var turn: SignIns.Turn? = null
    /** The turn that kept this sign-in from going on. */
    private var ahead: SignIns.Turn? = null
    /** The sign-in before this one proved the stored credentials, so using them needs no turn. */
    private var proven = false
    /** The thread was interrupted during the question. The user has decided nothing. */
    private var interrupted = false
    /** The user cancelled this sign-in's own question, or did not answer it in time. */
    private var decided = false

    private fun takeTurn(c: Connection) {
        if (turn != null) return
        val mine = SignIns.Turn()
        val other = store.signIns.take(c, mine)
        if (other == null) {
            turn = mine
            return
        }
        if (original == null) snapshot(c)
        ahead = other
        throw FsException(FsError.AUTH, "Another sign-in to this server has not finished. Try again.")
    }

    override fun awaitTurn(c: Connection): Boolean {
        val end = (ahead ?: return false).await()
        ahead = null
        RemoteCancellation.current?.check()
        val now = store.snapshot(c)
        if (now.edit != original?.edit) throw FsException(FsError.AUTH, "Credentials changed. Sign in again.")
        original = Mark(now)
        proven = end.accepted
        if (end.refusal != null && now.revision == end.revision) throw givenUp(c, end.refusal, end.cancelled)
        return true
    }

    /** After this the operation may use what is stored, but asks nothing about [c] any more. */
    private fun givenUp(c: Connection, reason: String, cancelled: Boolean) = SignInGivenUp(reason, cancelled).let {
        RemoteCancellation.current?.giveUp(c.fingerprint, it)
        it.toError()
    }

    private fun checkMayAsk(c: Connection) {
        val scope = RemoteCancellation.current ?: return
        scope.givenUp(c.fingerprint)?.let { throw it.toError() }
        val end = store.signIns.refused(c, since = scope.refusalsSeen ?: return) ?: return
        if (end.refusal != null && store.snapshot(c).revision == end.revision) throw givenUp(c, end.refusal, end.cancelled)
    }

    override fun ended(c: Connection, failure: Throwable?) {
        val mine = turn ?: return
        turn = null
        val stopped = interrupted || runCatching { RemoteCancellation.current?.check() }.isFailure
        val refusal = (failure as? FsException)?.takeIf { it.error == FsError.AUTH && (decided || it.cause !is SignInGivenUp) && !stopped }
        store.signIns.finish(c, mine, SignIns.End(original?.revision ?: -1, refusal = refusal?.userMessage,
            cancelled = refusal != null && isSignInCancelled(refusal)))
    }

    private fun snapshot(c: Connection): ConnectionStore.CredentialSnapshot {
        val current = store.snapshot(c)
        val used = original
        if (used != null && current.revision != used.revision) {
            throw FsException(FsError.AUTH, "Credentials changed. Sign in again.")
        }
        original = Mark(current)
        return current
    }

    private fun stage(value: Secrets, save: Boolean) {
        entered = entered.merge(value)
        optedIn = if (save) optedIn.merge(value) else optedIn.without(value)
    }

    override fun authenticated(c: Connection) {
        val began = original ?: return
        val accepted = store.accept(c, began.revision, began.edit, entered, optedIn)
        original = Mark(accepted)
        turn?.let { store.signIns.finish(c, it, SignIns.End(accepted.revision, accepted = true)) }
        turn = null
    }

    private fun askText(c: Connection, make: (Long) -> RemotePrompt): PromptAnswer.Text {
        val answer = RemotePrompts.ask(make(RemotePrompts.nextId()))
        if (Thread.currentThread().isInterrupted) interrupted = true
        try {
            return answer.typed()
        } catch (e: FsException) {
            if (interrupted) throw e
            decided = true
            throw givenUp(c, e.userMessage, cancelled = isSignInCancelled(e))
        }
    }

    /** The stored secret, or null to ask. Has the turn whenever the answer is not known to be right. */
    private fun known(c: Connection, retry: Boolean, pick: (Secrets) -> String?): String? {
        if (!proven) takeTurn(c)
        val stored = pick(snapshot(c).secrets).takeIf { !retry }
        if (stored == null) {
            checkMayAsk(c)
            takeTurn(c)
        }
        return stored
    }

    override fun password(c: Connection, retry: Boolean): String {
        known(c, retry) { it.password }?.let { return it }
        val v = askText(c) { RemotePrompt.Password(it, c.label, c.address, c.username, retry, canSave = true) }
        stage(Secrets(password = v.value), v.save)
        return v.value
    }

    override fun privateKey(c: Connection, retry: Boolean): String {
        known(c, retry) { it.privateKey }?.let { return it }
        val v = askText(c) { RemotePrompt.PrivateKey(it, c.label, c.address, retry, canSave = true) }
        stage(Secrets(privateKey = v.value), v.save)
        return v.value
    }

    override fun passphrase(c: Connection, retry: Boolean): String {
        known(c, retry) { it.passphrase }?.let { return it }
        val v = askText(c) { RemotePrompt.KeyPassphrase(it, c.label, c.address, retry, canSave = true) }
        stage(Secrets(passphrase = v.value), v.save)
        return v.value
    }

    override fun rejected(c: Connection, password: Boolean, privateKey: Boolean, passphrase: Boolean) {
        RemoteCancellation.current?.check()
        val used = original ?: return
        val mask = Secrets("".takeIf { password }, "".takeIf { privateKey }, "".takeIf { passphrase })
        // Failed prompt answers never reached the store.
        original = store.forget(c, used.revision, mask.without(entered))?.let(::Mark)
            ?: throw FsException(FsError.AUTH, "Credentials changed. Sign in again.")
        entered = entered.without(mask)
        optedIn = optedIn.without(mask)
    }

    override fun trustNewHostKey(c: Connection, key: TrustedHostKey): Boolean =
        RemotePrompts.withTrustLock(c) { gate ->
            val current = store.get(c.id) ?: return@withTrustLock false
            if (current !== c) return@withTrustLock current.fingerprint == c.fingerprint && current.hostKey == key
            if (c.hostKey != null) return@withTrustLock c.hostKey == key
            if (gate.declined == key) throw givenUp(c, KEY_NOT_TRUSTED, cancelled = false)
            checkMayAsk(c)
            val answer = RemotePrompts.ask(RemotePrompt.TrustHostKey(RemotePrompts.nextId(),
                c.label, c.address, key.algorithm, key.fingerprint))
            if (answer == PromptAnswer.Cancel && !Thread.currentThread().isInterrupted) gate.declined = key
            answer == PromptAnswer.Accept && store.trust(c, key)
        }
}
