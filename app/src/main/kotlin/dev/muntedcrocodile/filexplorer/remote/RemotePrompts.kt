// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import android.os.Looper
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.CompletableFuture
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
}

/**
 * Pending questions for the UI. Backend threads call [ask] and block until [RemotePromptHost]
 * (or anything else) calls [answer]. Never call [ask] on the main thread.
 */
object RemotePrompts {
    private class Pending(val prompt: RemotePrompt, val future: CompletableFuture<PromptAnswer>)

    private val ids = AtomicLong()
    private val waiting = MutableStateFlow<List<Pending>>(emptyList())
    private val _pending = MutableStateFlow<List<RemotePrompt>>(emptyList())

    /** Questions waiting for an answer, oldest first. */
    val pending: StateFlow<List<RemotePrompt>> = _pending

    fun nextId() = ids.incrementAndGet()

    fun ask(prompt: RemotePrompt, timeoutMinutes: Long = 10): PromptAnswer {
        val main = Looper.getMainLooper()
        check(main == null || main.thread !== Thread.currentThread()) { "Remote prompts cannot block the main thread" }
        val p = Pending(prompt, CompletableFuture())
        waiting.update { it + p }
        publish()
        return try {
            p.future.get(timeoutMinutes, TimeUnit.MINUTES)
        } catch (e: TimeoutException) {
            PromptAnswer.Cancel
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            PromptAnswer.Cancel
        } finally {
            waiting.update { list -> list.filter { it !== p } }
            publish()
        }
    }

    fun answer(id: Long, answer: PromptAnswer) {
        waiting.value.firstOrNull { it.prompt.id == id }?.future?.complete(answer)
    }

    private fun publish() { _pending.value = waiting.value.map { it.prompt } }
}

/** Supplies credentials and trust decisions to protocol sessions. */
interface RemoteCredentials {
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
    private fun cancelled(): Nothing = throw FsException(FsError.AUTH, "Sign-in was cancelled")

    private fun askText(c: Connection, make: (Long) -> RemotePrompt): String {
        return when (val a = RemotePrompts.ask(make(RemotePrompts.nextId()))) {
            is PromptAnswer.Text -> {
                if (a.save && !c.saveSecrets) store.get(c.id)?.let { runCatching { store.save(it.copy(saveSecrets = true)) } }
                a.value
            }
            else -> cancelled()
        }
    }

    override fun password(c: Connection, retry: Boolean): String {
        if (!retry) store.secrets(c.id).password?.let { return it }
        val v = askText(c) { RemotePrompt.Password(it, c.label, c.address, c.username, retry, canSave = true) }
        store.remember(c.id, Secrets(password = v))
        return v
    }

    override fun privateKey(c: Connection, retry: Boolean): String {
        if (!retry) store.secrets(c.id).privateKey?.let { return it }
        val v = askText(c) { RemotePrompt.PrivateKey(it, c.label, c.address, retry, canSave = true) }
        store.remember(c.id, Secrets(privateKey = v))
        return v
    }

    override fun passphrase(c: Connection, retry: Boolean): String {
        if (!retry) store.secrets(c.id).passphrase?.let { return it }
        val v = askText(c) { RemotePrompt.KeyPassphrase(it, c.label, c.address, retry, canSave = true) }
        store.remember(c.id, Secrets(passphrase = v))
        return v
    }

    override fun rejected(c: Connection, password: Boolean, privateKey: Boolean, passphrase: Boolean) =
        store.forget(c.id, password, privateKey, passphrase)

    override fun trustNewHostKey(c: Connection, key: TrustedHostKey): Boolean {
        val a = RemotePrompts.ask(RemotePrompt.TrustHostKey(RemotePrompts.nextId(), c.label, c.address, key.algorithm, key.fingerprint))
        if (a != PromptAnswer.Accept) return false
        store.setHostKey(c.id, key)
        return true
    }
}
