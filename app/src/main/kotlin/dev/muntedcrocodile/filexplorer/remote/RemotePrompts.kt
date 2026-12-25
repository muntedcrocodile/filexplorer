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
    PromptAnswer.TimedOut -> throw FsException(FsError.AUTH, "Sign-in was not answered in time. Try again.")
    else -> throw FsException(FsError.AUTH, "Sign-in was cancelled", SignInCancelled())
}

/** Marks a sign-in that the user cancelled in the dialog. It carries nothing about the connection. */
internal class SignInCancelled : Exception()

/** True when [error] only reports the user's own cancel, which needs no error message. */
internal fun isSignInCancelled(error: Throwable): Boolean = generateSequence(error) { it.cause }.any { it is SignInCancelled }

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
    private class TrustGate {
        val lock = ReentrantLock()
        var users = 0
    }
    private val trustLocks = mutableMapOf<String, TrustGate>()
    internal val trustGateCount get() = synchronized(trustLocks) { trustLocks.size }

    internal fun <T> withTrustLock(c: Connection, block: () -> T): T {
        val gate = synchronized(trustLocks) {
            trustLocks.getOrPut(c.fingerprint) { TrustGate() }.also { it.users++ }
        }
        try {
            while (!gate.lock.tryLock(100, TimeUnit.MILLISECONDS)) RemoteCancellation.current?.check()
            try {
                RemoteCancellation.current?.check()
                return block()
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

    private var original: ConnectionStore.CredentialSnapshot? = null
    private var entered = Secrets()
    private var optedIn = Secrets()

    private fun snapshot(c: Connection): ConnectionStore.CredentialSnapshot {
        val current = store.snapshot(c)
        val used = original
        if (used != null && current.revision != used.revision) {
            throw FsException(FsError.AUTH, "Credentials changed. Sign in again.")
        }
        original = current
        return current
    }

    private fun stage(value: Secrets, save: Boolean) {
        entered = entered.merge(value)
        optedIn = if (save) optedIn.merge(value) else optedIn.without(value)
    }

    override fun authenticated(c: Connection) {
        original?.let { store.accept(c, it.revision, entered, optedIn) }
    }

    private fun askText(make: (Long) -> RemotePrompt): PromptAnswer.Text =
        RemotePrompts.ask(make(RemotePrompts.nextId())).typed()

    override fun password(c: Connection, retry: Boolean): String {
        val known = snapshot(c).secrets
        if (!retry) known.password?.let { return it }
        val v = askText { RemotePrompt.Password(it, c.label, c.address, c.username, retry, canSave = true) }
        stage(Secrets(password = v.value), v.save)
        return v.value
    }

    override fun privateKey(c: Connection, retry: Boolean): String {
        val known = snapshot(c).secrets
        if (!retry) known.privateKey?.let { return it }
        val v = askText { RemotePrompt.PrivateKey(it, c.label, c.address, retry, canSave = true) }
        stage(Secrets(privateKey = v.value), v.save)
        return v.value
    }

    override fun passphrase(c: Connection, retry: Boolean): String {
        val known = snapshot(c).secrets
        if (!retry) known.passphrase?.let { return it }
        val v = askText { RemotePrompt.KeyPassphrase(it, c.label, c.address, retry, canSave = true) }
        stage(Secrets(passphrase = v.value), v.save)
        return v.value
    }

    override fun rejected(c: Connection, password: Boolean, privateKey: Boolean, passphrase: Boolean) {
        RemoteCancellation.current?.check()
        val used = original ?: return
        val mask = Secrets("".takeIf { password }, "".takeIf { privateKey }, "".takeIf { passphrase })
        // Failed prompt answers never reached the store.
        original = store.forget(c, used.revision, mask.without(entered))
            ?: throw FsException(FsError.AUTH, "Credentials changed. Sign in again.")
        entered = entered.without(mask)
        optedIn = optedIn.without(mask)
    }

    override fun trustNewHostKey(c: Connection, key: TrustedHostKey): Boolean =
        RemotePrompts.withTrustLock(c) {
            val current = store.get(c.id) ?: return@withTrustLock false
            if (current !== c) return@withTrustLock current.fingerprint == c.fingerprint && current.hostKey == key
            if (c.hostKey != null) return@withTrustLock c.hostKey == key
            val answer = RemotePrompts.ask(RemotePrompt.TrustHostKey(RemotePrompts.nextId(),
                c.label, c.address, key.algorithm, key.fingerprint))
            answer == PromptAnswer.Accept && store.trust(c, key)
        }
}
